(ns agent.state-test
  (:require [agent.state :as state]
            [agent.text :as text]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest default-paths-from-explicit-env
  (let [root "/home/alice"
        env {"HOME" root}]
    (is (= root (state/home env)))
    (is (= (str root "/.local/state") (state/state-home env)))
    (is (= (str root "/.config") (state/config-home env)))
    (is (= (str root "/.local/share") (state/data-home env)))
    (is (= (str root "/.cache") (state/cache-home env)))
    (is (= (str root "/.local/bin") (state/bin-home env)))
    (is (= (str root "/.local/state/agents") (state/agents-dir env)))
    (is (= (str root "/.local/state/agents/history.jsonl") (state/history-path env)))
    (is (= (str root "/.local/state/agents/history.jsonl") (state/analytics-history-path env)))
    (is (= (str root "/.local/state/agents/quota.json") (state/quota-path env)))
    (is (= (str root "/.local/state/agents/quota-history.jsonl") (state/quota-history-path env)))
    (is (= (str root "/.local/state/agents/economy") (state/economy-path env)))
    (is (= (str root "/.local/state/agents/reported") (state/reported-dir env)))
    (is (= (str root "/.local/state/agents/context") (state/context-dir env)))
    (is (= (str root "/.local/state/agents/outbox") (state/outbox-dir env)))
    (is (= (str root "/.local/state/agents/undelivered") (state/undelivered-dir env)))
    (is (= (str root "/.local/state/agent-gate") (state/gate-dir env)))
    (is (= (str root "/.local/state/agent-gate/requests") (state/gate-requests-dir env)))
    (is (= (str root "/.local/state/agent-gate/calls") (state/gate-calls-dir env)))
    (is (= (str root "/.local/state/agents/history.jsonl") (state/gate-history-path env)))
    (is (= (str root "/.config/claude") (state/claude-config-dir env)))
    (is (= (str root "/.config/claude/projects") (state/claude-projects-dir env)))
    (is (= (str root "/.omp/agent") (state/omp-agent-dir env)))))

(deftest explicit-overrides-and-empty-values
  (let [env {"HOME" "/home/alice"
             "XDG_STATE_HOME" "/s"
             "XDG_CONFIG_HOME" "/c"
             "XDG_DATA_HOME" "/d"
             "XDG_CACHE_HOME" "/k"
             "XDG_BIN_HOME" "/b"
             "CLAUDE_CONFIG_DIR" "/cl"
             "OMP_AGENT_DIR" "/o"
             "AGENT_ANALYTICS_HISTORY" "/a/hist.jsonl"}]
    (is (= "/s" (state/state-home env)))
    (is (= "/s/agents/history.jsonl" (state/history-path env)))
    (is (= "/a/hist.jsonl" (state/analytics-history-path env)))
    (is (= "/c" (state/config-home env)))
    (is (= "/d" (state/data-home env)))
    (is (= "/k" (state/cache-home env)))
    (is (= "/b" (state/bin-home env)))
    (is (= "/cl" (state/claude-config-dir env)))
    (is (= "/o" (state/omp-agent-dir env)))
    (is (= "/s/agent-gate" (state/gate-dir env))))
  (testing "empty strings fall back to defaults"
    (let [env {"HOME" "/home/alice"
               "XDG_STATE_HOME" ""
               "AGENT_GATE_DIR" ""
               "AGENT_ANALYTICS_HISTORY" ""
               "CLAUDE_CONFIG_DIR" ""}]
      (is (= "/home/alice/.local/state" (state/state-home env)))
      (is (= "/home/alice/.local/state/agent-gate" (state/gate-dir env)))
      (is (= "/home/alice/.local/state/agents/history.jsonl" (state/history-path env)))
      (is (= "/home/alice/.config/claude" (state/claude-config-dir env)))))
  (testing "gate state isolation changes the default journal unless overridden"
    (let [env {"HOME" "/home/alice" "AGENT_GATE_DIR" "/gate"}]
      (is (= "/gate" (state/gate-dir env)))
      (is (nil? (state/gate-history-path env)))
      (is (= "/explicit.jsonl"
             (state/gate-history-path (assoc env "AGENT_GATE_HISTORY" "/explicit.jsonl")))))))

(deftest repo-config-paths
  (is (= "/repo/ai/agents/roles.json" (state/roles-path "/repo")))
  (is (= "/repo/.agents/handoff" (state/handoff-dir "/repo")))
  (is (= "/repo/.agents/specs" (state/specs-dir "/repo")))
  (is (= "/repo/ai/agents/roles.json" (state/roles-path "/repo/"))))

(deftest json-round-trip-and-fallbacks
  (is (= {"a" 1 "b" [true false nil]} (state/parse-json "{\"a\":1,\"b\":[true,false,null]}")))
  (is (= :fallback (state/parse-json "{bad" :fallback)))
  (is (= :fallback (state/parse-json nil :fallback)))
  (is (nil? (state/parse-json "null" :fallback)))
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "nested" "dir" "state.json"))
          data {"at" 123 "name" "worker" "nested" {"ok" true} "items" [1 2 3]}]
      (is (= file (state/write-json! file data)))
      (is (= data (state/read-json file)))
      (is (= {"at" 123 "name" "worker" "nested" {"ok" true} "items" [1 2 3]}
             (json/parse-string (slurp file))))
      (is (= :missing (state/read-json (str (fs/path root "nope.json")) :missing)))
      (is (= :malformed
             (do (spit (str (fs/path root "broken.json")) "{not json")
                 (state/read-json (str (fs/path root "broken.json")) :malformed))))
      (let [updated {"at" 456 "name" "replaced"}]
        (state/write-json! file updated)
        (is (= updated (state/read-json file)))
        (is (= ["state.json"] (mapv fs/file-name (fs/list-dir (fs/parent file)))))))))

(deftest jsonl-append-and-read
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "state" "agents" "history.jsonl"))
          a {"at" 1 "event" "start" "name" "w"}
          b {"at" 2 "event" "report" "name" "w" "text" "done"}]
      (is (true? (state/append-jsonl! file a)))
      (is (true? (state/append-jsonl! file b)))
      (is (= [a b] (state/read-jsonl file)))
      (is (= [a b] (state/read-journal file)))
      (is (= 2 (count (str/split-lines (slurp file)))))
      (is (str/ends-with? (slurp file) "\n"))
      (spit file "not json\n\n[1,2]\n{\"at\":3}\n" :append true)
      (is (= [a b [1 2] {"at" 3}] (state/read-jsonl file)))
      (is (= [a b {"at" 3}] (state/read-journal file)))
      (is (= [] (state/read-jsonl (str (fs/path root "missing.jsonl")))))
      (is (= [] (state/read-journal (str (fs/path root "missing.jsonl")))))
      (is (false? (state/append-jsonl! (str root) {"x" 1}))
          "a directory target fails without throwing"))))

(deftest text-display-helpers
  (is (= ["a" "b"] (text/split-words "  a\tb\n")))
  (is (= [] (text/split-words " \t")))
  (is (= "ab" (text/first-n "abcdef" 2)))
  (is (= "ab" (text/first-n "ab" 4)))
  (is (= "ab  " (text/pad-right "ab" 4)))
  (is (= "longer" (text/pad-right "longer" 4)))
  (is (= "a b c" (text/norm-space " a \n b\t\tc ")))
  (is (= "" (text/first-n nil 3))))

(deftest shared-helper-behavior
  (is (= ["a" "b"] (keys (state/omap "a" 1 "b" 2))))
  (is (= "a9993e364706816aba3e25717850c26c9cd0d89d" (state/sha1-hex "abc")))
  (is (state/valid-run-id? "run-0123456789abcdef"))
  (is (not (state/valid-run-id? "run-short")))
  (is (not (state/valid-run-id? 123)))
  (fs/with-temp-dir [root {}]
    (let [target (fs/path root "real")
          link (fs/path root "link")]
      (fs/create-dirs target)
      (fs/create-sym-link link target)
      (is (= (str (fs/path (fs/real-path target) "missing"))
             (state/resolve-path* (str (fs/path link "missing")))))
      (fs/delete link)
      (fs/create-sym-link link (fs/path root "nowhere"))
      (is (= (str (fs/path root "nowhere"))
             (state/resolve-path* (str link)))))))

(deftest blank-path-overrides-use-defaults
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)}
          blank-env (assoc env "XDG_STATE_HOME" " \t" "AGENT_GATE_DIR" "\n" "AGENT_GATE_HISTORY" " "
                           "AGENT_ANALYTICS_HISTORY" " ")]
      (is (= (state/history-path env) (state/analytics-history-path blank-env)))
      (is (= (state/gate-dir env) (state/gate-dir blank-env)))
      (is (= (state/history-path env) (state/gate-history-path blank-env))))))
