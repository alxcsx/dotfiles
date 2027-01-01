(ns ai.agents.usage-test
  (:require [ai.agents.usage :as usage]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare transcript!)

(deftest sums-the-tokens-each-agent-records
  (fs/with-temp-dir [dir {}]
    (let [claude (fn [id n] {"message" {"id" id "usage" {"input_tokens" n "output_tokens" 1 "cache_read_input_tokens" 5
                                                         "cache_creation_input_tokens" 2}}})
          path (transcript! dir "claude.jsonl" [{"type" "user" "message" {"content" "hi"}} (claude "a" 10) (claude "a" 10)
                                                (claude "b" 20)])]
      (is (= {"input" 30 "output" 2 "cache_read" 10 "cache_write" 4} (usage/of-payload {"transcript_path" path}))))
    (transcript! dir "transcript_full.jsonl"
                 [{"type" "USER_INPUT" "step_index" 0}
                  {"step_index" 1 "input_tokens" 7 "cache_read_tokens" 3 "output_tokens" 2}
                  {"step_index" 2 "input_tokens" 1 "cache_read_tokens" 9 "output_tokens" 2}])
    (is (= {"input" 8 "output" 4 "cache_read" 12}
           (usage/of-payload {"transcriptPath" (str (fs/path dir "transcript.jsonl"))}))))
  (is (= {"input" 3} (usage/of-payload {"tokens" {"input" 3 "output" -1 "x" 4 "cache_read" "9"}})))
  (is (= {"input" 1000000000000}
         (usage/of-payload {"tokens" {"input" 1000000000000 "output" 1000000000001}}))
      "untrusted token counts are bounded")
  (is (nil? (usage/of-payload {"transcript_path" "/nonexistent"})))
  (is (nil? (usage/from-env {}))))

(deftest prices-tokens-by-kind
  (let [prices {"input" 2 "output" 10 "cache_read" 0.1}]
    (is (= 12.1 (usage/cost {"input" 1000000 "output" 1000000 "cache_read" 1000000} prices)))
    (is (= 2.0 (usage/cost {"cache_write" 1000000} prices)) "a missing cache price counts as input")
    (is (nil? (usage/cost {"input" 1} nil)))
    (is (nil? (usage/cost nil prices)))))

(deftest normalizes-work-with-bounds
  (let [long-model (apply str (repeat 201 "m"))
        work (usage/normalize-work {"requests" 3 "calls" 4 "failed" -1 "repeated" 1
                                    "result_chars" 99 "permission_waits" 2 "evil" 8
                                    "context_first" 3 "context_peak" 5
                                    "skills" {"own/a" 2 "own/b" -1}
                                    "models" {"openai-codex/gpt-6.2-sol" 2
                                              "bad" -2
                                              long-model 1
                                              "huge" 1000000000001}})]
    (is (= {"requests" 3 "calls" 4 "repeated" 1 "result_chars" 99 "permission_waits" 2
            "context_first" 3 "context_peak" 5
            "skills" {"own/a" 2}
            "models" {"openai-codex/gpt-6.2-sol" 2}}
           work)))
  (is (nil? (usage/normalize-work {"requests" -1 "models" {"m" -3}})))
  (is (= {"requests" 2} (usage/work-from-env {"ASK_WORK" "{\"requests\":2}"})))
  (is (nil? (usage/work-from-env {"ASK_WORK" "{bad"}))))

(deftest counts-kit-skill-reads-in-transcripts
  (fs/with-temp-dir [dir {}]
    (let [env {"HOME" "/home/u" "ASK_KIT_SKILLS" (json/generate-string {"own/a" {"dir" "/home/u/skills/a"}
                                                                        "own/b" {"dir" "/k/b"}})}
          call (fn [id tool input] {"type" "tool_use" "id" id "name" tool "input" input})
          result (fn [id content] {"type" "tool_result" "tool_use_id" id "content" content})
          claude (transcript! dir "claude.jsonl"
                              [{"message" {"content" [(call "1" "Read" {"file_path" "/home/u/skills/a/SKILL.md"})
                                                      (call "2" "Bash" {"command" "cat ~/skills/a/x.md"})
                                                      (call "3" "Bash" {"command" "ls /k/b/"})
                                                      (call "4" "Write" {"file_path" "/k/b/SKILL.md"})]}}
                               {"message" {"content" [(result "1" "12345") (result "2" [{"type" "text" "text" "123"}])
                                                      (result "3" "1") (result "4" "1")]}}])
          agy (transcript! dir "agy.jsonl"
                           [{"type" "PLANNER_RESPONSE" "tool_calls" [{"name" "view_file" "args" {"AbsolutePath" "/k/b/SKILL.md"}}
                                                                     {"name" "run_command" "args" {"CommandLine" "date"}}]}
                            {"type" "GENERIC" "content" "1234567"}
                            {"type" "GENERIC" "content" "now"}])
          none (transcript! dir "none.jsonl" [{"message" {"content" "hi"}}])]
      (is (= {"skills" {"own/a" 8}} (usage/with-skills env {"transcript_path" claude} nil)))
      (is (= {"calls" 1 "skills" {"own/b" 7}} (usage/with-skills env {"transcriptPath" agy} {"calls" 1})))
      (is (= {"skills" {}} (usage/with-skills env {"transcript_path" none} nil)) "none read")
      (is (nil? (usage/with-skills env {"transcript_path" "/nonexistent"} nil)) "unknown")
      (is (nil? (usage/with-skills (dissoc env "ASK_KIT_SKILLS") {"transcript_path" claude} nil))))))

(defn- transcript! [dir name entries]
  (let [path (str (fs/path dir name))]
    (spit path (str/join "\n" (map json/generate-string entries)))
    path))
