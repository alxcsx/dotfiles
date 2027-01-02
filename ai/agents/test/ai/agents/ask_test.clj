(ns ai.agents.ask-test
  "Child lifecycle, report delivery, and parent-owned permission decisions."
  (:require [ai.agents.ask :as ask]
            [ai.agents.ask.report :as report]
            [ai.agents.cooldown :as cooldown]
            [ai.agents.kit :as kit]
            [ai.agents.proc :as agent-proc]
            [ai.agents.runs :as runs]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare read-text write-text! isolated-env)

(deftest help-through-symlink
  (fs/with-temp-dir [root {}]
    (let [target (fs/real-path "ai/agents/bin/ask")
          link (fs/create-sym-link (fs/path root "ask") target)
          {:keys [exit out err]} @(proc/process {:cmd [(str link) "--help"]
                                                 :dir (str root)
                                                 :env {"PATH" (System/getenv "PATH") "HOME" (str root)}
                                                 :out :string :err :string})]
      (is (zero? exit) err)
      (is (str/includes? out "ask --verify")))))

(deftest delayed-close-runs-in-a-new-session
  (when (= "Linux" (System/getProperty "os.name"))
    (fs/with-temp-dir [root {}]
      (let [hc (fs/path root "hc")
            env (assoc (isolated-env root) "PATH" (System/getenv "PATH"))
            ctx (ask/context env {:cwd (str root) :hc (str hc)})
            detach! agent-proc/detach!
            launched (atom nil)]
        (write-text! hc (str "#!/bin/sh\nprintf '%s\n' \"$@\" > close-args\n"
                             "ps -o sid= -p \"$$\" > close-session\n"))
        (fs/set-posix-file-permissions hc "rwx------")
        (let [p (with-redefs [agent-proc/detach! (fn [opts]
                                                   (reset! launched opts)
                                                   (is (pos? (:delay opts)))
                                                   (detach! (assoc opts :delay 0)))]
                  (#'report/close-later ctx "worker"))
              result (deref p 8000 nil)]
          (when-not result (proc/destroy-tree p {:force true}))
          (is (= [(str hc) "kill" "worker"] (:cmd @launched)))
          (is (= 0 (:exit result)) "nil: the delayed close timed out")
          (is (= "kill\nworker\n" (read-text (fs/path root "close-args"))))
          (is (= (str (.pid ^Process (:proc p)))
                 (str/trim (read-text (fs/path root "close-session"))))))))))

(deftest stale-run-reaper
  (fs/with-temp-dir [root {}]
    (let [env (isolated-env root)
          now 20000
          ctx (ask/context env {:cwd (str root) :now-fn (constantly now)})
          run-id "stale-run-0123456789"
          terminals {"recent" {"status_ms" (* 1000 (- now 1799))}
                     "stale" {"status_ms" (* 1000 (- now 1800)) "turn" 3 "labels" {"run_id" run-id}}
                     "kept-label" {"status_ms" 1000 "labels" {"keep" "1"}}
                     "kept-core" {"status_ms" 1000 "keep" true}
                     "unknown" {"status_ms" nil}
                     "bad-status" {"status_ms" "1000"}
                     "resumed" {"status_ms" 1000 "status" {"state" "working"}}}
          killed (atom [])]
      (doseq [name (conj (keys terminals) "gone")]
        (if (= "stale" name)
          (spec/log ctx "start" name "delegated" "at" 1 "run_id" run-id)
          (spec/log ctx "start" name "delegated" "at" 1)))
      (with-redefs [spec/run (fn [_ [hc command address & more] & _opts]
                               (when-not (= hc (:hc ctx))
                                 (throw (AssertionError. (str "Unexpected executable: " hc))))
                               {:exit 0 :out (json/generate-string
                                              (case [command (into [address] more)]
                                                ["ls" ["--all" "--json" "--label" "ask=1"]]
                                                {"terminals" (mapv (fn [name] {"name" name "address" name "state" "idle"})
                                                                   (keys terminals))}
                                                (case command
                                                  "get" (merge {"status" {"state" "idle"}} (get terminals address))
                                                  "kill" (do (swap! killed conj address) {})
                                                  (throw (AssertionError. (str "Unexpected HC command: " command))))))})]
        (ask/reap-stale-runs ctx)
        (ask/reap-stale-runs ctx))
      (is (= ["stale"] @killed))
      (let [events (map json/parse-string (str/split-lines (read-text (state/history-path env))))
            reaped (remove #(= "start" (get % "event")) events)]
        (is (= #{{"at" now "event" "done" "name" "stale" "text" "auto-reaped"
                  "reason" "auto_reaped" "turns" 3 "run_id" run-id}
                 {"at" now "event" "exit" "name" "gone" "text" "reaped (terminal gone)"
                  "reason" "terminal_gone"}}
               (set reaped)))
        (is (= 2 (count reaped)))))))

(deftest checkin-goes-through-the-outbox-or-to-the-parent
  (fs/with-temp-dir [root {}]
    (let [env (assoc (isolated-env root) "HC_TERMINAL_ID" "t1")
          packet "{\"minutes\":25,\"note\":\"3 calls\\nlast: bash\"}"
          outbox (fs/create-dirs (fs/path root "outbox"))
          sent (atom [])
          child {"name" "kid" "address" "t1" "parent" "boss" "labels" {"ask" "1"}}]
      (is (= 0 (ask/checkin (ask/context (assoc env "ASK_OUTBOX" (str outbox)) {:cwd (str root)}) packet)))
      (is (= [packet] (map read-text (fs/glob outbox "checkin-*.json"))))
      (with-redefs [spec/run (fn [_ [_ command & args] & _]
                               (when (= "send" command) (swap! sent conj (vec args)))
                               {:exit 0 :out (json/generate-string child)})]
        (is (= 0 (ask/checkin (ask/context env {:cwd (str root)}) packet))))
      (is (= 1 (count @sent)))
      (is (= "boss" (ffirst @sent)))
      (is (str/starts-with? (second (first @sent))
                            "CHECKIN(kid): still working after 25m. 3 calls last: bash")))))

(deftest progress-is-journaled-and-quoted-by-the-next-checkin
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context (assoc (isolated-env root) "HC_TERMINAL_ID" "t1") {:cwd (str root)})
          rid "progress-run-0123456789"
          sent (atom [])
          child {"name" "kid" "address" "t1" "parent" "boss" "labels" {"ask" "1" "run_id" rid}}]
      (with-redefs [spec/run (fn [_ [_ command & args] & _]
                               (when (= "send" command) (swap! sent conj (last args)))
                               {:exit 0 :out (json/generate-string child)})]
        (is (= 0 (ask/run-cli ["--progress" "2/5 tests" "written"] ctx)))
        (is (empty? @sent))
        (is (= 0 (ask/checkin ctx "{\"minutes\":25,\"note\":\"9 calls.\"}"))))
      (is (str/includes? (first @sent) "Progress: 2/5 tests written. 9 calls."))
      (let [entries (map json/parse-string (str/split-lines (read-text (state/history-path (:env ctx)))))]
        (is (= {"text" "tests written" "done" 2 "total" 5}
               (dissoc (get-in (runs/modern-rows entries) [rid "progress"]) "at")))))
    (is (= {"note" "reading the parser"} (json/parse-string (ask/progress-packet "reading the parser"))))))

(deftest native-todo-lists-and-subagents-are-journaled
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context (assoc (isolated-env root) "HC_TERMINAL_ID" "t1") {:cwd (str root)})
          child {"name" "kid" "address" "t1" "parent" "boss" "labels" {"ask" "1"}}
          omp {"phases" [{"name" "Build" "tasks" [{"content" "a" "status" "completed"}
                                                  {"content" "x" "status" "abandoned"}]}
                         {"name" "Verify" "tasks" [{"content" "b" "status" "in_progress"}]}]
               "calls" 7 "errors" 2}
          agy {"steps" [{"title" "one" "status" "done"} {"title" "two" "status" "done"}]}
          sub {"subagent" {"id" "Echo" "agent" "task" "model" "m" "seconds" 8} "calls" 1 "errors" 0}]
      (with-redefs [spec/run (fn [& _] {:exit 0 :out (json/generate-string child)})]
        (doseq [packet [omp agy sub]]
          (is (= 0 (ask/checkin ctx (json/generate-string packet)))))
        (is (= 0 (ask/run-cli ["--grade" "kid" "partial" "--cause" "scope" "too" "wide"] ctx)))
        (is (thrown? Exception (ask/run-cli ["--grade" "kid" "fail" "--cause" "mood"] ctx))))
      (is (= [["progress" "b" 1 2 "Verify" 7 2 nil] ["progress" "two" 2 2 nil nil nil nil]
              ["subagent" "Echo" nil nil nil 1 0 nil] ["grade" "too wide" nil nil nil nil nil "scope"]]
             (map (comp (juxt #(get % "event") #(get % "text") #(get % "done") #(get % "total")
                              #(get % "phase") #(get % "calls") #(get % "errors") #(get % "cause"))
                        json/parse-string)
                  (str/split-lines (read-text (state/history-path (:env ctx))))))))))

(deftest failed-child-is-replaced-once-or-reported
  (fs/with-temp-dir [root {}]
    (let [rid "failed-run-0123456789"
          env (assoc (isolated-env root) "HC_TERMINAL_ID" "t1")
          ctx (ask/context env {:cwd (str root) :now-fn (constantly 1000)})
          child {"name" "kid" "address" "t1" "parent" "boss"
                 "labels" {"ask" "1" "run_id" rid "agent" "opencode" "model" "opencode/x-free"}}
          sent (atom [])
          respawned (atom [])
          usable (atom true)
          fail! (fn [packet] (ask/failure ctx (json/generate-string packet)))
          quota {"name" "retry" "message" "Free usage exceeded"}]
      (with-redefs-fn {#'spec/run (fn [_ [_ command & args] & _]
                                    (when (= "send" command) (swap! sent conj (vec args)))
                                    {:exit 0 :out (json/generate-string child)})
                       #'report/close-later (fn [_ address] (swap! respawned conj address))
                       #'spawn/respawn (fn [_ parent launch]
                                         (when-not @usable (spec/die "no candidate"))
                                         (swap! respawned conj [parent (get launch "target")])
                                         ["kid2" "omp:y"])}
        (fn []
          (is (= 4 (fail! quota)) "nothing recorded to start again")
          (state/write-json! (state/launch-path env rid) {"target" "implement" "attempt" 0})
          (is (= 4 (fail! {"status" 401 "message" "no"})) "login is reported, not restarted")
          (reset! usable false)
          (is (= 4 (fail! quota)))
          (is (empty? @respawned))
          (reset! usable true)
          (is (= 0 (fail! quota)) "a failed restart does not block the next one")
          (is (= 0 (fail! quota)))
          (is (= [["boss" "implement"] "t1"] @respawned))))
      (is (= #{"boss"} (set (map first @sent))))
      (is (= 4 (count @sent)))
      (is (str/includes? (second (nth @sent 1)) "ask --enable opencode:opencode/x-free"))
      (is (str/includes? (second (nth @sent 2)) "not restarted: no candidate"))
      (is (str/starts-with? (second (nth @sent 3)) "FAILED(kid): quota error on opencode:opencode/x-free"))
      (is (contains? (cooldown/active ctx) "opencode:opencode/x-free")))))

(deftest permission-ipc
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)
               "AGENT_GATE_DIR" (str (fs/path root "gate"))
               "HC_TERMINAL_ID" "own"}
          ctx (ask/context env {:cwd (str root)})
          dir (state/gate-requests-dir env)]
      (fs/create-dirs dir)
      (state/write-json! (str (fs/path dir "req-1.req.json"))
                         {"id" "req-1" "tag" "write" "worker" "w1" "parent" "own" "command" "rm"})
      (state/write-json! (str (fs/path dir "req-2.req.json"))
                         {"id" "req-2" "tag" "shell" "worker" "w2" "parent" "other" "path" "/etc"})
      (let [out (with-out-str (is (= 0 (ask/pending ctx))))]
        (is (str/includes? out "req-1"))
        (is (not (str/includes? out "req-2"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"belongs to 'other'"
                            (ask/decide ctx "allow" "req-2" "not mine")))
      (is (not (fs/exists? (fs/path dir "req-2.decision.json"))))
      (is (= "allow req-1 (fine)\n"
             (with-out-str (is (= 0 (ask/decide ctx "allow" "req-1" "fine"))))))
      (is (= {"decision" "allow" "reason" "fine"}
             (state/read-json (str (fs/path dir "req-1.decision.json")))))
      (is (= "no pending permission requests\n"
             (with-out-str (is (= 0 (ask/pending ctx)))))))))

(deftest kit-bounce-waivers-preview-and-accept-failure
  (fs/with-temp-dir [root {}]
    (let [repo (fs/create-dirs (fs/path root "repo"))
          bin (fs/create-dirs (fs/path root "bin"))
          _ (write-text! (fs/path root "config/kits.json")
                         (json/generate-string {"debunk" {"brief" "B" "skills" [] "checks" ["refs"]}}))
          rid "kit-bounce-run-0123456789"
          env (merge (isolated-env root)
                     {"HC_TERMINAL_ID" "t1"
                      "ASK_WORKSPACE" (str repo)
                      "ASK_BASE" (str repo)
                      "ASK_RUN_ID" rid
                      "ASK_KIT" "debunk"
                      "TMPDIR" (str (fs/create-dirs (fs/path root "tmp")))})
          child {"name" "kid" "address" "t1" "parent" "boss"
                 "labels" {"ask" "1" "run_id" rid "agent" "claude" "model" "sonnet"}}
          sent (atom [])
          ctx (ask/context env {:bin-dir (str bin) :cwd (str repo) :now-fn (constantly 1000)})]
      (with-redefs [spec/run (fn [_ [_ command & args] & _]
                               (when (= "send" command) (swap! sent conj (last args)))
                               {:exit 0 :out (json/generate-string child)})
                    report/close-later (fn [& _] nil)
                    report/refresh-quota (fn [& _] nil)]
        ;; Bounces 1 and 2 exit 5 and do not deliver
        (let [w1 (java.io.StringWriter.)
              c1 (binding [*out* w1] (ask/report ctx "Broken ref missing.clj:9"))]
          (is (= 5 c1))
          (is (str/includes? (str w1) "refs:missing.clj:9"))
          (is (empty? @sent)))
        (let [c2 (binding [*out* (java.io.StringWriter.)] (ask/report ctx "Still broken missing.clj:9"))]
          (is (= 5 c2))
          (is (empty? @sent)))
        ;; 3rd attempt (after 2 bounces) delivers with KIT line (surviving long preview) and kit_bounces=2
        (let [long-body (str "Broken missing.clj:9\n" (apply str (repeat 40 "filler line of text\n")))
              c3 (ask/report ctx long-body)]
          (is (= 0 c3))
          (is (= 1 (count @sent)))
          (is (str/includes? (first @sent) "KIT debunk 0/1 (open: refs:missing.clj:9)"))
          (let [events (map json/parse-string (str/split-lines (read-text (state/history-path env))))
                rep (last (filter #(= "report" (get % "event")) events))]
            (is (= [0 1] (get rep "kit_checks")))
            (is (= 2 (get rep "kit_bounces")))
            (is (= {"first" [0 1] "bounced" ["refs:missing.clj:9"] "waived" [] "open" ["refs:missing.clj:9"] "not_run" []}
                   (get rep "kit_result"))))))

      ;; Accept failure keeps today's behavior (reports immediately without bouncing)
      (let [rid2 "kit-accept-run-0123456789"
            env2 (assoc env "ASK_RUN_ID" rid2 "ASK_ACCEPT" "[\"false\"]")
            ctx2 (ask/context env2 {:bin-dir (str bin) :cwd (str repo) :now-fn (constantly 1000)})
            child2 (assoc child "name" "kid2" "labels" {"ask" "1" "run_id" rid2 "agent" "claude" "model" "sonnet"})
            sent2 (atom [])]
        (with-redefs [spec/run (fn [c argv & [_opts]]
                                 (cond
                                   (= (:hc c) (first argv))
                                   (do (when (= "send" (second argv)) (swap! sent2 conj (last argv)))
                                       {:exit 0 :out (json/generate-string child2)})
                                   :else {:exit 1 :out "failed" :err ""}))
                      report/close-later (fn [& _] nil)
                      report/refresh-quota (fn [& _] nil)]
          (is (= 0 (ask/report ctx2 "Broken missing.clj:9")))
          (is (= 1 (count @sent2)))
          (is (str/includes? (first @sent2) "CHECKS 0/1"))
          (is (str/includes? (first @sent2) "KIT debunk 0/1"))
          (let [events (map json/parse-string (str/split-lines (read-text (state/history-path env2))))
                rep (last (filter #(= "report" (get % "event")) events))]
            (is (= [0 1] (get rep "kit_checks")))
            (is (= 0 (get rep "kit_bounces")))
            (is (= {"first" [0 1] "bounced" [] "waived" [] "open" ["refs:missing.clj:9"] "not_run" []}
                   (get rep "kit_result")))
            (is (= 0 (kit/bounce-count env2 rid2)) "accept failure never bounces")))))))

(defn- read-text [path]
  (slurp (str path) :encoding "UTF-8"))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))

(defn- isolated-env [root]
  (let [tools (fs/create-dirs (fs/path root "tools"))]
    (doseq [tool ["bash" "git"]]
      (fs/create-sym-link (fs/path tools tool) (fs/absolutize (fs/which tool))))
    {"PATH" (str tools)
     "HOME" (str (fs/create-dirs (fs/path root "home")))
     "XDG_STATE_HOME" (str (fs/path root "state"))
     "GIT_CONFIG_NOSYSTEM" "1"
     "LC_ALL" "C.UTF-8"
     "AGENT_GATE_HC" (str (fs/path root "no-hc"))}))

(deftest kit-result-keeps-first-and-bounced-across-bounces
  (fs/with-temp-dir [root {}]
    (let [repo (fs/create-dirs (fs/path root "repo"))
          bin (fs/create-dirs (fs/path root "bin"))
          _ (write-text! (fs/path root "config/kits.json")
                         (json/generate-string {"debunk" {"brief" "B" "skills" [] "checks" ["refs"]}}))
          rid "kit-two-bounces-0123456789"
          env (merge (isolated-env root)
                     {"HC_TERMINAL_ID" "t1"
                      "ASK_WORKSPACE" (str repo)
                      "ASK_BASE" (str repo)
                      "ASK_RUN_ID" rid
                      "ASK_KIT" "debunk"
                      "TMPDIR" (str (fs/create-dirs (fs/path root "tmp")))})
          child {"name" "kid" "address" "t1" "parent" "boss"
                 "labels" {"ask" "1" "run_id" rid "agent" "claude" "model" "sonnet"}}
          sent (atom [])
          ctx (ask/context env {:bin-dir (str bin) :cwd (str repo) :now-fn (constantly 1000)})]
      (with-redefs [spec/run (fn [_ [_ command & args] & _]
                               (when (= "send" command) (swap! sent conj (vec args)))
                               {:exit 0 :out (json/generate-string child)})
                    report/close-later (fn [& _] nil)
                    report/refresh-quota (fn [& _] nil)]
        (is (= 5 (binding [*out* (java.io.StringWriter.)]
                   (ask/report ctx "Missing missing.clj:9"))))
        (is (= 5 (binding [*out* (java.io.StringWriter.)]
                   (ask/report ctx "Missing other.clj:4"))))
        (let [stored (kit/bounce-state env rid)]
          (is (= 2 (:count stored)))
          (is (= [0 1] (:first stored)))
          (is (= ["refs:missing.clj:9" "refs:other.clj:4"] (:bounced stored))))
        (is (= 0 (ask/report ctx "All clean.")))
        (is (= 1 (count @sent)))
        (let [events (map json/parse-string (str/split-lines (read-text (state/history-path env))))
              rep (last (filter #(= "report" (get % "event")) events))]
          (is (= [1 1] (get rep "kit_checks")))
          (is (= 2 (get rep "kit_bounces")))
          (is (= {"first" [0 1]
                  "bounced" ["refs:missing.clj:9" "refs:other.clj:4"]
                  "waived" []
                  "open" []
                  "not_run" []}
                 (get rep "kit_result"))))))))

(deftest options-are-taken-after-the-role-too
  (let [calls (atom [])
        run (fn [& argv]
              (reset! calls [])
              (ask/run-cli (vec argv) {:env {}})
              (first @calls))]
    (with-redefs-fn {#'spawn/spawn (fn [_ target args effort _ keep _ _ kit]
                                     (swap! calls conj [target args effort keep kit]) 0)}
      (fn []
        (is (= ["implement" ["--spec" "x.json"] "high" false "ui"]
               (run "--effort" "high" "--kit" "ui" "implement" "--spec" "x.json")
               (run "implement" "--effort" "high" "--kit" "ui" "--spec" "x.json")
               (run "implement" "--spec" "x.json" "--effort" "high" "--kit" "ui")))
        (is (= ["quick" ["fix" "--keep" "in" "help"] "" true ""]
               (run "quick" "--keep" "fix" "--keep" "in" "help")) "the task text stays as written")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown option" (run "quick" "--efort" "high" "x")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no task text" (run "quick" "--spec" "x.json" "do")))))))
