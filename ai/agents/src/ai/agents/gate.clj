(ns ai.agents.gate
  "PreToolUse and Stop hooks for the shared agent permission gate."
  (:require [ai.agents.gate-io :as gate-io]
            [ai.agents.gate.scratch :as scratch]
            [ai.agents.gate.shell :as shell]
            [ai.agents.proc :as proc]
            [ai.agents.scope :as scope]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [babashka.cli :as cli]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io BufferedReader IOException StringReader]
           [java.lang ProcessHandle]
           [java.time Instant]))

(declare agy-stop! agy-last-reply
         json-value print-json parse-args hook! deny-unevaluated!
         agy-output report-stop! report-failure! record-todo! evaluate-pre emit! tool-name)

(def ^:private agent-uri-re #"(?d)^agent://[A-Za-z0-9._:/-]+$")
(def ^:private patch-path-re #"(?dm)^\*\*\* (?:Add File|Update File|Delete File|Move to): (.+)$")
(def ^:private noisy-read-names
  #{"package-lock.json" "pnpm-lock.yaml" "yarn.lock" "Cargo.lock" "uv.lock" "poetry.lock" "composer.lock"})
(def ^:private noisy-read-dirs ["/node_modules/" "/dist/" "/build/"])
(def ^:private todo-tools #{"todo" "todowrite" "todoread" "todo_write" "todo_read"})

(def ^:private value-text state/value-text)

(def ^:private usage "usage: agent-gate [--client CLIENT] [--event EVENT]")

(defn -main [& argv]
  (let [{:keys [opts error help?]} (parse-args argv)
        env (into {} (System/getenv))]
    (cond
      help? (println usage)
      error (do (binding [*out* *err*] (println error)) (System/exit 2))
      :else
      (let [client (:client opts)
            event (:event opts)
            ;; Only these can be a PreToolUse call, which must not pass unchecked.
            gating? (contains? #{"auto" "pre"} event)]
        (try
          (let [payload (json-value (slurp *in*) nil)]
            (cond
              (map? payload) (hook! env client event payload)
              gating? (deny-unevaluated! client)))
          (catch Throwable e
            (if gating? (deny-unevaluated! client) (throw e))))))))

(defn- hook! [env client event payload]
  (if (= client "agy")
    (print-json (agy-output env payload event))
    (let [hook (or (value/present (get payload "hook_event_name")) (value/present (get payload "hookEventName")))
          stop? (or (= "stop" event) (and (= "auto" event) (#{"Stop" "SubagentStop"} hook)))]
      (cond
        stop? (when-let [{:keys [reason]} (report-stop! env payload)]
                (print-json {"decision" "block" "reason" reason}))
        (= "stop-failure" event) (report-failure! env payload)
        :else
        (do
          (record-todo! env (tool-name payload) (get payload "tool_input"))
          (when-let [decision (evaluate-pre env payload client)]
            (emit! env client (tool-name payload) decision)))))))

(def ^:private unevaluated "agent-gate could not evaluate this call")

(defn- deny-unevaluated! [client]
  (print-json (if (= client "agy")
                {"decision" "deny" "reason" unevaluated}
                {"hookSpecificOutput" {"hookEventName" "PreToolUse" "permissionDecision" "deny"
                                       "permissionDecisionReason" unevaluated}})))

(defn- json-value [text fallback]
  (try
    ;; A hook or string-encoded tool input must be a single JSON value.
    (with-open [r (BufferedReader. (StringReader. text))]
      (let [values (seq (json/parsed-seq r))]
        (if (and values (nil? (next values))) (first values) fallback)))
    (catch Exception _ fallback)))

(defn- read-json-file [path fallback]
  (try (json-value (slurp (str path)) fallback)
       (catch IOException _ fallback)))

(defn- print-json [object]
  (println (json/generate-string object {:escape-non-ascii true})))

(defn- unix-seconds [] (quot (System/currentTimeMillis) 1000))

(defn- agent-uri? [target]
  (and (re-find agent-uri-re target) (not (str/includes? target ".."))))

(defn- scratch? [env path]
  (some #(and (fs/directory? %) (scope/within path (shell/real-path %)))
        ["/tmp" "/private/tmp" (or (value/present (env "TMPDIR")) "/tmp")
         (state/join-path (or (value/present (env "CLAUDE_CONFIG_DIR"))
                              (state/join-path (shell/home env) ".config/claude")) "projects")]))

(defn- append-event! [path entry]
  (when path (state/append-jsonl! path (assoc entry "at" (unix-seconds)))))

(defn- log-spec-write! [env workspace client tool target]
  (let [raw (or (some #(value/present (env %)) ["ASK_SPEC_NAME" "ASK_WORKER_NAME" "HC_TERMINAL_ID"]) client)
        name (or (not-empty (str/replace (or raw "") #"[^A-Za-z0-9._-]+" "")) "writes")
        dir (state/handoff-dir workspace)
        file (state/join-path dir (str name ".writes.log"))]
    (try
      (fs/create-dirs dir)
      (when (scope/within (shell/canon env file workspace) workspace)
        (let [now (Instant/ofEpochSecond (unix-seconds))]
          (spit file (str now "\t" tool "\t" target "\n") :append true)))
      (catch IOException _ nil))))

(defn- log-write-stat! [env client action target]
  (append-event! (state/history-path env)
                 {"event" "write_gate" "name" (or (value/present (env "ASK_WORKER_NAME")) (value/present (env "HC_TERMINAL_ID")) client)
                  "action" action "path" target}))

(defn- parse-integer [n]
  (cond
    (integer? n) n
    (string? n) (parse-long (str/trim n))))

(defn- batch-limit [env shell? write?]
  (when (or shell? write?)
    (let [kind (if shell? "bash" "write")
          threshold (parse-integer (get env (if shell? "ASK_BATCH_BASH" "ASK_BATCH_WRITE") "25"))
          step (parse-integer (get env "ASK_BATCH_STEP" "15"))
          worker (or (value/present (env "ASK_WORKER_NAME")) (value/present (env "HC_TERMINAL_ID")))]
      (when (and worker threshold step (pos? threshold) (pos? step))
        (let [file (state/join-path (state/gate-calls-dir env)
                                    (str (str/replace worker #"[^A-Za-z0-9._-]+" "_") ".json"))
              counts (read-json-file file {})
              count-before (get counts kind)
              n (inc' (if (integer? count-before) count-before 0))]
          (try (state/write-json! file (assoc counts kind n))
               (catch IOException _ nil))
          (when (and (>= n threshold) (zero? (mod (- n threshold) step)))
            (shell/deny (str "Batching limit (" n " " kind " calls in this run): "
                             "combine remaining commands/edits into one script or batched call."))))))))

(defn- target-boundary [env targets workspace write?]
  (or (some (fn [[target resolved]]
              (if (str/starts-with? target "agent://")
                (when-not (agent-uri? target) (shell/deny (str "Invalid agent:// URI '" target "'.")))
                (or (shell/other-project-denial env target resolved workspace)
                    (when (and write? (not (scope/within resolved workspace)) (not (scratch? env resolved)))
                      (shell/deny (str "Project boundary: cannot write '" target "' outside '" workspace "'."))))))
            targets)
      (when (and (seq targets) (every? (comp agent-uri? first) targets))
        (shell/allow "Harness-internal agent:// URI."))))

(defn- noisy-read-denial [targets spec-files]
  (some (fn [[_ path]]
          (when path
            (let [base (shell/basename path)]
              (when (and (or (noisy-read-names base) (some #(str/includes? path %) noisy-read-dirs))
                         (not-any? #(or (= base (shell/basename %)) (str/ends-with? path (str/replace % #"^[./]+" "")))
                                   spec-files))
                (shell/deny (str "Skipping noisy/generated file '" base "' to save context. Use grep/targeted search if needed."))))))
        targets))

(defn- write-review [env targets spec-files workspace base-dir]
  (some (fn [[_ path]]
          (when path
            (let [base (shell/basename path)]
              (cond
                (or (= base ".env") (str/starts-with? base ".env.")
                    (str/includes? base "secret") (str/includes? base "credential"))
                ["sensitive-file" path]
                (empty? spec-files) nil
                (not (scope/in-spec-scope path spec-files workspace base-dir)) ["out-of-spec-write" path]
                (= "0" (env "ASK_AUTOALLOW")) ["spec-write" path]))))
        targets))

(defn- scope-denial [path spec-files]
  (shell/deny (str "Outside spec scope (" path "). Allowed: " (str/join ", " spec-files))))

(defn- wait-for-decision [env decision-file parent tag id]
  (let [start (System/nanoTime)
        timeout (or (parse-integer (env "AGENT_GATE_TIMEOUT")) 110)
        elapsed #(- (System/nanoTime) start)]
    (loop []
      (if (< (elapsed) (*' timeout 1000000000))
        (if (fs/regular-file? decision-file)
          (let [data (read-json-file decision-file {})
                approved? (= "allow" (get data "decision"))
                reason (or (value/present (get data "reason"))
                           (if approved? "Approved by orchestrator" "Denied by orchestrator"))]
            [(if approved? "allow" "deny") reason (quot (elapsed) 1000000000)])
          (do (Thread/sleep 250) (recur)))
        ["deny" (str "Timed out waiting for orchestrator (" parent ") to review " tag " request (" id ").")
         (quot (elapsed) 1000000000)]))))

(defn- request-review! [{:keys [env client tool shell? cmd cwd workspace parent]} tag path]
  (let [outbox (value/present (env "ASK_OUTBOX"))
        requests (state/gate-requests-dir env)
        id (str "req-" (unix-seconds) "-" (.pid (ProcessHandle/current)) "-" (rand-int 32768))
        file (state/join-path (or outbox requests) (str id (if outbox ".json" ".req.json")))
        decision-file (state/join-path requests (str id ".decision.json"))
        worker (or (value/present (env "HC_TERMINAL_ID")) client)
        request (cond-> {"project" workspace "id" id "worker" worker "parent" parent "client" client
                         "tool" tool "tag" tag "command" (if shell? cmd "") "path" path "cwd" cwd}
                  ;; The child cannot write the journal; whoever decides does it (gate-io/log-decision!).
                  outbox (assoc "sandboxed" true "at" (unix-seconds)))]
    (state/write-json! file request)
    (try
      (if (or outbox
              (let [msg (gate-io/perm-request-message request (str client " " tool))
                    hc (or (value/present (env "AGENT_GATE_HC")) "hc")]
                (zero? (:exit (proc/run-process {:cmd [hc "send" parent msg] :env env
                                                 :in :closed :out :discard :err :discard}
                                                nil)))))
        (conj (wait-for-decision env decision-file parent tag id) true)
        (conj (shell/deny (str "Could not reach orchestrator '" parent "' to review " tag " request.")) false))
      (finally
        (gate-io/drop-request-files! {:request file :decision decision-file})))))

(defn- review-or-allow! [{:keys [env client tool shell? write? cmd workspace parent] :as ctx}
                         path targets spec-files base-dir]
  (let [[write-tag resolved] (when write? (write-review env targets spec-files workspace base-dir))
        tag (or write-tag (when shell?
                            (shell/shell-review-tag
                             cmd #(scratch/own-cleanup? env cmd (shell/parse-command env cmd)))))
        path (or resolved path)]
    (cond
      (and (= "out-of-spec-write" tag) (= "deny" (env "ASK_OUT_OF_SCOPE")))
      (do (log-write-stat! env client "blocked" path) (scope-denial path spec-files))

      tag
      (do (when write? (log-write-stat! env client "prompted" path))
          (cond
            (seq parent) (conj (request-review! ctx tag path) tag)
            (= "out-of-spec-write" tag) (scope-denial path spec-files)
            :else (shell/deny (str tag " needs review and this run has no orchestrator."))))

      write?
      (let [paths (keep second targets)]
        (when (and (seq paths) (every? #(scope/within % workspace) paths))
          (when (seq spec-files)
            (doseq [target paths]
              (log-spec-write! env workspace client tool target)
              (log-write-stat! env client "auto" target)))
          (shell/allow ""))))))

(defn- evaluate-delegated [{:keys [env cwd cmd shell? write? read?] :as ctx} workspace path raw-targets]
  (let [workspace (or (not-empty workspace) (proc/git-root env cwd) cwd)
        workspace (if (fs/directory? workspace) (shell/real-path workspace) workspace)
        base (or (not-empty (env "ASK_BASE")) workspace)
        base (if (fs/directory? base) (shell/real-path base) base)
        specs (remove empty? (text/split-lines-or-empty (get env "ASK_SPEC_FILES" "")))
        targets (map (fn [target]
                       [target (when-not (if shell? (agent-uri? target) (str/starts-with? target "agent://"))
                                 (shell/canon env target cwd))])
                     raw-targets)]
    (or (when (and shell? (seq cmd)) (shell/worker-boundary env cmd))
        (when-not (scope/within cwd workspace)
          (shell/deny (str "Project boundary: working directory '" cwd "' is outside '" workspace "'.")))
        (if shell?
          (when (seq cmd) (shell/shell-project-boundary env cmd cwd workspace))
          (target-boundary env targets workspace write?))
        (when (and write? (= "1" (env "ASK_READONLY")))
          (shell/deny "Task is read-only (spec has no editable files)."))
        (batch-limit env shell? write?)
        (when read? (noisy-read-denial targets specs))
        (review-or-allow! (assoc ctx :workspace workspace) path targets specs base))))

;; A whitespace-only path is still a path and must be checked by the gate.
(defn- path-text [v]
  (when (string? v) (not-empty v)))

(defn- tool-name [payload]
  (or (value/present (get payload "tool_name")) (value/present (get payload "toolName")) ""))

(defn- evaluate-pre [env payload client]
  (let [tool (tool-name payload)
        tool-lc (.toLowerCase ^String tool java.util.Locale/ROOT)
        has-kind? (fn [kinds] (some #(str/includes? tool-lc %) kinds))
        shell? (has-kind? ["bash" "shell" "exec" "terminal" "command"])
        write? (and (not (todo-tools tool-lc))
                    (has-kind? ["write" "edit" "patch" "create" "replace" "delete" "remove"]))
        read? (and (not shell?) (not write?) (has-kind? ["read" "view" "cat"]))
        raw-args (get payload "tool_input" (get payload "toolArgs"))
        args (if (string? raw-args) (json-value raw-args {"patch" raw-args}) raw-args)
        args (when (map? args) args)
        raw-cmd (get args "command" (get args "cmd"))
        cmd (if (sequential? raw-cmd) (str/join " " (map value-text raw-cmd))
                (if (string? raw-cmd) raw-cmd ""))
        parent (get env "ASK_PARENT" "")
        workspace (get env "ASK_WORKSPACE" "")]
    (or (when (and shell? (seq cmd)) (shell/hard-boundary env cmd parent))
        (when (and shell? (seq cmd))
          (shell/commit-boundary env cmd (or (path-text (get payload "cwd")) (str (fs/cwd)))))
        (when (or (seq parent) (seq workspace))
          (let [cwd (path-text (get payload "cwd"))
                cwd (shell/real-path (if (and cwd (fs/directory? cwd)) cwd (fs/cwd)))
                path (or (some #(path-text (get args %))
                               ["file_path" "notebook_path" "path" "target_file"]) "")
                patch (some #(value/present (get args %)) ["patch" "input" "command"])
                targets (into (if (seq path) [path] [])
                              (when (and patch (str/includes? patch "*** Begin Patch"))
                                (map second (re-seq patch-path-re patch))))]
            (evaluate-delegated {:env env :client client :tool tool :cwd cwd :cmd cmd :parent parent
                                 :shell? shell? :write? write? :read? read?}
                                workspace path targets))))))

(defn- emit! [env client tool [decision reason wait-s waited tag]]
  (when-not (seq (env "ASK_OUTBOX"))
    (append-event! (state/gate-history-path env)
                   (cond-> {"event" "gate" "name" (or (value/present (env "HC_TERMINAL_ID")) "unknown")
                            "client" client "tool" tool "decision" decision "reason" reason "wait_s" wait-s}
                     tag (assoc "tag" tag))))
  (print-json {"hookSpecificOutput" (cond-> (array-map "hookEventName" "PreToolUse" "permissionDecision" decision)
                                      (seq reason) (assoc "permissionDecisionReason" reason)
                                      (true? waited) (assoc "permissionWait" true))}))

(defn- agy-output [env payload event]
  (if (= event "stop")
    (if-let [{:keys [reason]} (agy-stop! env payload)]
      {"decision" "continue" "reason" reason}
      {})
    (try
      (let [call (get payload "toolCall")
            _ (when-not (and (map? call) (contains? call "name")) (throw (ex-info "Invalid toolCall" {})))
            tool (get call "name")
            args (or (get call "args") {})
            _ (when-not (map? args) (throw (ex-info "Invalid toolCall args" {})))
            workspace-paths (get payload "workspacePaths")
            cwd (or (path-text (get args "Cwd"))
                    (path-text (get payload "cwd"))
                    (when (sequential? workspace-paths) (first workspace-paths)))
            _ (record-todo! env tool args)
            shell? (= tool "run_command")
            input (if shell? {"command" (get args "CommandLine")}
                      {"file_path" (some #(path-text (get args %))
                                         ["TargetFile" "Path" "AbsolutePath"])})
            [decision reason] (evaluate-pre env {"tool_name" (if shell? "bash" tool) "tool_input" input "cwd" cwd} "omp")]
        (cond-> (array-map "decision" (case decision "allow" "auto_approve" "deny" "deny" "allow"))
          (seq reason) (assoc "reason" reason)))
      (catch Throwable _ {"decision" "deny" "reason" unevaluated}))))

(defn- record-todo!
  "Journal a delegated agy or opencode child's native todo list as progress.
  omp sends its own from the extension, where the whole list is known."
  [env tool args]
  (when (and (#{"update_steps" "todowrite"} tool) (seq (env "ASK_PARENT")) (map? args))
    (try (proc/run-process {:cmd [(state/join-path (state/tool-bin-dir) "ask") "--checkin"] :env env
                            :in (json/generate-string (select-keys args ["steps" "todos"]))
                            :out :discard :err :discard}
                           10000)
         (catch Exception _ nil))))

(defn- report-stop! [env payload]
  (when (seq (env "ASK_PARENT"))
    (let [msg (or (some #(value/present (get payload %)) ["last_assistant_message" "transcript_summary" "reason"])
                  "finished")]
      (try
        (let [tokens (usage/of-payload payload)
              work (usage/with-skills env payload (get payload "work"))
              report-env (cond-> env
                           tokens (assoc "ASK_TOKENS" (json/generate-string tokens))
                           (some? work) (assoc "ASK_WORK" (json/generate-string work)))
              res (proc/run-process {:cmd [(state/join-path (state/tool-bin-dir) "ask") "--report"]
                                     :env report-env
                                     :dir (value/present (env "ASK_BASE")) :in msg
                                     :out :string :err :discard}
                                    nil)]
          (when (= 5 (:exit res))
            {:bounce true :reason (text/trim-whitespace (:out res))}))
        (catch IOException _ nil)))))

(defn- report-failure!
  "Claude Code's StopFailure hook: the turn ended on an API error."
  [env payload]
  (when (seq (env "ASK_PARENT"))
    (try (proc/run-process {:cmd [(state/join-path (state/tool-bin-dir) "ask") "--failure"] :env env
                            :dir (value/present (env "ASK_BASE"))
                            :in (json/generate-string
                                 {"name" (value-text (get payload "error"))
                                  "message" (str/join " " (keep #(value/present (value-text (get payload %)))
                                                                ["error_details" "last_assistant_message"]))})
                            :out :discard :err :discard}
                           120000)
         (catch IOException _ nil))))

(defn- agy-stop!
  "agy's Stop hook: hand over its last reply, or the error that ended the turn."
  [env {:strs [terminationReason error fullyIdle transcriptPath]}]
  (cond
    (= "ERROR" terminationReason) (do (report-failure! env {"error" (value-text error)}) nil)
    ;; Its background work wakes it again, and this hook with it.
    (or (false? fullyIdle) (= "USER_CANCELED" terminationReason)) nil
    :else (report-stop! env {"last_assistant_message" (agy-last-reply transcriptPath) "transcriptPath" transcriptPath})))

(defn- agy-last-reply
  "Text of the last answer to the last user message. The transcript_full.jsonl beside
  the transcript holds the replies uncut."
  [path]
  (when (value/present path)
    (let [full (str/replace path #"transcript\.jsonl$" "transcript_full.jsonl")
          steps (state/read-journal (if (fs/exists? full) full path))]
      (->> (rseq steps)
           (take-while #(not= "USER_INPUT" (get % "type")))
           (some #(when (= "PLANNER_RESPONSE" (get % "type")) (value/present (get % "content"))))))))

(defn- parse-args [argv]
  (if (some #{"-h" "--help"} argv)
    {:help? true}
    (try {:opts (cli/parse-opts argv {:spec {:client {:default "claude"} :event {:default "auto"}} :restrict true})}
         (catch clojure.lang.ExceptionInfo e
           {:error (str usage "\nagent-gate: error: " (ex-message e))}))))
