(ns ai.agents.state
  "Shared state, JSONL and config path helpers for the agent tools."
  (:require [ai.agents.value :as value]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util HexFormat]))

(declare read-jsonl-with)

(defn join-path
  "Join path segments with the platform separator."
  [& parts]
  (str (apply fs/path parts)))

(def ^:private module-root
  (delay (-> (io/resource "ai/agents/state.clj") io/file fs/real-path fs/parent fs/parent fs/parent fs/parent)))

(defn module-dir [] @module-root)

(defn tool-bin-dir [] (join-path (module-dir) "bin"))

(defn home [env]
  (or (value/present (get env "HOME")) (System/getProperty "user.home")))

(defn state-home [env]
  (or (value/present (get env "XDG_STATE_HOME")) (join-path (home env) ".local" "state")))

(defn config-home [env]
  (or (value/present (get env "XDG_CONFIG_HOME")) (join-path (home env) ".config")))

(defn data-home [env]
  (or (value/present (get env "XDG_DATA_HOME")) (join-path (home env) ".local" "share")))

(defn cache-home [env]
  (or (value/present (get env "XDG_CACHE_HOME")) (join-path (home env) ".cache")))

(defn bin-home [env]
  (or (value/present (get env "XDG_BIN_HOME")) (join-path (home env) ".local" "bin")))

(defn agents-dir [env]
  (join-path (state-home env) "agents"))

(defn history-path [env]
  (join-path (agents-dir env) "history.jsonl"))

(defn analytics-history-path
  "Agent analytics allows AGENT_ANALYTICS_HISTORY to point at another journal."
  [env]
  (or (value/present (get env "AGENT_ANALYTICS_HISTORY")) (history-path env)))

(defn quota-path [env]
  (join-path (agents-dir env) "quota.json"))

(defn quota-history-path [env]
  (join-path (agents-dir env) "quota-history.jsonl"))

(defn economy-path [env]
  (join-path (agents-dir env) "economy"))

(defn reported-dir [env]
  (join-path (agents-dir env) "reported"))

(defn cooldown-dir [env]
  (join-path (agents-dir env) "cooldowns"))

(defn launch-path
  "What `ask` was asked to start for a run, kept to start it again elsewhere."
  [env run-id]
  (join-path (agents-dir env) "launches" (str run-id ".json")))

(defn context-dir [env]
  (join-path (agents-dir env) "context"))

(defn outbox-dir [env]
  (join-path (agents-dir env) "outbox"))

(defn undelivered-dir [env]
  (join-path (agents-dir env) "undelivered"))

(defn gate-dir [env]
  (or (value/present (get env "AGENT_GATE_DIR"))
      (join-path (state-home env) "agent-gate")))

(defn gate-requests-dir [env]
  (join-path (gate-dir env) "requests"))

(defn gate-calls-dir [env]
  (join-path (gate-dir env) "calls"))

(defn gate-history-path
  "Explicit AGENT_GATE_HISTORY, else the shared journal unless AGENT_GATE_DIR isolates state."
  [env]
  (or (value/present (get env "AGENT_GATE_HISTORY"))
      (when-not (value/present (get env "AGENT_GATE_DIR"))
        (history-path env))))

(defn claude-config-dir [env]
  (or (value/present (get env "CLAUDE_CONFIG_DIR"))
      (join-path (config-home env) "claude")))

(defn claude-projects-dir [env]
  (join-path (claude-config-dir env) "projects"))

(defn omp-agent-dir [env]
  (or (value/present (get env "OMP_AGENT_DIR"))
      (join-path (home env) ".omp" "agent")))

(defn roles-path [repo]
  (join-path repo "ai" "agents" "config" "roles.json"))

(defn handoff-dir [repo]
  (join-path repo ".agents" "handoff"))

(defn specs-dir [repo]
  (join-path repo ".agents" "specs"))

(defn parse-json
  "Parse JSON text into Clojure data, or return fallback on blank or invalid input."
  ([text]
   (parse-json text nil))
  ([text fallback]
   (if (and (string? text) (not (str/blank? text)))
     (try (json/parse-string text)
          (catch Exception _ fallback))
     fallback)))

(defn parse-json!
  "Parse JSON text, throwing on invalid input."
  [text]
  (when-not (string? text) (throw (ex-info "invalid JSON" {})))
  (json/parse-string text))

(defn json-pretty
  "Serialize data as indented JSON."
  [data]
  (json/generate-string data {:pretty {:indentation "  " :indent-arrays? true :object-field-value-separator ": "}}))

(defn read-json
  "Read and parse a JSON file, returning fallback when missing or malformed."
  ([path]
   (read-json path nil))
  ([path fallback]
   (try
     (parse-json (slurp (str path)) fallback)
     (catch Exception _ fallback))))

(defn json-string
  "Serialize data as compact JSON."
  [data]
  (json/generate-string data))

(defn omap
  "Ordered map preserving insertion order in JSON output."
  [& kvs]
  (apply ordered/ordered-map kvs))

(defn value-text
  "Display text for a JSON-derived value: nil is empty, strings pass through,
  containers render as compact JSON, everything else uses str."
  [v]
  (cond
    (nil? v) ""
    (string? v) v
    (or (map? v) (sequential? v)) (json-string v)
    :else (str v)))

(defn write-json!
  "Atomically write data as JSON, creating parent directories. Returns path."
  [path data]
  (let [target (str path)
        parent (fs/parent target)
        dir (if parent (str parent) ".")]
    (fs/create-dirs dir)
    (let [tmp (fs/create-temp-file {:dir dir :prefix ".tmp-"})]
      (try
        (spit (str tmp) (json-string data))
        (fs/move tmp target {:replace-existing true :atomic-move true})
        target
        (finally
          (fs/delete-if-exists tmp))))))

(defn append-jsonl!
  "Append one JSON object as a line. Best effort:
  returns true on success and false on any IO failure."
  [path entry]
  (try
    (let [target (str path)
          parent (fs/parent target)]
      (when parent (fs/create-dirs parent))
      ;; One write call, so that lines of concurrent processes never mix.
      (with-open [out (io/output-stream target :append true)]
        (.write out (.getBytes (str (json-string entry) "\n") "UTF-8")))
      true)
    (catch Exception _ false)))

(defn read-jsonl
  "Read newline-delimited JSON values, skipping blank and malformed lines.
  Returns a vector; missing or unreadable files yield []."
  [path]
  (read-jsonl-with path identity))

(defn read-journal
  "Read JSONL and keep only object entries, like the board/analytics journals."
  [path]
  (read-jsonl-with path (filter map?)))

(defn sha1-hex
  "Lowercase hexadecimal SHA-1 digest of UTF-8 text."
  [^String s]
  (let [digest (MessageDigest/getInstance "SHA-1")]
    (.formatHex (HexFormat/of) (.digest digest (.getBytes s StandardCharsets/UTF_8)))))

(defn valid-run-id?
  "True for a run id of 16 to 128 ASCII letters, digits, underscores or hyphens."
  [run-id]
  (and (string? run-id) (boolean (re-matches #"[A-Za-z0-9_-]{16,128}" run-id))))

(defn resolve-path*
  "Resolve symlinks (including dangling ones) and the longest existing parent,
  keeping missing trailing path segments."
  [path]
  (let [abs (fs/normalize (fs/absolutize (str path)))]
    (loop [p abs tail [] hops 0]
      (cond
        (> hops 40) (str p)
        (fs/sym-link? p)
        (recur (fs/normalize (fs/path (fs/parent p) (fs/read-link p))) tail (inc hops))
        (fs/exists? p)
        (let [real (try (fs/real-path p) (catch Exception _ p))]
          (str (fs/normalize (reduce fs/path real tail))))
        :else
        (if-let [parent (fs/parent p)]
          (recur parent (cons (fs/file-name p) tail) hops)
          (str abs))))))

(defn- read-jsonl-with [path xf]
  (try
    (with-open [r (io/reader (str path) :encoding "UTF-8")]
      (into [] (comp (keep (fn [line]
                             (when-not (str/blank? line)
                               (parse-json line))))
                     xf)
            (line-seq r)))
    (catch Exception _ [])))
