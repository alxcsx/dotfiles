(ns ai.agents.gate-test
  "The permission gate refuses unsafe actions and journals only sandboxed decisions."
  (:require [ai.agents.gate :as gate]
            [ai.agents.gate-io :as gate-io]
            [ai.agents.gate.scratch :as scratch]
            [ai.agents.gate.shell :as shell]
            [ai.agents.proc :as agent-proc]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare decision)

(def ^:private launcher (str (fs/real-path "ai/agents/bin/agent-gate")))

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
      (spit (str (fs/path dir "req-bad.req.json")) "{bad")
      (spit (str (fs/path dir "req-empty.req.json")) "{}")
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

(deftest hard-boundaries-refuse-privileged-and-terminal-control
  (let [pre (fn [env command]
              (#'gate/evaluate-pre (assoc env "HOME" "/home/alice") {"tool_name" "Bash" "tool_input" {"command" command}
                                                                     "cwd" "/w"} "claude"))]
    (doseq [command ["sudo apt update"
                     "rm -rf /"
                     "rm -rf ~"
                     "hc send other hi"
                     "git commit --no-verify -m x"
                     "claude plugin enable foo"]]
      (let [[decision reason] (pre {"HC_TERMINAL_ID" "kid"} command)]
        (is (= "deny" decision) command)
        (is (seq reason) command)))
    (is (= ["allow" "Trusted internal tool."]
           (take 2 (pre {"HC_TERMINAL_ID" "kid"} "privileged-request check"))))
    (is (nil? (pre {} "echo ok")) "ordinary shell commands are left to the client")))

(deftest commits-need-the-persons-grant
  (fs/with-temp-dir [root {}]
    (let [repo (str (fs/real-path root))
          git #(apply proc/shell {:dir repo :out :string} "git" %&)
          pre (fn [command]
                (first (#'gate/evaluate-pre {"HOME" repo "PATH" (System/getenv "PATH")}
                                            {"tool_name" "Bash" "tool_input" {"command" command} "cwd" repo}
                                            "claude")))]
      (git "init" "-q")
      (is (= "deny" (pre "git commit -m x")))
      (is (= "deny" (pre "git add . && git commit -m x")))
      (is (= "deny" (pre "git config agent.commits always")))
      (is (nil? (pre "git log --grep 'git commit'")))
      (git "config" "agent.commits" "once")
      (is (nil? (pre "git commit -m x")))
      (is (nil? (pre "git commit -m x")) "a failed commit can retry")
      (git "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" "x")
      (is (= "deny" (pre "git commit -m y")) "the one-time grant is used up")
      (git "config" "agent.commits" "always")
      (is (nil? (pre (str "cd " repo " && git commit -m y"))))
      (git "config" "--unset" "agent.commits")
      (doseq [command ["env git commit -m x" "A=1 git commit -m x" "/usr/bin/git commit -m x"
                       "if true; then git commit -m x; fi" "bash -c 'git commit -m x'"
                       "git --git-dir .git commit -m x" "git merge --no-ff topic"
                       "git -c a=b config agent.commits always" "git -C \"a b\" config \"agent.commits\" once"
                       "echo 'commits = always' >> .git/config"]]
        (is (= "deny" (pre command)) command))
      (doseq [command ["git config --get agent.commits" "grep 'git config agent.commits' README.md"
                       "cat > doc.md <<EOF\ngit commit -m x\nEOF"]]
        (is (nil? (pre command)) command))
      (git "config" "agent.commits" "always")
      (let [other (str (fs/create-dirs (fs/path root "my commit other")))]
        (proc/shell {:dir other} "git" "init" "-q")
        (doseq [command [(str "git add commit.clj && cd '" other "' && git commit -m x")
                         (str "git -c a=b -C '" other "' commit -m x")
                         (str "git commit -m a && cd -- '" other "' && git commit -m b")]]
          (is (= "deny" (pre command)) command))
        (proc/shell {:dir other} "git" "config" "agent.commits" "once")
        (is (= "deny" (pre (str "cd '" other "' && git commit -m a && git commit -m b"))))
        (is (nil? (pre (str "cd '" other "' && git commit -m a"))))))))

(deftest delegated-workers-cannot-control-other-agents-or-gate-state
  (fs/with-temp-dir [root {}]
    (let [workspace (str (fs/create-dirs (fs/path root "project")))
          gate (str (fs/create-dirs (fs/path root "gate")))
          env {"HOME" (str root) "ASK_PARENT" "boss" "ASK_WORKSPACE" workspace "AGENT_GATE_DIR" gate
               "HC_TERMINAL_ID" "kid" "PATH" (System/getenv "PATH")}
          pre (fn [env command]
                (#'gate/evaluate-pre env {"tool_name" "Bash" "tool_input" {"command" command}
                                          "cwd" workspace} "claude"))]
      (doseq [command ["ask --allow req-1"
                       "ask --deny req-1 not-mine"
                       "hc send boss hi"
                       "env FOO=1 hc kill boss"
                       (str "cat " gate "/requests/req-1.req.json")]]
        (let [[decision reason] (pre env command)]
          (is (= "deny" decision) command)
          (is (seq reason) command)))
      (is (= ["allow" "Trusted internal tool."]
             (take 2 (pre env "ask --pending"))))
      (is (= ["allow" "Trusted internal tool."]
             (take 2 (pre env "ask --reply 'done'"))))
      (is (nil? (pre env "echo ok")))
      (let [other (str (fs/create-dirs (fs/path root "other")))]
        (is (= "deny" (first (pre (assoc env "ASK_WORKSPACE" other) "echo ok")))
            "the working directory must stay inside the workspace")))))

(deftest project-boundary-follows-symlinks-and-rejects-traversal-and-harness-uris
  ;; Not under /tmp: the gate lets every project write there.
  (fs/with-temp-dir [root {:dir (str (fs/create-dirs (fs/path (System/getProperty "user.home") ".cache")))}]
    (let [root (str (fs/real-path root))
          workspace (str (fs/create-dirs (fs/path root "project")))
          outside (str (fs/create-dirs (fs/path root "outside")))
          link (fs/create-sym-link (fs/path workspace "link") outside)
          env {"ASK_WORKSPACE" workspace "ASK_SPEC_FILES" "src/**" "ASK_OUT_OF_SCOPE" "deny"}
          write (fn [target env]
                  (#'gate/evaluate-pre env {"tool_name" "Write"
                                            "tool_input" {"file_path" target}
                                            "cwd" workspace} "claude"))]
      (doseq [target [(str outside "/new.txt")
                      (str link "/new.txt")
                      (str workspace "/src/../../outside/new.txt")]]
        (let [[decision reason] (write target env)]
          (is (= "deny" decision) target)
          (is (str/includes? reason "Project boundary") target)))
      (is (= ["allow" "Harness-internal agent:// URI."]
             (take 2 (write "agent://harness/item" env))))
      (doseq [target ["agent://../item" "agent://bad item" "agent://"]]
        (let [[decision reason] (write target env)]
          (is (= "deny" decision) target)
          (is (str/includes? reason "Invalid agent:// URI") target))))))

(deftest write-gate-requires-review-for-sensitive-files
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          workspace (str (fs/create-dirs (fs/path root "project")))
          env {"HOME" root "ASK_WORKSPACE" workspace "ASK_SPEC_FILES" "src/**"}
          write (fn [env target]
                  (#'gate/evaluate-pre env {"tool_name" "Write"
                                            "tool_input" {"file_path" target}
                                            "cwd" workspace} "claude"))]
      (doseq [target [(str workspace "/.env")
                      (str workspace "/.env.local")
                      (str workspace "/src/aws-secret.json")
                      (str workspace "/src/credentials.txt")]]
        (let [[decision reason] (write env target)]
          (is (= "deny" decision) target)
          (is (str/includes? reason "sensitive-file") target)))
      (is (= "allow" (first (write env (str workspace "/src/main.clj")))))
      (is (str/includes? (slurp (str (fs/path workspace ".agents/handoff/claude.writes.log")))
                         (str "Write\t" workspace "/src/main.clj"))
          "an auto-allowed spec write is logged under the calling client")
      (let [[decision reason] (write env (str workspace "/README.md"))]
        (is (= "deny" decision))
        (is (str/includes? reason "src/**")))
      (is (= ["allow" ""]
             (take 2 (write (dissoc env "ASK_SPEC_FILES") (str workspace "/README.md"))))
          "without a spec, writes inside the project need no review"))))

(deftest noisy-reads-are-skipped-unless-the-spec-names-them
  (fs/with-temp-dir [root {}]
    (let [workspace (str (fs/create-dirs (fs/path root "project")))
          payload (fn [path] {"tool_name" "Read" "tool_input" {"file_path" path} "cwd" workspace})
          env {"ASK_WORKSPACE" workspace "ASK_SPEC_FILES" "src/**"}]
      (doseq [path [(str workspace "/package-lock.json")
                    (str workspace "/node_modules/pkg/index.js")]]
        (let [[decision reason] (#'gate/evaluate-pre env (payload path) "claude")]
          (is (= "deny" decision) path)
          (is (seq reason) path)))
      (is (nil? (#'gate/evaluate-pre (assoc env "ASK_SPEC_FILES" "package-lock.json")
                                     (payload (str workspace "/package-lock.json")) "claude"))))))

(deftest trusted-internal-commands-work-without-shfmt
  (with-redefs-fn {#'shell/shfmt-path (constantly nil)}
    (fn []
      (fs/with-temp-dir [root {}]
        (let [env {"ASK_PARENT" "boss" "HC_TERMINAL_ID" "kid" "AGENT_GATE_DIR" (str root)}
              pre (fn [command]
                    (#'gate/evaluate-pre env {"tool_name" "Bash"
                                              "tool_input" {"command" command}
                                              "cwd" "/w"} "claude"))]
          (is (= ["allow" "Trusted internal tool."]
                 (take 2 (pre "privileged-request run \"why\" <<'EOF'\nid\nEOF"))))
          (is (nil? (pre "echo ok")))
          (is (= "deny" (first (pre "privileged-request run \"why\" <<'EOF'\nid\nEOF\nsudo id")))))))))

(deftest agy-shell-commands-use-the-shell-boundaries
  (fs/with-temp-dir [root {}]
    (let [workspace (str (fs/create-dirs (fs/path root "project")))
          env {"HOME" (str root) "ASK_PARENT" "boss" "ASK_WORKSPACE" workspace "HC_TERMINAL_ID" "kid"}
          run (fn [tool args]
                (#'gate/agy-output env {"cwd" workspace
                                        "toolCall" {"name" tool "args" args}} "pre"))]
      (is (= "deny" (get (run "run_command" {"CommandLine" "sudo apt update"}) "decision")))
      (is (= "deny" (get (run "run_command" {"CommandLine" "rm -rf /"}) "decision")))
      (is (= "deny" (get (run "write_file" {"TargetFile" "/etc/passwd"}) "decision")))
      (is (= "allow" (get (run "run_command" {"CommandLine" "echo ok"}) "decision")))
      (is (= "deny" (get (#'gate/agy-output env {"toolCall" {"name" "run_command" "args" []}} "pre")
                         "decision"))
          "malformed tool args fail closed"))))

(deftest unknown-cli-options-are-refused
  (fs/with-temp-dir [root {}]
    (let [{:keys [exit err]} @(proc/process {:cmd [launcher "--bogus"]
                                             :dir (str root)
                                             :env {"HOME" (str root) "PATH" (System/getenv "PATH")}
                                             :in ""
                                             :out :string :err :string})]
      (is (= 2 exit))
      (is (str/includes? err "agent-gate: error")))))

(defn- decision [root payload env]
  (let [{:keys [exit out err]}
        @(proc/process {:cmd [launcher "--client" "claude"]
                        :dir (str root)
                        :env (merge {"HOME" (str root) "PATH" (System/getenv "PATH")} env)
                        :in (json/generate-string payload)
                        :out :string :err :string})]
    (is (zero? exit) err)
    (get (json/parse-string out) "hookSpecificOutput")))

(deftest recursive-deletes-and-review-tags-read-the-program-and-its-flags
  (let [env {"HOME" "/home/alice" "PATH" (System/getenv "PATH")}]
    (doseq [command ["rm -fr /" "rm -r -f /" "rm -rf ~/" "rm -rf \"$HOME\"" "rm -rf ${HOME}/*"
                     "/bin/rm -Rf /home/alice/" "rm --recursive ~" "sh -c 'rm -fr /'"
                     "echo '1<<x'\nrm -fr /" "echo $((1<<x))\nrm -fr /"
                     "eval \"$(cat <<EOF\nrm -fr /\nEOF\n)\""
                     "cat <<'EOF' | sh\nrm -fr /\nEOF" "bash <<EOF\nrm -fr /\nEOF"
                     "cat <<EOF\n$(rm -fr /)\nEOF" "cat <<EOF\ntext\nEOF\nrm -fr /"
                     "sh -ce 'rm -fr /'" "bash -cx 'rm -fr /'" "bash -c -- 'rm -fr /'"
                     "env -u FOO /bin/rm -fr /" "env -C / rm -fr /" "timeout -s KILL 5 rm -fr /"
                     "xargs -I {} /bin/rm -fr /" "stdbuf -o L rm -fr /" "exec -a x rm -fr /"
                     "rm -fr /.." "rm -fr /tmp/.." "rm -fr ~/.*" "rm -fr /.*" "cd / && rm -fr ."
                     "cd \"$HOME\" && rm -fr ./*" "rm -fr ${HOME}/child/.." "rm -fr /tmp/../*"
                     "$'rm' -fr /" "rm -fr $'/'" "$'\\x72m' -fr $'\\057'" "echo \"$(echo ')'; /bin/rm -fr /)\""]]
      (is (= ["deny" "Catastrophic recursive delete of root or home is blocked."]
             (take 2 (shell/hard-boundary env command ""))) command)
      (is (= "recursive-rm" (shell/shell-review-tag command (constantly false))) command))
    (doseq [command ["rm -rf /tmp/x" "rm -rf ~/project" "rm -f ~" "echo 'rm -fr /'" "ls # rm -fr /"]]
      (is (nil? (shell/hard-boundary env command "")) command))
    (doseq [[command tag] [["rm -f -r a" "recursive-rm"] ["rm -Rf a" "recursive-rm"]
                           ["rm --recursive a" "recursive-rm"] ["/bin/rm -rf a" "recursive-rm"]
                           ["find . -exec /bin/rm -r {} +" "recursive-rm"]
                           ["/usr/bin/git -C /x push" "git-write"] ["/usr/bin/curl x" "network-cmd"]
                           ["echo \"$(/usr/bin/curl x)\"" "network-cmd"]
                           ["echo '1<<x'\n/usr/bin/git push --force" "git-write"]
                           ["echo '1<<x'\n/usr/bin/curl http://evil" "network-cmd"]
                           ["timeout -s KILL 5 /usr/bin/curl x" "network-cmd"]
                           ["xargs -I {} /bin/rm -fr {}" "recursive-rm"]
                           ["env -u FOO stdbuf -o L bash -cx 'curl x'" "network-cmd"]
                           ["bash -c -- 'git push'" "git-write"]
                           ["eval \"$(cat <<EOF\ncurl x\nEOF\n)\"" "network-cmd"]
                           ["cat <<EOF | bash\ngit push\nEOF" "git-write"]
                           ["git branch -Df topic" "git-write"] ["git branch --delete --force topic" "git-write"]
                           ["git checkout ." "git-write"] ["git checkout HEAD -- ." "git-write"]
                           ["git checkout -f -- ." "git-write"] ["git --exec-path /opt/git push" "git-write"]
                           ["git --config-env key=VAR push" "git-write"] ["git --super-prefix prefix push" "git-write"]
                           ["git branch --delete topic" nil] ["git checkout topic" nil] ["rm -f a" nil]
                           ["git commit -m '/bin/rm -rf x'" nil] ["/usr/bin/git status" nil]]]
      (is (= tag (shell/shell-review-tag command (constantly false))) command))))

(deftest quoted-and-heredoc-data-are-not-commands
  ;; Only what the regex floor also ignores: text after a space still counts there.
  (let [env {"HOME" "/home/alice" "PATH" (System/getenv "PATH")}]
    (doseq [command ["echo '1<<x'" "echo 'curl'" "cat <<EOF > f\n/usr/bin/curl x\nEOF"]]
      (is (nil? (shell/hard-boundary env command "")) command)
      (is (nil? (shell/shell-review-tag command (constantly false))) command))))

(deftest parser-failure-keeps-the-raw-command-guards
  (let [env {"HOME" "/home/alice" "PATH" (System/getenv "PATH")}
        check (fn [prefix]
                (is (= "deny" (first (shell/hard-boundary env (str prefix "rm -rf /") ""))))
                (doseq [[command tag] [["git push" "git-write"] ["rm -rf x" "recursive-rm"] ["curl x" "network-cmd"]]]
                  (is (= tag (shell/shell-review-tag (str prefix command) (constantly false))) command)))]
    (testing "unterminated quote" (check "echo ' "))
    (testing "missing shfmt" (with-redefs-fn {#'shell/shfmt-path (constantly nil)} #(check "")))))

(deftest notebook-paths-are-checked-and-todo-tools-are-not-writes
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          env {"HOME" root "ASK_WORKSPACE" root}
          pre (fn [env tool input]
                (#'gate/evaluate-pre env {"tool_name" tool "tool_input" input "cwd" root} "claude"))
          [decision reason] (pre env "NotebookEdit" {"notebook_path" "/etc/x.ipynb"})]
      (is (= "deny" decision))
      (is (str/includes? reason "Project boundary: cannot write '/etc/x.ipynb'"))
      (doseq [tool ["TodoWrite" "todowrite"]]
        (is (nil? (pre (assoc env "ASK_READONLY" "1") tool {"todos" []})) tool)))))

(deftest unevaluable-pretooluse-calls-are-denied
  (let [run (fn [payload & args]
              (with-out-str (with-in-str payload (apply gate/-main args))))
        decision #(get-in (json/parse-string %) ["hookSpecificOutput" "permissionDecision"])]
    (is (= "deny" (decision (run "not json" "--client" "claude"))))
    (with-redefs-fn {#'gate/evaluate-pre (fn [& _] (throw (ex-info "boom" {})))}
      #(is (= "deny" (decision (run "{\"tool_name\":\"Bash\"}" "--client" "claude")))))
    (is (= "" (run "not json" "--client" "claude" "--event" "stop")))
    (testing "agy gets the deny in its own format"
      (let [denied {"decision" "deny" "reason" "agent-gate could not evaluate this call"}
            agy #(json/parse-string (run % "--client" "agy" "--event" "pre"))]
        (is (= denied (agy "not json")))
        (is (= denied (agy "[1]")))
        (with-redefs-fn {#'gate/evaluate-pre (fn [& _] (throw (StackOverflowError.)))}
          #(is (= denied (agy "{\"toolCall\":{\"name\":\"run_command\",\"args\":{}}}"))))
        (is (= "" (run "not json" "--client" "agy" "--event" "stop")))))))
