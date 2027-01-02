(ns ai.agents.spec
  "Task spec validation, child prompts, roles and shared ask runtime helpers."
  (:require [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]))

(def sandbox-levels ["offline" "on" "off"])

(declare die run project-key project-root spec-problems git)

(def ^:private report-max-lines 15)

(defn load-spec
  ([ctx path] (load-spec ctx path "."))
  ([ctx path directory]
   (let [invalid (str "invalid spec '" path "'")
         spec (try
                (state/parse-json! (fs/slurp path))
                (catch Exception _
                  (die (str invalid ": not a JSON object (agents/task.schema.json)"))))]
     (when-not (map? spec)
       (die (str invalid ": not a JSON object (agents/task.schema.json)")))
     (let [problems (spec-problems ctx spec)]
       (when (seq problems)
         (die (str invalid ":\n  - " (str/join "\n  - " problems))))
       (let [wanted (get spec "workspace")]
         (when (and (value/present wanted)
                    (not= (project-key ctx wanted) (project-key ctx directory)))
           (die (str "spec is for project '" wanted "' but this is '"
                     (project-root ctx directory) "'"))))
       spec))))

(defn spec-task [spec]
  (let [lines (atom [(str "Goal: " (get spec "goal"))])]
    (when (seq (get spec "context"))
      (swap! lines conj (str "Read first: " (str/join ", " (get spec "context")) ".")))
    (if (seq (get spec "files"))
      (do
        (swap! lines conj (str "You may edit only: " (str/join ", " (get spec "files")) "."))
        (swap! lines conj (str "Write repo files only by absolute path inside the allowed globs. "
                               "Never write to agent:// URIs; report results in your final message "
                               "or in .agents/handoff/<topic>.md.")))
      (do
        (swap! lines conj "Read-only: do not edit files.")
        (swap! lines conj (str "Never write to agent:// URIs; report results in your final message "
                               "or in .agents/handoff/<topic>.md."))))
    (when (seq (get spec "criteria"))
      (swap! lines into (cons "Also required (a reviewer checks these; they are not run):"
                              (map #(str "- " %) (get spec "criteria")))))
    (let [max-lines (let [v (get spec "report_max_lines")]
                      (if (and (integer? v) (pos? v)) v report-max-lines))]
      (swap! lines conj (str "Report at most " max-lines
                             " lines (file:line refs, what changed, what to test).")))
    (str/join "\n" (concat @lines
                           ["Acceptance (shell commands; each must exit 0):"]
                           (map #(str "- " %) (get spec "accept"))))))

(defn die
  ([message] (die message 1))
  ([message code]
   (throw (ex-info message {::exit code ::message message}))))

(defn resolve-dir [ctx dir]
  (let [d (str dir)]
    (if (str/starts-with? d "/")
      d
      (str (fs/path (:cwd ctx) d)))))

(defn run
  "Run a subprocess capturing UTF-8 output. Returns {:exit :out :err}."
  ([ctx argv] (run ctx argv {}))
  ([ctx argv {:keys [timeout dir env merge-stderr?]}]
   (let [cmd (mapv str argv)
         ms (when (some? timeout) (max 1 (long (Math/ceil (* 1000.0 (double timeout))))))
         r (proc/run-process {:cmd cmd
                              :env (or env (:env ctx))
                              :dir (resolve-dir ctx (or dir (:cwd ctx)))
                              :in :inherit
                              :out :string
                              :err (if merge-stderr? :out :string)}
                             ms)]
     (if (some? timeout)
       (select-keys (update r :out #(or % "")) [:exit :out :err])
       (select-keys (assoc r :out (or (:out r) "") :err (or (:err r) "")) [:exit :out :err])))))

(defn run-bytes [ctx argv]
  (let [r (proc/run-process {:cmd (mapv str argv)
                             :env (:env ctx)
                             :dir (resolve-dir ctx (:cwd ctx))
                             :in :inherit
                             :out :bytes
                             :err :string}
                            nil)]
    {:exit (:exit r)
     :out (or (:out r) (byte-array 0))
     :err (or (:err r) "")}))

(defn project-root
  ([ctx] (project-root ctx "."))
  ([ctx directory]
   (or (proc/git-root (:env ctx) (resolve-dir ctx directory))
       (state/resolve-path* (resolve-dir ctx directory)))))

(defn project-key
  ([ctx] (project-key ctx "."))
  ([ctx directory]
   (let [common (git ctx directory "rev-parse" "--path-format=absolute" "--git-common-dir")
         base (if (not-empty common) common (project-root ctx directory))]
     (subs (state/sha1-hex base) 0 10))))

(defn log
  "Append one event to history.jsonl. Best effort."
  [ctx event name text & kvs]
  (let [base (state/omap "at" (long ((:now-fn ctx)))
                         "event" event
                         "name" name
                         "text" text)
        entry (reduce (fn [m [k v]] (assoc m k v)) base (partition 2 kvs))]
    (state/append-jsonl! (state/history-path (:env ctx)) entry)
    nil))

(defn path-stem [path]
  (fs/strip-ext (fs/file-name (str path))))

(defn mono-now [ctx] ((:mono-fn ctx)))

(defn roles-path [ctx]
  (state/config-file (:env ctx) (fs/parent (fs/absolutize (:bin-dir ctx))) "roles.json"))

(defn roles-data [ctx]
  (state/parse-json! (fs/slurp (roles-path ctx))))

(defn- nonblank? [value]
  (and (string? value)
       (seq (text/trim-whitespace value))
       (not (str/includes? value "\u0000"))))

(defn- git [ctx directory & args]
  (let [done (run ctx (into ["git" "-C" (str directory)] (map str args)))]
    (if (zero? (:exit done))
      (text/trim-whitespace (:out done))
      "")))

(defn- array-of-nonblank? [v]
  (and (sequential? v) (every? nonblank? v)))

(defn- accept-array-ok? [v]
  (or (nil? v) (array-of-nonblank? v)))

(defn- field-schema [message pred]
  [:fn {:error/message message} pred])

(defn- nonblank-field [label]
  (field-schema (str label " must be a non-empty string") nonblank?))

(defn- boolean-field [label]
  (field-schema (str label " must be a boolean") boolean?))

(defn- choice-field [label options]
  (let [allowed (set options)]
    (field-schema (str label " must be one of: " (str/join ", " options))
                  #(contains? allowed %))))

(defn- array-field [label]
  (field-schema (str label " must be an array of non-empty strings (not a single string)")
                array-of-nonblank?))

(defn- files-field []
  [:and
   (array-field "files")
   (field-schema "files entries must be single-line paths or globs"
                 (fn [v]
                   (not (and (array-of-nonblank? v)
                             (some #(not= [%] (text/split-lines-or-empty %)) v)))))])

(defn- accept-field []
  [:and
   (field-schema "accept must be an array of non-empty strings (not a single string)"
                 accept-array-ok?)
   (field-schema "accept needs at least one shell command"
                 (fn [v]
                   (not (and (accept-array-ok? v)
                             (or (nil? v) (empty? v))))))])

(def ^:private spec-schema
  [:map {:closed true}
   ["goal" (nonblank-field "goal")]
   ["workspace" {:optional true} (nonblank-field "workspace")]
   ["sudo_reason" {:optional true} (nonblank-field "sudo_reason")]
   ["autoallow" {:optional true} (boolean-field "autoallow")]
   ["needs_sudo" {:optional true} (boolean-field "needs_sudo")]
   ["out_of_scope" {:optional true} (choice-field "out_of_scope" ["prompt" "deny"])]
   ["effort" {:optional true}
    (choice-field "effort" ["none" "off" "minimal" "low" "medium" "high" "xhigh" "max" "auto"])]
   ["sandbox" {:optional true} (choice-field "sandbox" sandbox-levels)]
   ["kit" {:optional true} (array-field "kit")]
   ["report_max_lines" {:optional true}
    (field-schema "report_max_lines must be a positive integer"
                  (fn [v] (and (integer? v) (pos? v))))]
   ["context" {:optional true} (array-field "context")]
   ["files" {:optional true} (files-field)]
   ["accept" (accept-field)]
   ["criteria" {:optional true} (array-field "criteria")]])

(def ^:private field-order
  ["goal" "workspace" "sudo_reason" "autoallow" "needs_sudo"
   "out_of_scope" "effort" "sandbox" "kit" "report_max_lines" "context" "files" "accept" "criteria"])

(defn- accept-syntax-problems [ctx commands]
  (mapcat
   (fn [command]
     (let [done (run ctx ["bash" "-n" "-c" command])]
       (when (not (zero? (:exit done)))
         [(str "accept[] has invalid Bash syntax: "
               (text/value-repr (text/slice-code-points command 0 70))
               " (prose goes in goal/criteria)")])))
   commands))

(defn- field-problem [field message]
  (cond
    (= message "missing required key")
    (case field
      "goal" "goal must be a non-empty string"
      "accept" "accept needs at least one shell command"
      (str field " is required"))

    (= message "disallowed key")
    (str "unknown field: " field)

    :else message))

(defn- field-problems [field messages]
  (let [messages (cond
                   (nil? messages) []
                   (sequential? messages) messages
                   :else [messages])]
    (mapv #(field-problem field %) messages)))

(defn- ordered-problems [errors bash-errors]
  (let [errors (or errors {})
        fields (set field-order)
        unknown (sort (remove fields (keys errors)))
        known (filter #(or (contains? errors %) (and (= % "accept") (seq bash-errors)))
                      field-order)
        problems (fn [field]
                   (concat (field-problems field (get errors field))
                           (when (= field "accept") bash-errors)))]
    (vec (concat (mapcat #(field-problems % (get errors %)) unknown)
                 (mapcat problems known)))))

(defn- spec-problems [ctx spec]
  (let [errors (me/humanize (m/explain spec-schema spec))
        commands (get spec "accept")
        bash-errors (when (and (accept-array-ok? commands) (seq commands))
                      (accept-syntax-problems ctx commands))]
    (ordered-problems errors bash-errors)))
