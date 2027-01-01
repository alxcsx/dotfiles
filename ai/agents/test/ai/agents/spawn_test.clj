(ns ai.agents.spawn-test
  (:require [ai.agents.cooldown :as cooldown]
            [ai.agents.kit :as kit]
            [ai.agents.proc :as proc]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as bp]
            [cheshire.core :as json]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare write-text!)

(def ^:private ai-dir
  (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*)))))))

(deftest agent-argv-builds-each-agents-command
  (let [ctx {:env {} :which-fn (constantly "/bin/agent")}]
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "task"]
           (spawn/agent-argv ctx "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "--max-time" "2h" "task"]
           (spawn/agent-argv (assoc ctx :env {"ASK_MAX_TIME" "2h"}) "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "gemini-4-hydrogen-xhigh" "--effort" "xhigh" "-i" "task"]
           (spawn/agent-argv ctx "agy" "hydrogen" "xhigh" "task")))
    (is (= ["/bin/agent" "--model" "gpt-oss-120b-medium" "-i" "task"]
           (spawn/agent-argv ctx "agy" "gpt-oss" "" "task")))
    (is (= ["env" "OPENCODE_FLAGS=todo" "OPENCODE_CONFIG_CONTENT={\"model\":\"opencode/free\"}"
            "/bin/agent" "--standalone" "--prompt" "task"]
           (spawn/agent-argv ctx "opencode" "opencode/free" "high" "task")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"blocked"
                          (spawn/agent-argv ctx "omp" "beam-free" "" "task")))))

(deftest parent-session-reads-the-orchestrators-model
  (fs/with-temp-dir [root {}]
    (let [line (fn [model sidechain] (json/generate-string {"isSidechain" sidechain "message" {"model" model}}))
          env {"CLAUDE_CONFIG_DIR" (str root) "CLAUDE_CODE_SESSION_ID" "s1"}]
      (is (nil? (#'spawn/parent-session {})))
      (is (= ["s1" nil] (#'spawn/parent-session env)) "no transcript")
      (write-text! (fs/path root "projects" "p" "s1.jsonl")
                   (str/join "\n" [(line "claude-sonnet-x" false) (line "claude-haiku-x" true)
                                   (line "<synthetic>" false) "not json"]))
      (is (= ["s1" "claude-sonnet-x"] (#'spawn/parent-session env))))))

(deftest pick-role-and-explicit-target
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          roles-path (fs/path root "config" "roles.json")
          ctx {:bin-dir (str bin)
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (when (= cmd "claude") "/bin/claude"))}]
      (write-text! roles-path (json/generate-string
                               {"implement" {"agents" ["claude:sonnet"]}
                                "review" {"agents" ["claude:opus"]}}))
      (is (= ["implement" "claude" "sonnet"] (spawn/pick ctx "implement" {"claude" "ok"})))
      (is (= ["claude" "claude" "sonnet"] (spawn/pick ctx "claude:sonnet" {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no candidate"
                            (spawn/pick ctx "implement" {"claude" "out"}))))))

(deftest pick-prefers-the-free-copy-and-skips-cooling-models
  (fs/with-temp-dir [root {}]
    (let [now (atom 1000)
          paid "opencode-go/flash"
          model (fn [id cost] {"canonical_model_id" id "cost" {"input" cost "output" cost}})
          ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (fn [] @now)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          pick (fn [target] (vec (rest (spawn/pick ctx target {"omp" "ok" "agy" "ok"}))))]
      (write-text! (fs/path root "config" "roles.json")
                   (json/generate-string {"implement" {"agents" [(str "omp:" paid) "agy:hydrogen"]}
                                          "hard" {"agents" ["omp:opencode-go/pro"]}}))
      (is (= ["omp" paid] (pick "implement")) "no catalog, no swap")
      (write-text! (fs/path root ".cache" "opencode" "models.json")
                   (json/generate-string
                    {"opencode-go" {"models" {"flash" (model "x/flash" 1) "pro" (model "x/pro" 2)}}
                     "opencode" {"models" {"gratis" (model "x/flash" 0) "pro" (model "x/pro" 2)
                                           "other-free" (model "x/other" 0)}}}))
      (is (= ["opencode" "opencode/gratis"] (pick "implement") (pick (str "omp:" paid))))
      (is (= ["omp" "opencode-go/pro"] (pick "hard")) "a paid copy is not a free twin")
      (cooldown/record! ctx "opencode:opencode/gratis" "quota" 2000 "limit")
      (is (= ["omp" paid] (pick "implement") (pick (str "omp:" paid))))
      (cooldown/record! ctx (str "omp:" paid) "outage" 1500 "overloaded")
      (is (= ["agy" "hydrogen"] (pick "implement")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cooling down" (pick (str "omp:" paid))))
      (reset! now 1600)
      (is (= ["omp" paid] (pick "implement")) "the shorter cooldown is over")
      (cooldown/clear! ctx "opencode:opencode/gratis")
      (is (= ["opencode" "opencode/gratis"] (pick "implement"))))))

(deftest pick-uses-up-expiring-quota-first
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          rows {"codex" "ok" "agy" "ok" "claude" "ok"}
          pick (fn [& expiring] (vec (rest (spawn/pick ctx "implement" rows (set expiring)))))]
      (write-text! (fs/path root "config" "roles.json")
                   (json/generate-string {"implement" {"agents" ["omp:openai-codex/sol" "agy:hydrogen" "claude:sonnet"]
                                                       "expiring" ["agy:neon"]}}))
      (is (= ["omp" "openai-codex/sol"] (pick)))
      (is (= ["agy" "neon"] (pick "agy")))
      (is (= ["claude" "sonnet"] (pick "claude")) "a ranked model moves up too")
      (cooldown/record! ctx "agy:neon" "quota" 2000 "limit")
      (is (= ["omp" "openai-codex/sol"] (pick "agy")) "a quota error skips the whole pool")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ask --enable agy:neon"
                            (spawn/pick ctx "agy:hydrogen" rows)))
      (cooldown/record! ctx "agy:neon" "outage" 2000 "overloaded")
      (is (= ["agy" "hydrogen"] (pick "agy")) "an outage skips only its model"))))

(deftest local-role-never-leaves-the-machine
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          big-spec {"goal" "g" "files" ["a" "b"]}
          route (fn [target] (first (#'spawn/route-task ctx target [] big-spec {"local" {} "quick" {}} false)))
          argv (fn [model] (#'spawn/child-argv ctx "omp" model "" "task" {} "off" "" {} []))]
      (write-text! (fs/path root "config" "roles.json")
                   (json/generate-string {"local" {"agents" ["opencode:opencode/x-free" "omp:opencode-go/flash"
                                                             "omp:llamacpp/local-fast"]}}))
      (is (= ["local" "omp" "llamacpp/local-fast"] (spawn/pick ctx "local" {"llamacpp" "ok" "omp" "ok"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no candidate"
                            (spawn/pick ctx "local" {"llamacpp" "out" "omp" "ok"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no candidate"
                            (do (write-text! (fs/path root "config" "roles.json")
                                             (json/generate-string {"read" {"agents" ["omp:opencode-go/flash"]}}))
                                (spawn/pick ctx "read" {"opencode-go" "ok" "omp" "ok"})))
          "read is as private as local")
      (is (= ["local" "implement"] (map route ["local" "quick"])) "a big spec upgrades quick, not local")
      (is (some #{"--offline"} (argv "local-code")))
      (is (some #(str/ends-with? % "omp/local.yml") (argv "llamacpp/local-code")))
      (is (not-any? #{"--offline"} (argv "opencode-go/flash"))))))

(deftest role-with-a-model-keeps-the-role-and-runs-only-that-model
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          pick (fn [target] (spawn/pick ctx target {"llamacpp" "ok" "omp" "ok" "agy" "ok"}))]
      (write-text! (fs/path root "config" "roles.json")
                   (json/generate-string {"read" {"agents" ["omp:llamacpp/local-read"]}
                                          "review" {"agents" ["agy:hydrogen"]}}))
      (is (= ["read" "omp" "llamacpp/local-read"] (pick "read")))
      (is (= ["read" "omp" "llamacpp/local-general"] (pick "read:local-general")))
      (is (= ["read" "omp" "llamacpp/local-fast"] (pick "read:omp:llamacpp/local-fast")))
      (is (= ["review" "agy" "sonnet"] (pick "review:agy:sonnet")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only runs this machine's models"
                            (pick "read:agy:hydrogen")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only runs this machine's models"
                            (pick "read:opencode-go/flash")))
      (is (= [["read:local-general" "explicit"] "read"]
             (let [roles {"read" {}}]
               [(#'spawn/route-task ctx "read:local-general" [] nil roles false)
                (first (#'spawn/role-pin roles "read:local-general"))]))
          "the full target is recorded, so a respawn keeps the model"))))

(deftest local-only-refuses-what-may-leave-the-machine
  (let [roles {"local" {} "read" {} "quick" {} "implement" {}}
        require-local! #(#'spawn/require-local! roles %)]
    (doseq [target ["local" "read" "read:local-general" "omp:llamacpp/local-code"]]
      (is (nil? (require-local! target)) target))
    (doseq [target ["quick" "implement" "claude" "claude:opus" "omp:opencode-go/flash" "implement:local-code"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"local-only is on" (require-local! target)) target))
    (is (= "local" (first (#'spawn/route-task {} "auto" [] nil roles true)))
        "auto picks local without asking the cloud judge")))

(deftest sandbox-level-comes-from-flag-spec-then-role
  (let [ctx {:platform "linux" :which-fn (fn [cmd] (str "/bin/" cmd))}
        level (fn [ctx agent model sudo & wanted] (#'spawn/sandbox-level ctx agent model sudo wanted))]
    (is (= "off" (level ctx "omp" "local-code" "" "off" "on" "offline")))
    (is (= "on" (level ctx "omp" "local-code" "" "" "on" "offline")))
    (is (= "offline" (level ctx "omp" "local-code" "" "" nil "offline")))
    (is (= "on" (level ctx "omp" "x/y" "" "" nil nil)))
    (is (= "off" (level ctx "agy" "hydrogen" "" "on")) "on is best effort")
    (doseq [[ctx agent model sudo] [[ctx "omp" "x/y" ""]
                                    [ctx "agy" "hydrogen" ""]
                                    [ctx "omp" "local-code" "reason"]
                                    [(assoc ctx :platform "macos") "omp" "local-code" ""]
                                    [(assoc ctx :which-fn (constantly nil)) "omp" "local-code" ""]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no offline sandbox"
                            (level ctx agent model sudo "offline"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown sandbox"
                          (level ctx "omp" "local-code" "" "none")))))

(deftest local-overlay-disables-every-cloud-provider
  (let [read-yaml #(yaml/parse-string (slurp (str (fs/path ai-dir "omp" %))))
        config (read-yaml "config.yml")
        overlay (read-yaml "local.yml")]
    (is (= (disj (set (:enabledProviders config)) "llamacpp") (set (:disabledProviders overlay))))
    (is (= (set (keys (:modelRoles config))) (set (keys (:modelRoles overlay)))))
    (is (every? #(str/starts-with? % "llamacpp/") (vals (:modelRoles overlay))))))

(deftest role-trims-context-and-tools
  (let [argv (#'spawn/apply-role-profile {} ["omp" "task"] {"context" false "tools" ["read" "grep"] "rules" "Data only."})]
    (is (= #{"--no-context-files" "--tools=read,grep" "--append-system-prompt=Data only."}
           (set (butlast (rest argv)))))
    (is (= ["omp" "task"] (#'spawn/apply-role-profile {} ["omp" "task"] {})))))

(deftest kit-precedence-argv-brief-and-respawn-base
  (fs/with-temp-dir [root {}]
    (let [repo (fs/create-dirs (fs/path root "repo"))
          bin (fs/create-dirs (fs/path root "bin"))
          skill-a (fs/create-dirs (fs/path root "skills" "debunk"))
          _ (write-text! (fs/path skill-a "SKILL.md") "# Debunk")
          _ (write-text! (fs/path root "config" "kits.json")
                         (json/generate-string
                          {"debunk" {"brief" "Debunk brief." "skills" ["own/debunk" "acme/pack/missing"] "checks" ["refs"]}
                           "writer" {"brief" "Writer brief." "skills" ["own/debunk"] "checks" ["prose"]}}))
          _ (write-text! (fs/path root "config" "roles.json")
                         (json/generate-string
                          {"ui" {"agents" ["omp:openai-codex/sol" "claude:sonnet"] "kit" ["writer"] "only_mcp" "firefox-devtools"}
                           "plain" {"agents" ["omp:openai-codex/sol"]}}))
          _ (bp/shell {:dir (str repo) :out :discard :err :discard} "git" "init" "-q")
          _ (bp/shell {:dir (str repo) :out :discard :err :discard} "git" "config" "user.email" "t@e.com")
          _ (bp/shell {:dir (str repo) :out :discard :err :discard} "git" "config" "user.name" "T")
          _ (write-text! (fs/path repo "a.txt") "v1\n")
          _ (bp/shell {:dir (str repo) :out :discard :err :discard} "git" "add" "a.txt")
          _ (bp/shell {:dir (str repo) :out :discard :err :discard} "git" "commit" "-m" "init")
          env {"HOME" (str root) "PATH" (System/getenv "PATH")
               "XDG_STATE_HOME" (str (fs/path root "state"))
               "XDG_DATA_HOME" (str (fs/path root "data"))
               "HC_TERMINAL_ID" "boss"}
          ctx {:bin-dir (str bin) :cwd (str repo) :env env :hc "hc" :platform "linux"
               :now-fn (constantly 1000) :mono-fn (constantly 1.0) :sleep-fn (fn [_] nil)
               :token-hex (let [n (atom 0)] (fn [k] (apply str (repeat k (format "%02x" (swap! n inc))))))
               :which-fn (fn [cmd] (when (#{"omp" "claude" "setpriv"} cmd) (str "/bin/" cmd)))
               :check-seconds 90 :kit-check-seconds 180}]
      (is (= ["debunk"] (kit/resolve-kits ctx "debunk" ["writer"] ["writer"])))
      (is (= ["writer"] (kit/resolve-kits ctx "" ["writer"] ["debunk"])))
      (is (= ["debunk"] (kit/resolve-kits ctx "" nil ["debunk"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown kit 'nope'.*debunk.*writer"
                            (kit/resolve-kits ctx "nope" nil nil)))

      (let [argv-no-kit (#'spawn/child-argv ctx "omp" "openai-codex/sol" "" "task" {} "off" "" {} [])]
        (is (not-any? #(str/starts-with? % "--skill") argv-no-kit))
        (is (not-any? #(= "--no-skills" %) argv-no-kit)))

      (let [bundle (kit/resolve-kit-bundle ctx ["debunk"])
            omp-argv (#'spawn/child-argv ctx "omp" "openai-codex/sol" "" "task" {} "off" "" {}
                                         (:argv (kit/launch-additions ctx "omp" bundle)))
            omp-task (:task (kit/launch-additions ctx "omp" bundle))
            claude-task (:task (kit/launch-additions ctx "claude" bundle))]
        (is (some #(= (str "--skill=" skill-a) %) omp-argv))
        (is (not-any? #(= "--no-skills" %) omp-argv))
        (is (str/includes? omp-task "Debunk brief."))
        (is (not (str/includes? omp-task "SKILL.md")))
        (is (str/includes? claude-task "Debunk brief."))
        (is (str/includes? claude-task (str skill-a "/SKILL.md"))))

      (let [watcher-cmds (atom [])
            hc-cmds (atom [])
            err-buf (java.io.StringWriter.)]
        (with-redefs [spawn/quota* (constantly [{"codex" "ok" "claude" "ok"} false #{}])
                      proc/detach! (fn [opts] (swap! watcher-cmds conj (:cmd opts)) nil)
                      spec/run (fn [c argv & [opts]]
                                 (if (= "hc" (first argv))
                                   (do (swap! hc-cmds conj argv) {:exit 0 :out "" :err ""})
                                   (proc/run-capture {:cmd (mapv str argv) :env (:env c) :dir (or (:dir opts) (:cwd c))} nil)))]
          (binding [*err* err-buf]
            (#'spawn/launch! ctx "boss" {"target" "ui" "args" ["fix" "layout"] "effort" "" "sudo" ""
                                         "keep" false "sandbox" "off" "review_of" "" "cwd" (str repo)
                                         "attempt" 0 "limits" {} "kit" ["debunk"]})))
        (is (= {"debunk" (kit/kit-version ctx "debunk")}
               (get (first (filter #(= "start" (get % "event")) (spawn/read-history ctx)))
                    "kit_version")))
        (is (= #{"prompt" "routing" "harness" "gate"}
               (set (keys (get (first (filter #(= "start" (get % "event")) (spawn/read-history ctx))) "config")))))
        (is (str/includes? (str err-buf) "acme/pack/missing") "missing skill warns instead of stopping")
        (is (= 240 (nth (first @watcher-cmds) 3)))
        (let [launch-file (first (fs/glob (fs/path root "state/agents/launches") "*.json"))
              launch1 (state/read-json launch-file)
              base1 (get launch1 "diff_base")]
          (is (= ["debunk"] (get launch1 "kit")))
          (is (= "flag" (get launch1 "kit_by")))
          (is (some? (get base1 "commit")))
          (write-text! (fs/path repo "a.txt") "v2 partial work\n")
          (with-redefs [spawn/quota* (constantly [{"codex" "ok" "claude" "ok"} false #{}])
                        proc/detach! (fn [_] nil)
                        spec/run (fn [c argv & [opts]]
                                   (if (= "hc" (first argv))
                                     {:exit 0 :out "" :err ""}
                                     (proc/run-capture {:cmd (mapv str argv) :env (:env c) :dir (or (:dir opts) (:cwd c))} nil)))]
            (spawn/respawn ctx "boss" launch1))
          (let [launch-files (sort (fs/glob (fs/path root "state/agents/launches") "*.json"))
                launch2 (state/read-json (first (remove #{launch-file} launch-files)))]
            (is (= ["debunk"] (get launch2 "kit")))
            (is (= base1 (get launch2 "diff_base")) "respawn reuses first diff_base")))))))

(deftest kits-are-chosen-from-the-files-a-spec-may-write
  (fs/with-temp-dir [root {}]
    (let [git #(apply bp/shell {:dir (str root) :out :discard :err :discard} "git" %&)
          ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin"))) :cwd (str root)
               :env {"HOME" (str root) "PATH" (System/getenv "PATH")}}
          choose (fn [files & {:as more}] (kit/choose-kits ctx (merge {:files files :auto? true} more)))]
      (fs/create-dirs (fs/path root "config"))
      (fs/copy (fs/path (state/module-dir) "config" "kits.json") (fs/path root "config" "kits.json"))
      (write-text! (fs/path root "hub/lib/page.ex") "")
      (write-text! (fs/path root "hub/assets/app.css") "")
      (git "init" "-q")
      (git "add" ".")
      (testing "listed files, directories and globs"
        (is (= [["elixir"] "auto"] (choose ["hub/lib/new.ex" "hub/test/new_test.exs"])))
        (is (= [["elixir"] "auto"] (choose ["hub"])) "css inside a directory is not enough for ui")
        (is (= [["elixir"] "auto"] (choose ["hub/**"])))
        (is (= #{"elixir" "ui"} (set (first (choose ["hub/lib/new.ex" "hub/assets/app.css"])))))
        (is (= #{"clojure" "testing"} (set (first (choose ["test/a_test.clj"])))) "only tests may change")
        (is (= [[] "none"] (choose ["README.md"]) (choose []) (choose nil))))
      (testing "an explicit choice wins, and none turns kits off"
        (is (= [["writer"] "flag"] (choose ["a.ex"] :flag "writer" :spec ["ui"])))
        (is (= [["writer"] "spec"] (choose ["a.ex"] :spec ["writer"] :role ["ui"])))
        (is (= [[] "off"] (choose ["a.ex"] :flag "none" :role ["ui"]) (choose ["a.ex"] :spec ["none"]))))
      (testing "role kits stay, with the automatic ones added"
        (is (= [["ui" "elixir"] "auto"] (choose ["a.ex" "a.css"] :role ["ui"])))
        (is (= [["ui"] "role"] (choose ["a.ex"] :role ["ui"] :auto? false)))))))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))

(deftest pick-orders-kit-candidates-after-expiring-and-before-agents
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          rows {"claude" "ok" "agy" "ok" "codex" "ok"}]
      (write-text! (fs/path root "config" "roles.json")
                   (json/generate-string
                    {"implement" {"agents" ["claude:sonnet" "agy:hydrogen"]
                                  "expiring" ["agy:neon"]
                                  "kits" {"ui" ["claude:opus" "omp:openai-codex/gpt-6.2-sol"]
                                          "testing" ["claude:haiku"]}}}))
      (let [pick (fn [rows kits] (vec (rest (spawn/pick ctx "implement" rows #{} kits))))]
        (is (= ["claude" "sonnet"] (pick rows [])) "no kit keeps agents order")
        (is (= ["claude" "opus"] (pick rows ["ui"]))
            "kit candidates go before the role's agents")
        (is (= ["omp" "openai-codex/gpt-6.2-sol"] (pick (assoc rows "claude" "out") ["ui"]))
            "kit candidates keep the quota rules")
        (is (= ["claude" "haiku"] (pick rows ["testing" "ui"]))
            "the run's kit order decides candidate order")
        (is (= ["claude" "opus"] (pick rows ["ui" "testing"])))
        (cooldown/record! ctx "claude:opus" "outage" 2000 "limit")
        (is (= ["omp" "openai-codex/gpt-6.2-sol"] (pick rows ["ui"]))
            "kit candidates keep the cooldown rules")
        (write-text! (fs/path root "config" "disabled.json") (json/generate-string ["claude:opus"]))
        (cooldown/clear! ctx "claude:opus")
        (is (= ["omp" "openai-codex/gpt-6.2-sol"] (pick rows ["ui"]))
            "kit candidates keep the disabled rules")))))
