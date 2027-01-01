(ns ai.agents.usage
  "Tokens a delegated run used, taken from what its agent already records."
  (:require [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare total message-tokens full-transcript tool-steps skills-read)

(def kinds "`input` leaves out what came from the cache." ["input" "output" "cache_read" "cache_write"])

(def ^:private work-count-keys
  ["requests" "calls" "failed" "repeated" "result_chars" "permission_waits"
   "context_first" "context_peak"])
(def ^:private max-work-count 1000000000000)
(def ^:private max-work-models 200)
(def ^:private max-model-id 200)
(def ^:private max-skills 200)
(def ^:private max-skill-id 500)

(def ^:private read-tools #"(?i)read|view|grep|search|cat")
(def ^:private shell-tools #"(?i)bash|command|shell|exec")
(def ^:private read-commands #"(?:^|[\s;|&(])(?:cat|head|tail|sed|awk|rg|grep|less|bat)\s")

(defn token-count
  "All tokens of every kind."
  [tokens]
  (reduce + 0 (vals (select-keys tokens kinds))))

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

(defn normalize-skills
  "{skill characters} within bounds; nil when there is no such map."
  [skills]
  (when (map? skills)
    (into (array-map)
          (take max-skills
                (for [[id n] skills
                      :when (and (string? id) (<= 1 (count id) max-skill-id)
                                 (integer? n) (<= 0 n max-work-count))]
                  [id n])))))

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
          skills (normalize-skills (get work "skills"))
          result (cond-> counts
                   (some? models) (assoc "models" models)
                   (some? skills) (assoc "skills" skills))]
      (when (seq result) result))))

(defn work-from-env [env]
  (normalize-work (state/parse-json (or (get env "ASK_WORK") ""))))

(defn with-skills
  "`work` plus the kit skill reads in the payload's transcript (claude, agy).
  Unchanged when reads cannot be seen: an absent `skills` means unknown, {} none read."
  [env payload work]
  (let [index (state/parse-json (or (get env "ASK_KIT_SKILLS") ""))
        path (some #(value/present (get payload %)) ["transcript_path" "transcriptPath"])]
    (or (when (and (map? index) path)
          (try
            (when-let [entries (seq (state/read-journal (full-transcript path)))]
              (assoc (if (map? work) work {}) "skills" (skills-read env index (tool-steps entries))))
            (catch Exception _ nil)))
        work)))

(defn cost
  "Dollars for tokens at prices per million; a missing cache price counts as input. Nil without prices."
  [tokens prices]
  (let [input (get prices "input")]
    (when (and (seq tokens) (number? input) (number? (get prices "output")))
      (/ (reduce + 0.0 (for [kind kinds] (* (get tokens kind 0) (get prices kind input)))) 1e6))))

;; ---------------------------------------------------------------------------

(defn- content-chars [content]
  (cond
    (string? content) (count content)
    (sequential? content) (reduce + 0 (map #(count (str (if (map? %) (get % "text") %))) content))
    :else 0))

(defn- claude-steps
  "[tool args result-chars] of every call in a claude transcript."
  [entries]
  (let [blocks (mapcat #(let [c (get-in % ["message" "content"])] (when (sequential? c) (filter map? c))) entries)
        results (into {} (for [b blocks :when (= "tool_result" (get b "type"))]
                           [(get b "tool_use_id") (content-chars (get b "content"))]))]
    (for [b blocks :when (= "tool_use" (get b "type"))]
      [(get b "name") (get b "input") (get results (get b "id") 0)])))

(defn- agy-steps
  "The same from agy, where each call's result is the next step without calls of its own."
  [entries]
  (loop [[entry & more] entries pending [] out []]
    (if-not entry
      out
      (let [calls (get entry "tool_calls")]
        (cond
          (seq calls) (recur more (into pending (for [c calls] [(get c "name") (get c "args")])) out)
          (and (seq pending) (= "GENERIC" (get entry "type")))
          (recur more (subvec pending 1) (conj out (conj (first pending) (content-chars (get entry "content")))))
          :else (recur more pending out))))))

(defn- tool-steps [entries]
  (concat (claude-steps entries) (agy-steps entries)))

(defn- reads-under?
  "Whether this call read something below `dir`."
  [env tool args dir]
  (let [texts (->> (if (map? args) (vals args) [])
                   (filter string?)
                   (map #(str/replace % #"(^|[\s\"'=])~/" (str "$1" (str/re-quote-replacement (state/home env)) "/"))))
        mentioned (filter #(str/includes? % (str dir "/")) texts)]
    (boolean
     (and (seq mentioned)
          (cond
            (re-find shell-tools (str tool)) (some #(re-find read-commands %) mentioned)
            :else (re-find read-tools (str tool)))))))

(defn- skills-read [env index steps]
  (reduce (fn [found [tool args chars]]
            (reduce (fn [found [id {:strs [dir]}]]
                      (if (and (value/present dir) (reads-under? env tool args dir))
                        (update found id (fnil + 0) chars)
                        found))
                    found
                    index))
          {}
          steps))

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
