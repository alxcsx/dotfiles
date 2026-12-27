(ns agent.usage-test
  (:require [agent.usage :as usage]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- transcript! [dir name entries]
  (let [path (str (fs/path dir name))]
    (spit path (str/join "\n" (map json/generate-string entries)))
    path))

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
  (is (nil? (usage/of-payload {"transcript_path" "/nonexistent"})))
  (is (nil? (usage/from-env {}))))

(deftest prices-tokens-by-kind
  (let [prices {"input" 2 "output" 10 "cache_read" 0.1}]
    (is (= 12.1 (usage/cost {"input" 1000000 "output" 1000000 "cache_read" 1000000} prices)))
    (is (nil? (usage/cost {"input" 1} nil)))
    (is (nil? (usage/cost nil prices)))))
