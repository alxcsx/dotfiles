(ns ai.agents.state-test
  "Keep permission journals isolated and recover usable data from imperfect state."
  (:require [ai.agents.state :as state]
            [ai.agents.text :as text]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))

(deftest isolated-gate-state-does-not-write-to-the-main-journal
  (let [env {"HOME" "/home/alice" "XDG_STATE_HOME" "/state"}
        isolated (assoc env "AGENT_GATE_DIR" "/gate")
        blank (assoc env "AGENT_GATE_DIR" "\n" "AGENT_GATE_HISTORY" " " "AGENT_ANALYTICS_HISTORY" " ")]
    (is (= "/state/agents/history.jsonl" (state/history-path env)))
    (is (= "/gate/requests" (state/gate-requests-dir isolated)))
    (is (nil? (state/gate-history-path isolated)))
    (is (= "/explicit.jsonl" (state/gate-history-path (assoc isolated "AGENT_GATE_HISTORY" "/explicit.jsonl"))))
    (is (= "/explicit.jsonl" (state/analytics-history-path (assoc env "AGENT_ANALYTICS_HISTORY" "/explicit.jsonl"))))
    (is (= (state/gate-dir env) (state/gate-dir blank)))
    (is (= (state/history-path env) (state/gate-history-path blank) (state/analytics-history-path blank)))))

(deftest base-folders-follow-their-setting-and-default-when-it-is-blank
  (doseq [[setting folder default] [["XDG_STATE_HOME" state/state-home "/home/alice/.local/state"]
                                    ["XDG_CONFIG_HOME" state/config-home "/home/alice/.config"]
                                    ["XDG_DATA_HOME" state/data-home "/home/alice/.local/share"]
                                    ["XDG_CACHE_HOME" state/cache-home "/home/alice/.cache"]
                                    ["CLAUDE_CONFIG_DIR" state/claude-config-dir "/home/alice/.config/claude"]
                                    ["OMP_AGENT_DIR" state/omp-agent-dir "/home/alice/.omp/agent"]]
          :let [env {"HOME" "/home/alice"}]]
    (is (= "/custom" (folder (assoc env setting "/custom"))) setting)
    (is (= default (folder env) (folder (assoc env setting " \t"))) setting)))

(deftest json-state-replaces-previous-data-and-distinguishes-a-null-value
  (doseq [input [nil "" " \n" "{bad"]]
    (is (= :fallback (state/parse-json input :fallback))))
  (is (nil? (state/parse-json "null" :fallback)))
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "nested/dir/state.json"))
          data {"at" 123 "name" "worker" "nested" {"ok" true} "items" [1 2 3]}]
      (is (= :missing (state/read-json file :missing)))
      (state/write-json! file data)
      (is (= data (json/parse-string (slurp file))))
      (let [updated {"at" 456 "name" "replaced"}]
        (state/write-json! file updated)
        (is (= updated (state/read-json file)))
        (is (= ["state.json"] (mapv fs/file-name (fs/list-dir (fs/parent file))))))
      (spit file "{not json")
      (is (= :malformed (state/read-json file :malformed))))))

(deftest journal-appends-independent-records-and-recovers-after-a-bad-line
  (fs/with-temp-dir [root {}]
    (let [file (str (fs/path root "state/agents/history.jsonl"))
          a {"at" 1 "event" "start" "name" "w"}
          b {"at" 2 "event" "report" "name" "w" "text" "done"}]
      (is (empty? (state/read-journal file)))
      (is (true? (state/append-jsonl! file a)))
      (is (true? (state/append-jsonl! file b)))
      (spit file "not json\n\n[1,2]\n{\"at\":3}\n" :append true)
      (is (= [a b {"at" 3}] (state/read-journal file)))
      (is (false? (state/append-jsonl! (str root) {"x" 1})) "a directory target fails without throwing"))))

(deftest llama-address-follows-its-setting
  (is (= "http://127.0.0.1:58000" (state/llama-url {})))
  (is (= "http://127.0.0.1:9000" (state/llama-url {"LLAMA_CPP_BASE_URL" "http://localhost:9000/"}))))

(deftest run-id-and-real-path-boundaries
  (is (state/valid-run-id? "run-0123456789abcdef"))
  (doseq [id ["run-short" 123 "run-01234567/abcdef"]]
    (is (not (state/valid-run-id? id))))
  (fs/with-temp-dir [root {}]
    (let [target (fs/create-dir (fs/path root "real"))
          link (fs/create-sym-link (fs/path root "link") target)]
      (is (= (str (fs/path (fs/real-path target) "missing"))
             (state/resolve-path* (str (fs/path link "missing")))))
      (fs/delete link)
      (fs/create-sym-link link (fs/path root "nowhere"))
      (is (= (str (fs/path (fs/real-path root) "nowhere"))
             (state/resolve-path* (str link)))))))

(deftest digests-and-text-helpers
  (is (= "a9993e364706816aba3e25717850c26c9cd0d89d" (state/sha1-hex "abc")))
  (is (= ["a" "b"] (text/split-words "  a\tb\n")))
  (is (= ["ab" "ab" ""] [(text/first-n "abcdef" 2) (text/first-n "ab" 4) (text/first-n nil 3)]))
  (is (= ["ab  " "longer"] [(text/pad-right "ab" 4) (text/pad-right "longer" 4)]))
  (is (= "a b c" (text/norm-space " a \n b\t\tc "))))

(deftest config-files-come-from-the-checkout-before-the-module
  (fs/with-temp-dir [checkout {}]
    (let [module (fs/path checkout "ai" "agents")
          env {"DOT_HOST" "Box.lan" "XDG_STATE_HOME" (str (fs/path checkout "state"))}
          put! (fn [& parts]
                 (let [file (apply fs/path checkout parts)]
                   (fs/create-dirs (fs/parent file))
                   (spit (str file) "{}")
                   (str file)))
          found #(state/config-file env module "roles.json")]
      (is (= (str (fs/path module "config" "roles.json")) (found)) "the module's path, there or not")
      (let [shared (put! "overrides" "ai" "agents" "config" "roles.json")]
        (is (= shared (found))))
      (let [hosted (put! "hosts" "box" "ai" "agents" "config" "roles.json")]
        (is (= hosted (found)))))))
