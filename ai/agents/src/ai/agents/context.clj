(ns ai.agents.context
  "Session habits, enforced by hooks."
  (:require [ai.agents.handoff :as handoff]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io FileInputStream]
           [java.nio.charset StandardCharsets]
           [java.util Locale]))

(declare read-tail-bytes usable-token-total entry-model session-name round-size
         abs-cwd-for-event mkdirs! lower)

(def ^:private doc-text
  (str
   "Session habits, enforced by hooks (claude settings.json, omp/extensions/agent-context.ts).\n"
   "\n"
   "Reads one hook event as JSON on stdin and answers in Claude's hook format:\n"
   "  Stop                       tell the person when the context has grown too large\n"
   "  UserPromptSubmit           have the agent leave notes; offer pending handoffs\n"
   "  PostToolUse(ExitPlanMode)  after plan approval, the agent decides how to delegate\n"
   "\n"
   "  agent-context handoff [terms...]  search pending notes in this project\n"
   "  agent-context save <topic>        save a new handoff from stdin\n"
   "  agent-context mark <id|path> pending|done|stale|invalid [reason]\n"
   "  agent-context review              list all notes with status and reason\n"
   "  agent-context cleanup             preview invalid and 7-day-old done notes; confirm in a terminal\n"
   "\n"
   "Thresholds in tokens: AGENT_CONTEXT_WARN (100000), AGENT_CONTEXT_URGENT (150000).\n"))

(def ^:private delegate-text
  (str "Plan approved. Decide yourself how to carry it out; do not ask the user how. Make small changes "
       "(up to about three files) directly. Otherwise write each independent task as a spec in "
       ".agents/specs/<topic>.json (goal, context, files, accept) and run `ask auto --spec <file>`. "
       "When a child wrote the change, or it is larger than small, run `ask --for <child> review <what to check>`. "
       "Check results with `ask --verify <spec>` before saying the work is done."))

(def ^:private save-text
  (str "This session's context is large (~{size}k tokens). Finish only the current step. If unfinished, "
       "pipe a handoff (# title, goal, state, decisions, next steps; at most 30 lines) to "
       "`agent-context save <task-slug>`. Give the user the saved path and suggest starting a new session."))

(def ^:private value-text state/value-text)

(def ^:private encode-json state/json-string)

(def ^:private token-keys
  ["input_tokens" "cache_read_input_tokens" "cache_creation_input_tokens" "output_tokens"])

(defn threshold [env name fallback]
  (or (some-> (value/present (get env name)) str/trim (str/replace "_" "") parse-long)
      fallback))

(defn transcript-tokens [path]
  (or (when-let [bs (when (some? path) (read-tail-bytes path))]
        (let [lines (text/split-lines-or-empty (String. ^bytes bs StandardCharsets/UTF_8))]
          (some usable-token-total (rseq lines))))
      0))

(defn transcript-model
  "Model of the last main-thread answer in a Claude transcript, or nil."
  [path]
  (when-let [bs (when (some? path) (read-tail-bytes path))]
    (some entry-model (rseq (text/split-lines-or-empty (String. ^bytes bs StandardCharsets/UTF_8))))))

(defn level-of [env tokens]
  (if (>= tokens (threshold env "AGENT_CONTEXT_URGENT" 150000))
    2
    (if (>= tokens (threshold env "AGENT_CONTEXT_WARN" 100000)) 1 0)))

(defn answer [env event]
  (when-not (map? event)
    (throw (ex-info "event is not a JSON object" {})))
  (let [name (get event "hook_event_name")]
    (cond
      (= name "PostToolUse")
      (if (or (not= (get event "tool_name") "ExitPlanMode")
              (not (value/present (get env "HC_TERMINAL_ID"))))
        (array-map)
        (array-map "hookSpecificOutput"
                   (array-map "hookEventName" name "additionalContext" delegate-text)))

      (not (contains? #{"Stop" "UserPromptSubmit"} name))
      (array-map)

      :else
      (let [raw-tokens (get event "tokens")
            tokens (if (and (number? raw-tokens) (pos? raw-tokens))
                     raw-tokens
                     (transcript-tokens (get event "transcript_path")))
            level (level-of env tokens)
            size (round-size tokens)
            session (session-name event)
            state-dir (state/context-dir env)
            path (str (fs/path state-dir (str session ".json")))
            saved (state/read-json path)
            seen (if (map? saved) saved (array-map))
            stop? (= name "Stop")
            counter (if stop? "told" "asked")
            last-level (get seen counter)
            speak? (and (pos? level) (or (= level 2) (< (if (number? last-level) last-level 0) level)))
            next-state (assoc seen counter level)
            [next-state output]
            (if stop?
              [next-state
               (when speak?
                 (let [urgency (if (= level 2) "Start a new session now" "Start a new session after this task")]
                   {"systemMessage" (str "Context is ~" size "k tokens. " urgency
                                         ". Save unfinished work with `agent-context save <task-slug>`.")}))]
              (let [pending (when-not (true? (get seen "started"))
                              (handoff/describe-handoffs (abs-cwd-for-event event) [] true))
                    context (cond-> []
                              speak? (conj (str/replace save-text "{size}" (str size)))
                              (seq pending) (conj pending))]
                [(assoc next-state "started" true)
                 (when (seq context)
                   {"hookSpecificOutput"
                    (array-map "hookEventName" name "additionalContext" (str/join "\n" context))})]))]
        ;; Atomic replacement would replace a session symlink rather than update its target.
        (mkdirs! state-dir)
        (fs/write-bytes path (.getBytes ^String (encode-json next-state) StandardCharsets/UTF_8))
        (or output (array-map))))))

(defn -main [& argv]
  (let [env (into {} (System/getenv))]
    (when-not (value/present (get env "ASK_PARENT"))
      (try
        (let [argv (vec argv)]
          (cond
            (= (first argv) "handoff")
            (let [terms (text/split-words (lower (str/join " " (rest argv))))]
              (println (handoff/describe-handoffs (str (fs/cwd)) terms false)))

            (and (= (count argv) 2) (= (first argv) "save"))
            (handoff/save-handoff (str (fs/cwd)) (second argv))

            (pos? (count argv))
            (let [cwd (str (fs/cwd))
                  root (handoff/project-root cwd)
                  command (first argv)]
              (cond
                (and (= command "mark") (>= (count argv) 3))
                (let [reason (str/join " " (text/split-words (str/join " " (drop 3 argv))))]
                  (handoff/project-lock root
                                        (fn [] (handoff/mark-note cwd root (second argv) (nth argv 2) reason))))

                (and (contains? #{"review" "cleanup"} command) (= (count argv) 1))
                (handoff/review cwd root (= command "cleanup"))

                :else
                (handoff/die doc-text)))

            :else
            (let [input (slurp *in*)
                  event (json/parse-string input)
                  out (answer env event)]
              (when (seq out)
                (println (encode-json out))))))
        (catch Exception e
          (handoff/die (str "agent-context: " (.getMessage e))))))))

(defn- lower [^String s]
  (.toLowerCase s Locale/ROOT))

(defn- mkdirs! [dir]
  (fs/create-dirs (str dir)))

(defn- read-tail-bytes [path]
  (try
    (with-open [in (FileInputStream. (str path))]
      (let [channel (.getChannel in)
            size (.size channel)
            len (int (min size 2000000))]
        (.position channel (- size len))
        (.readNBytes in len)))
    (catch Exception _ nil)))

(defn- usable-token-total [line]
  (try
    (let [entry (json/parse-string line)
          usage (get-in entry ["message" "usage"])]
      (when (and (map? usage) (not (true? (get entry "isSidechain"))))
        (let [total (value/sum (map usage token-keys))]
          (when-not (zero? total) total))))
    (catch Exception _ nil)))

(defn- entry-model [line]
  (try
    (let [entry (json/parse-string line)
          model (get-in entry ["message" "model"])]
      (when-not (or (true? (get entry "isSidechain")) (= "<synthetic>" model))
        model))
    (catch Exception _ nil)))

(defn- session-name [event]
  (let [raw (if (contains? event "session_id") (get event "session_id") "")
        s (value-text raw)
        sb (StringBuilder.)]
    (doseq [cp (.toArray (.codePoints ^String s))]
      (when (or (Character/isLetterOrDigit (int cp)) (= cp 0x2d) (= cp 0x5f))
        (.appendCodePoint sb (int cp))))
    (let [res (str sb)] (if (empty? res) "unknown" res))))

(defn- round-size [tokens]
  (long (Math/rint (/ (double tokens) 1000.0))))

(defn- abs-cwd-for-event [event]
  (state/resolve-path* (or (value/present (get event "cwd")) ".")))
