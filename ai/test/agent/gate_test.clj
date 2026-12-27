(ns agent.gate-test
  (:require [agent.gate :as gate]
            [agent.gate-io :as gate-io]
            [agent.gate.scratch :as scratch]
            [agent.gate.shell :as shell]
            [agent.proc :as agent-proc]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare decision)

(def ^:private launcher (str (fs/real-path "ai/bin/agent-gate")))

(deftest allows-installed-internal-tool
  (fs/with-temp-dir [root {}]
    (let [command (str (fs/parent launcher) "/privileged-request check")
          result (decision root {"tool_name" "Bash" "tool_input" {"command" command}} {})]
      (is (= "allow" (get result "permissionDecision")))
      (is (= "Trusted internal tool." (get result "permissionDecisionReason"))))))

(deftest delegated-write-permission-decisions
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          env {"ASK_WORKSPACE" root "ASK_SPEC_FILES" "src/**" "ASK_OUT_OF_SCOPE" "deny"}
          write-to (fn [path env]
                     (decision root {"tool_name" "Write" "tool_input" {"file_path" path} "cwd" root} env))]
      (is (= "allow" (get (write-to "src/main.clj" env) "permissionDecision")))
      (let [out-of-scope (write-to "README.md" env)]
        (is (= "deny" (get out-of-scope "permissionDecision")))
        (is (str/includes? (get out-of-scope "permissionDecisionReason" "") "src/**")))
      (let [read-only (write-to "src/main.clj" (assoc env "ASK_READONLY" "1"))]
        (is (= "deny" (get read-only "permissionDecision")))
        (is (str/includes? (get read-only "permissionDecisionReason" "") "read-only"))))))

(deftest batch-limits-use-strict-integers
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          env {"ASK_WORKSPACE" root "ASK_SPEC_FILES" "src/**" "ASK_WORKER_NAME" "worker"
               "AGENT_GATE_DIR" (str (fs/path root "gate")) "ASK_BATCH_STEP" "1"}
          calls (fs/path root "gate/calls/worker.json")
          payload {"tool_name" "Write" "tool_input" {"file_path" "src/main.clj"} "cwd" root}
          write-with-limit #(decision root payload (assoc env "ASK_BATCH_WRITE" %))]
      (doseq [threshold ["1_0" "9223372036854775808" "1.0" "true"]]
        (is (= "allow" (get (write-with-limit threshold) "permissionDecision")))
        (is (not (fs/exists? calls))))
      (fs/create-dirs (fs/parent calls))
      (doseq [count [true false 1.5 "8"]]
        (spit (str calls) (json/generate-string {"write" count}))
        (let [result (write-with-limit "  +1  ")]
          (is (= "deny" (get result "permissionDecision")))
          (is (str/includes? (get result "permissionDecisionReason") "1 write calls"))))
      (spit (str calls) "{\"write\":9223372036854775808}")
      (is (str/includes? (get (write-with-limit "1") "permissionDecisionReason")
                         "9223372036854775809 write calls")))))

(deftest agy-stop-hands-over-the-last-reply-or-the-error
  (fs/with-temp-dir [root {}]
    (let [transcript (str (fs/path root "transcript.jsonl"))
          calls (atom [])
          steps [{"type" "PLANNER_RESPONSE" "content" "old"} {"type" "USER_INPUT" "content" "go"}
                 {"type" "PLANNER_RESPONSE" "content" "the answer"} {"type" "GENERIC" "content" "tool"}
                 {"type" "PLANNER_RESPONSE" "content" ""}]
          stop! (fn [payload] (#'gate/agy-output {"ASK_PARENT" "boss"} (assoc payload "transcriptPath" transcript) "stop"))]
      (spit transcript "")
      (spit (str (fs/path root "transcript_full.jsonl")) (str/join "\n" (map json/generate-string steps)))
      (with-redefs-fn {#'agent-proc/run-process (fn [{:keys [cmd in]} _] (swap! calls conj [(last cmd) in]) {:exit 0})}
        (fn []
          (is (= {} (stop! {"terminationReason" "NO_TOOL_CALL" "fullyIdle" true})))
          (stop! {"terminationReason" "NO_TOOL_CALL" "fullyIdle" false})
          (stop! {"terminationReason" "USER_CANCELED"})
          (stop! {"terminationReason" "ERROR" "error" "quota"})))
      (is (= [["--report" "the answer"]] (butlast @calls)))
      (is (= "--failure" (first (last @calls))))
      (is (str/includes? (second (last @calls)) "quota")))))

(deftest stop-bounce-formats-decision-per-agent
  (let [bounce-res {:exit 5 :out "Kit check failed:\n- [refs:x.clj:1] missing\n" :err ""}]
    (testing "agy gets continue on exit 5, empty map on exit 0"
      (with-redefs [agent-proc/run-process (fn [_ _] bounce-res)]
        (is (= {"decision" "continue" "reason" "Kit check failed:\n- [refs:x.clj:1] missing"}
               (#'gate/agy-output {"ASK_PARENT" "boss"} {"terminationReason" "NO_TOOL_CALL" "fullyIdle" true} "stop"))))
      (with-redefs [agent-proc/run-process (fn [_ _] {:exit 0 :out "" :err ""})]
        (is (= {} (#'gate/agy-output {"ASK_PARENT" "boss"} {"terminationReason" "NO_TOOL_CALL" "fullyIdle" true} "stop")))))
    (testing "claude/omp/opencode get block on exit 5 and nothing on exit 0"
      (with-redefs [agent-proc/run-process (fn [_ _] bounce-res)]
        (let [out (with-out-str
                    (with-in-str (json/generate-string {"last_assistant_message" "done"})
                      (let [res (#'gate/report-stop! {"ASK_PARENT" "boss"} {"last_assistant_message" "done"})]
                        (when-let [{:keys [reason]} res]
                          (#'gate/print-json {"decision" "block" "reason" reason})))))]
          (is (= {"decision" "block" "reason" "Kit check failed:\n- [refs:x.clj:1] missing"}
                 (json/parse-string out)))))
      (with-redefs [agent-proc/run-process (fn [_ _] {:exit 0 :out "" :err ""})]
        (is (nil? (#'gate/report-stop! {"ASK_PARENT" "boss"} {"last_assistant_message" "done"})))))))

(deftest report-stop-forwards-work-and-marks-permission-waits
  (let [captured (atom nil)]
    (with-redefs [agent-proc/run-process (fn [opts _]
                                           (reset! captured opts)
                                           {:exit 0 :out "" :err ""})]
      (is (nil? (#'gate/report-stop! {"ASK_PARENT" "boss"}
                                      {"last_assistant_message" "done"
                                       "tokens" {"input" 2}
                                       "work" {"requests" 3 "calls" 4
                                               "models" {"openai-codex/gpt-6.2-sol" 3}}}))))
    (is (= {"input" 2}
           (json/parse-string (get-in @captured [:env "ASK_TOKENS"]))))
    (is (= {"requests" 3 "calls" 4 "models" {"openai-codex/gpt-6.2-sol" 3}}
           (json/parse-string (get-in @captured [:env "ASK_WORK"])))))
  (let [out (with-out-str
              (#'gate/emit! {"ASK_OUTBOX" "/tmp/out"} "omp" "bash"
                             ["allow" "Approved by orchestrator" 3 true "git-write"]))
        hook (get (json/parse-string out) "hookSpecificOutput")]
    (is (= true (get hook "permissionWait")))
    (is (= "allow" (get hook "permissionDecision"))))
  (let [out (with-out-str
              (#'gate/emit! {"ASK_OUTBOX" "/tmp/out"} "omp" "bash"
                             ["allow" "Trusted internal tool." 0 nil]))
        hook (get (json/parse-string out) "hookSpecificOutput")]
    (is (not (contains? hook "permissionWait")))))

(deftest gate-io-files-and-message
  (fs/with-temp-dir [root {}]
    (let [dir (str (fs/path root "requests"))
          req-a (str (fs/path dir "req-1.req.json"))
          req-b (str (fs/path dir "req-2.req.json"))]
      (fs/create-dirs dir)
      (spit req-a (json/generate-string {"id" "req-1" "tag" "write" "worker" "w1" "command" "rm -rf x"}))
      (spit req-b (json/generate-string {"id" "req-2" "tag" "shell" "worker" "w2" "path" "/etc"}))
      (is (= ["req-1" "req-2"] (mapv #(get % "id") (gate-io/pending-requests dir))))
      (is (= (str (fs/path dir "req-1.decision.json"))
             (gate-io/write-decision! dir "req-1" "allow" "ok")))
      (is (= {"decision" "allow" "reason" "ok"}
             (json/parse-string (slurp (str (fs/path dir "req-1.decision.json"))))))
      (is (= ["req-2"] (mapv #(get % "id") (gate-io/pending-requests dir))))
      (gate-io/drop-request-files! dir "req-1")
      (is (not (fs/exists? (fs/path dir "req-1.req.json"))))
      (is (not (fs/exists? (fs/path dir "req-1.decision.json"))))
      (gate-io/drop-request-files! {:request req-b
                                    :decision (str (fs/path dir "req-2.decision.json"))})
      (is (empty? (gate-io/pending-requests dir)))
      (is (= [] (gate-io/pending-requests (str (fs/path root "missing")))))))
  (testing "message formatting"
    (is (= (str "PERM_REQUEST(req-1) [write] from w1 (omp Bash): rm -rf x — decide: "
                "ask --allow req-1 | ask --deny req-1 '<reason>'")
           (gate-io/perm-request-message
            {"id" "req-1" "tag" "write" "worker" "w1" "command" "rm  -rf\nx"} "omp Bash")))
    (is (= (str "PERM_REQUEST(req-2) [shell] from w2: /etc — decide: "
                "ask --allow req-2 | ask --deny req-2 '<reason>'")
           (gate-io/perm-request-message
            {"id" "req-2" "tag" "shell" "worker" "w2" "path" "/etc"})))))

(deftest sandboxed-children-delete-their-own-temporary-folders
  (let [env {"PATH" (System/getenv "PATH") "ASK_OUTBOX" "/tmp/outbox-1/x" "ASK_WORKSPACE" "/tmp/project"}
        own? (fn [env cmd] (scratch/own-cleanup? env cmd (shell/parse-command env cmd)))]
    (doseq [cmd ["d=$(mktemp -d); echo hi > \"$d/a\"; rm -rf \"$d\""
                 "d=$(mktemp -d) && echo hi > \"$d/a\"; echo exit=$?; rm -rf \"$d\""
                 "d=\"$(mktemp -d -t foo.XXXX)\"\nrm -r -f -- \"${d}\""
                 "d=$(mktemp -d /tmp/foo.XXXX); rm -rf \"$d\""
                 "a=$(mktemp -d); b=$(mktemp -d); rm -rf \"$a\" \"$b\""
                 "rm -rf /tmp/build && mkdir /tmp/build"
                 "rm -rf '/tmp/a.b' /tmp/c; rm file.txt"
                 "docker run --rm x; rm -rf /tmp/a"]]
      (is (own? env cmd) cmd)
      (is (not (own? (dissoc env "ASK_OUTBOX") cmd)) (str "unsandboxed: " cmd)))
    (doseq [cmd ["rm -rf src" "rm -rf /tmp" "rm -rf /tmp/" "rm -rf /tmp/." "rm -rf /tmp/.." "rm -rf /tmp/../home"
                 "rm -rf /tmp/a/../../home" "rm -rf /tmp/link/x" "rm -rf /tmp/*" "rm -rf /tmp/{a,../home}"
                 "rm -rf /tmp/a src" "rm -rf /tmp/a; rm -rf src" "rm -rf /tmp/project" "rm -rf /tmp/outbox-1"
                 "rm -rf \"$d\"" "rm -rf \"$d\"; d=$(mktemp -d)"
                 "d=$(mktemp -d); rm -rf $d" "d=$(mktemp -d); rm -rf \"$d/x\"" "d=$(mktemp -d); rm -rf \"${d%/*}\""
                 "d=$(mktemp -d); d=src; rm -rf \"$d\"" "d=$(mktemp -d); d+=/..; rm -rf \"$d\""
                 "d+=$(mktemp -d); rm -rf \"$d\"" "d=$(mktemp -d)/..; rm -rf \"$d\""
                 "d=$(mktemp -d); read d; rm -rf \"$d\"" "d=$(mktemp -d); printf -v d src; rm -rf \"$d\""
                 "d=$(mktemp -d); for d in src; do rm -rf \"$d\"; done" "d=$(mktemp -d); eval d=src; rm -rf \"$d\""
                 "false && d=$(mktemp -d); rm -rf \"$d\"" "d=$(mktemp -d) & rm -rf \"$d\""
                 "d=$(mktemp -d) true; rm -rf \"$d\"" "(d=$(mktemp -d)); rm -rf \"$d\""
                 "d=$(mktemp -d | head -1); rm -rf \"$d\"" "d=$(mktemp); rm -rf \"$d\""
                 "d=$(mktemp -d ../out.XXXX); rm -rf \"$d\"" "d=$(mktemp -d /home/out.XXXX); rm -rf \"$d\""
                 "d=$(mktemp -d out.XXXX); rm -rf \"$d\"" "d=$(mktemp -d -t ../out.XXXX); rm -rf \"$d\""
                 "d=$(mktemp -d -p src); rm -rf \"$d\""
                 "mktemp() { echo src; }; d=$(mktemp -d); rm -rf \"$d\""
                 "rm -rf /tmp/a; ls | xargs rm -rf" "rm -rf /tmp/a; sh -c 'rm -rf src'"
                 "rm -rf /tmp/a; /bin/rm -rf src" "rm -rf /tmp/a; env rm -rf src" "rm -rf 'unterminated"]]
      (is (not (own? env cmd)) cmd))
    (testing "other reviews still apply"
      (is (= "network-cmd" (shell/shell-review-tag "rm -rf /tmp/a; curl x" (constantly true))))
      (is (= "git-write" (shell/shell-review-tag "rm -rf /tmp/a; git push" (constantly true))))
      (is (= "recursive-rm" (shell/shell-review-tag "rm -rf a" (constantly false)))))))

(deftest review-kind-reaches-the-journal
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "history.jsonl"))
          env {"AGENT_GATE_HISTORY" file}
          request {"worker" "t1" "client" "omp" "tool" "bash" "tag" "git-write" "at" 5}]
      (gate-io/log-decision! env request "allow" "")
      (is (not (fs/exists? file)) "an unsandboxed gate journals its own decision")
      (gate-io/log-decision! env (assoc request "sandboxed" true) "deny" "no")
      (is (= ["gate" "t1" "git-write" "deny" "no"]
             (mapv (json/parse-string (slurp file)) ["event" "name" "tag" "decision" "reason"]))))))

(defn- decision [root payload env]
  (let [{:keys [exit out err]}
        @(proc/process {:cmd [launcher "--client" "claude"]
                        :dir (str root)
                        :env (merge {"HOME" (str root) "PATH" (System/getenv "PATH")} env)
                        :in (json/generate-string payload)
                        :out :string :err :string})]
    (is (zero? exit) err)
    (get (json/parse-string out) "hookSpecificOutput")))
