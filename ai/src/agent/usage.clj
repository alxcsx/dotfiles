(ns agent.usage
  "Tokens a delegated run used, taken from what its agent already records."
  (:require [agent.state :as state]
            [agent.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare total message-tokens full-transcript)

(def kinds "`input` leaves out what came from the cache." ["input" "output" "cache_read" "cache_write"])

(def ^:private work-count-keys
  ["requests" "calls" "failed" "repeated" "result_chars" "permission_waits"])
(def ^:private max-work-count 1000000000000)
(def ^:private max-work-models 200)
(def ^:private max-model-id 200)

(defn normalize
  "Only known counts, as the packet may come from a sandboxed child. Nil when there are none."
  [tokens]
  (when (map? tokens)
    (let [found (into {} (filter (fn [[_ n]] (and (integer? n) (<= 0 n 1000000000000)))) (select-keys tokens kinds))]
      (when (some pos? (vals found)) found))))

(defn of-payload
  "Tokens of a stop hook's payload: its own `tokens` (omp, opencode) or its transcript (claude, agy)."
  [payload]
  (try
    (or (normalize (get payload "tokens"))
        (when-let [path (some #(value/present (get payload %)) ["transcript_path" "transcriptPath"])]
          (normalize (total (state/read-journal (full-transcript path))))))
    (catch Exception _ nil)))

(defn from-env [env]
  (normalize (state/parse-json (or (get env "ASK_TOKENS") ""))))

(defn normalize-work
  "Validated work telemetry from a stop payload, as an untrusted child sends it.
  Keeps only known fields within bounds; nil when nothing valid remains."
  [work]
  (when (map? work)
    (let [counts (into (array-map)
                       (for [k work-count-keys
                             :let [v (get work k)]
                             :when (and (integer? v) (<= 0 v max-work-count))]
                         [k v]))
          raw-models (get work "models")
          models (when (map? raw-models)
                   (not-empty
                    (into (array-map)
                          (take max-work-models
                                (for [[k v] raw-models
                                      :when (and (string? k)
                                                  (<= 1 (count k) max-model-id)
                                                  (integer? v)
                                                  (<= 0 v max-work-count))]
                                  [k v])))))
          result (cond-> counts
                   (some? models) (assoc "models" models))]
      (when (seq result) result))))

(defn work-from-env [env]
  (normalize-work (state/parse-json (or (get env "ASK_WORK") ""))))

(defn cost
  "Dollars for tokens at prices per million; a missing cache price counts as input. Nil without prices."
  [tokens prices]
  (let [input (get prices "input")]
    (when (and (seq tokens) (number? input) (number? (get prices "output")))
      (/ (reduce + 0.0 (for [kind kinds] (* (get tokens kind 0) (get prices kind input)))) 1e6))))

;; ---------------------------------------------------------------------------

(defn- total
  "claude repeats a message, and its usage, once per content block: count each id once."
  [entries]
  (->> entries
       (keep message-tokens)
       (into {})
       vals
       (apply merge-with +)))

(defn- message-tokens [entry]
  (let [message (get entry "message")
        usage (if (map? message) (get message "usage") entry)
        counts (into {} (for [[kind field] {"input" "input_tokens" "output" "output_tokens"
                                            "cache_read" (if (map? message) "cache_read_input_tokens" "cache_read_tokens")
                                            "cache_write" "cache_creation_input_tokens"}
                              :let [n (when (map? usage) (get usage field))]
                              :when (integer? n)]
                          [kind n]))]
    (when (seq counts)
      [(or (get message "id") (get entry "response_id") (get entry "step_index") (Object.)) counts])))

(defn- full-transcript [path]
  (let [full (str/replace path #"transcript\.jsonl$" "transcript_full.jsonl")]
    (if (fs/exists? full) full path)))
