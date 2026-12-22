(ns agent.spawn
  "Child agent routing, argv construction and launch."
  (:require [agent.disabled :as disabled]
            [agent.quota :as quota]
            [agent.spec :as spec]
            [agent.state :as state]
            [agent.text :as text]
            [agent.value :as value]
            [agent.verify :as verify]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io IOException]))

(declare pick agent-argv partition-colon env-string quota* route-task spawn-parent
         child-task child-context warn! env-argv-strings child-argv launch-child!
         record-start! print-ungraded ungraded-recent)

(def ^:private max-children 3)
(def ^:private blocked-models ["beam-free" "mimo-v2.6-flash" "glm-5.3-flash"])
(def ^:private agy-models
  {"neon" ["gemini-4-neon" "xhigh"]
   "hydrogen" ["gemini-4-hydrogen" "xhigh"]
   "carbon" ["gemini-4-carbon" "high"]
   "helium" ["gemini-helium" "xhigh"]
   "opus" ["claude-opus-5-5" "high"]
   "sonnet" ["claude-sonnet-5-5" "high"]})

(defn spawn [ctx target args effort sudo keep sandbox review-of]
  (let [own (spawn-parent ctx)
        spec-path (when (and (= "--spec" (first args)) (= 2 (count args))) (not-empty (second args)))
        spec (when spec-path (spec/load-spec ctx spec-path))
        roles (spec/roles-data ctx)
        [rows forced] (quota* ctx)
        [target routed] (route-task ctx target args spec roles)
        [role agent model] (pick ctx target rows)
        role-cfg (get roles role)
        effort (if (and spec (not (value/present effort))) (get spec "effort" "") effort)
        effort (if (value/present effort)
                 effort
                 (if (or forced (= "low" (get rows (quota/quota-row agent model))))
                   "low"
                   (get role-cfg "effort" "")))
        sudo (if (and spec (not (value/present sudo)))
               (or (value/present (get spec "sudo_reason"))
                   (when (true? (get spec "needs_sudo")) "declared in spec"))
               sudo)
        root (spec/project-root ctx)
        run-id ((:token-hex ctx) 16)
        project (fs/file-name root)
        slug (-> (str/lower-case (str role "-" project))
                 (str/replace #"[^a-z0-9-]+" "-")
                 (text/slice-code-points 0 23)
                 (str/replace #"^-+|-+$" ""))
        name (str slug "-" ((:token-hex ctx) 4))
        text (if spec (spec/spec-task spec) (str/join " " args))
        summary (text/slice-code-points (str/join " " (text/split-whitespace (if spec (get spec "goal") text))) 0 120)
        task (child-task text agent review-of sudo)]
    (when (value/present sudo)
      (warn! (str "ask: SUDO NOTICE: this task may request elevation (" sudo ")")))
    (let [ask-ctx (child-context ctx root own name run-id spec-path spec review-of)
          child-env (env-argv-strings (:env ctx) ask-ctx)
          argv (child-argv ctx agent model effort task role-cfg sandbox sudo ask-ctx)
          project-id (spec/project-key ctx)
          labels (state/omap "ask" "1" "role" role "agent" agent "model" model "effort" effort
                             "project" project-id "project_id" project-id "run_id" run-id
                             "worktree" (state/resolve-path* root) "task" summary
                             "keep" (if keep "1" "0") "where" (str project " / " role))]
      (launch-child! ctx name own keep labels child-env argv)
      (record-start! ctx name own labels project routed spec text)
      (println (str "started " name " (" agent (if (value/present model) (str ":" model) "") "); "
                    "its reply arrives as REPORT(" name ")"))
      (print-ungraded ctx "ask: ")
      0)))

(defn pick
  "Resolve a role or agent[:model] to [role agent model]."
  [ctx target rows]
  (let [roles (spec/roles-data ctx)
        off (disabled/entries (:bin-dir ctx))]
    (if (contains? roles target)
      (let [candidates (map partition-colon (get-in roles [target "agents"]))]
        (or
         (some
          (fn [wanted]
            (some
             (fn [[agent model]]
               (let [free (str/ends-with? model "-free")
                     row (get rows (quota/quota-row agent model) "unknown")]
                 (when (and (some? ((:which-fn ctx) agent))
                            (not (disabled/disabled? off agent model))
                            (or free (some #(= row %) wanted)))
                   [target agent model])))
             candidates))
          [["ok" "low"] ["unknown"]])
         (spec/die (str "no candidate for role '" target "' has quota (see agent-quota)"))))
      (let [target (if (= target "agy") "agy:hydrogen" target)
            [agent model] (partition-colon target)
            usable? (fn [m] (and (not (disabled/disabled? off "omp" m))
                                 (not= "out" (get rows (quota/quota-row "omp" m)))))
            model (if (= target "omp") (disabled/omp-default (:bin-dir ctx) usable?) model)]
        (when-not (some #(= agent %) disabled/agents)
          (spec/die (str "unknown role or agent '" target "' (roles: "
                         (str/join ", " (keys roles))
                         "; agents: " (str/join ", " disabled/agents) ")")))
        (when (disabled/disabled? off agent model)
          (spec/die (str "'" target "' is disabled (see ask --disabled; ask --enable <id>)")))
        (when (and (= (get rows (quota/quota-row agent model)) "out")
                   (not (str/ends-with? model "-free")))
          (spec/die (str "'" target "' is out of quota (see agent-quota); use a role to pick another")))
        [agent agent model]))))

(defn agent-argv [ctx agent model effort task]
  (let [model (or model "")
        effort (or effort "")
        env (:env ctx)]
    (when (some #(str/includes? model %) blocked-models)
      (spec/die (str "model '" model "' is blocked (broken tool calling)")))
    (let [exe ((:which-fn ctx) agent)]
      (when-not (some? exe)
        (spec/die (str "'" agent "' is not installed")))
      (let [model (if (value/present model)
                    (cond
                      (and (= agent "omp") (str/starts-with? model "local-"))
                      (str "llamacpp/" model)

                      (and (= agent "agy") (contains? agy-models model))
                      (let [[prefix top] (get agy-models model)
                            level (get {"" "medium"
                                        "none" "low"
                                        "off" "low"
                                        "minimal" "low"
                                        "max" top}
                                       effort effort)]
                        (str prefix "-" (if (= level "xhigh") top level)))

                      (and (= agent "agy") (= model "gpt-oss"))
                      "gpt-oss-120b-medium"

                      :else model)
                    model)
            argv (cond-> [exe]
                   (value/present model) (into ["--model" model])
                   (and (value/present effort) (not= agent "opencode"))
                   (into [(if (= agent "omp") "--thinking" "--effort") effort])
                   (= agent "omp")
                   (into (cond-> []
                           (value/present (env-string env "ASK_MAX_TIME" "25m"))
                           (into ["--max-time" (env-string env "ASK_MAX_TIME" "25m")])
                           (value/present (env-string env "ASK_MAX_COST" ""))
                           (into ["--max-cost" (env-string env "ASK_MAX_COST" "")]))))]
        (cond
          (= agent "agy") (conj argv "-i" task)
          (= agent "opencode") (conj argv "--prompt" task)
          :else (conj argv task))))))

(defn hc [ctx & args]
  (let [done (spec/run ctx (cons (:hc ctx) args))]
    (if (zero? (:exit done))
      (:out done)
      (let [e (text/trim-whitespace (:err done))
            o (text/trim-whitespace (:out done))]
        (spec/die (str "hc " (first args) " failed: " (if (not-empty e) e o)))))))

(defn terminal [ctx ref]
  (let [done (spec/run ctx [(:hc ctx) "get" (str ref) "--json"])]
    (if (zero? (:exit done))
      (state/parse-json! (:out done))
      nil)))

(defn me [ctx]
  (let [own (get (:env ctx) "HC_TERMINAL_ID")]
    (if (value/present own)
      own
      (spec/die "not inside a Herdr terminal"))))

(defn delegated-tasks
  ([ctx own-only] (delegated-tasks ctx own-only false))
  ([ctx own-only include-all]
   (let [own (if own-only (me ctx) (get (:env ctx) "HC_TERMINAL_ID"))
         args (if include-all
                ["ls" "--all" "--json" "--label" "ask=1"]
                ["ls" "--json" "--label" "ask=1"])
         listed (state/parse-json! (apply hc ctx args))
         found (->> (get listed "terminals" [])
                    (filter #(not (str/includes? (str (get % "address")) "/")))
                    (map #(terminal ctx (get % "address")))
                    (remove nil?))]
     (vec (filter (fn [t]
                    (or (not (value/present own))
                        (= (get t "parent") own)))
                  found)))))

(defn children [ctx]
  (delegated-tasks ctx true false))

(defn read-history [ctx]
  ;; The ask journal also recognizes Unicode line separators.
  (into [] (comp (keep state/parse-json) (filter map?))
        (text/split-lines-or-empty (fs/slurp (state/history-path (:env ctx))))))

(defn print-ungraded [ctx prefix]
  (let [ungraded (ungraded-recent ctx)]
    (when (seq ungraded)
      (println (str prefix "ungraded (" (count ungraded) "): "
                    (str/join ", " (take 5 ungraded))
                    " — run `ask --grade <name> pass|partial|fail`")))))

(defn- partition-colon [s]
  (let [[agent model] (str/split s #":" 2)]
    [agent (or model "")]))

(defn- env-string [env key default]
  (if (contains? env key) (get env key) default))

(defn- warn! [message]
  (binding [*out* *err*]
    (println message)
    (flush)))

(defn- quota* [ctx]
  (let [done (spec/run ctx [(str (fs/path (:bin-dir ctx) "agent-quota"))])
        out (or (:out done) "")
        rows (reduce
              (fn [m line]
                (let [parts (text/split-whitespace line)]
                  (if (> (count parts) 2)
                    (assoc m (first parts) (second parts))
                    m)))
              {}
              (text/split-lines-or-empty out))
        forced (boolean (re-find #"(?m)^economy: ON \(forced\)" out))]
    [rows forced]))

(defn- classify [ctx task roles]
  (let [dir (try (fs/create-temp-dir {:prefix "ask-"}) (catch Exception _ nil))]
    (if-not dir
      (do (binding [*out* *err*]
            (println "ask: judge unavailable; using role 'implement'") (flush))
          "implement")
      (try
        (doseq [[name role] roles]
          (fs/spit (fs/path dir (str name ".txt")) (str (get role "when" ""))))
        (let [result
              (try
                (let [done (spec/run ctx ["omp" "find" (text/slice-code-points (str task) 0 2000)
                                          (str dir) "--json" "--quiet"]
                                     {:timeout 20})
                      root (state/parse-json! (:out done))
                      ranking (get root "ranking")]
                  (if (= "judge" (get ranking "ranker"))
                    (spec/path-stem (first (get ranking "read")))
                    ::fallback))
                (catch Exception _ ::fallback))]
          (if (= result ::fallback)
            (do (binding [*out* *err*]
                  (println "ask: judge unavailable; using role 'implement'") (flush))
                "implement")
            result))
        (finally
          (try (fs/delete-tree dir) (catch Exception _ nil)))))))

(defn- route-task [ctx target args spec roles]
  (let [auto? (= target "auto")
        routed (cond auto? "auto" (contains? roles target) "role" :else "explicit")
        target (if auto?
                 (classify ctx (if spec (get spec "goal") (str/join " " args)) roles)
                 target)
        upgrade? (and (#{"quick" "local"} target) spec
                      (or (> (count (get spec "files" [])) 1)
                          (> (text/code-point-count (get spec "goal" "")) 400)))
        chosen (if upgrade? "implement" target)]
    (when upgrade?
      (warn! (str "ask: spec too big for '" target "' (>1 file or long goal); using 'implement'")))
    (when (and spec (not (seq (get spec "files"))) (#{"implement" "hard" "local"} chosen))
      (warn! (str "ask: warning: read-only spec (no files[]) sent to '"
                  chosen "'; consider 'review' or 'review-deep'")))
    [chosen (if upgrade? (str routed "+upgraded") routed)]))

(defn- spawn-parent [ctx]
  (let [own (me ctx)]
    (when (or (= "1" (get-in (terminal ctx own) ["labels" "ask"]))
              (value/present (get-in ctx [:env "ASK_PARENT"])))
      (spec/die "delegated children cannot start agents"))
    (let [live (children ctx)]
      (when (>= (count live) max-children)
        (spec/die (str "already " (count live) " children ("
                       (str/join ", " (map #(get % "name") live))
                       "); ask --done one first"))))
    own))

(defn- child-task [text agent review-of sudo]
  (cond-> text
    (= agent "agy")
    (str "\nWhen finished, run `ask --reply '<short report>'` with BypassSandbox: true "
         "(hc socket is outside the sandbox).")

    (value/present review-of)
    (str "\nYou are grading the work of '" review-of "'. Start your report with one line "
         "`VERDICT pass|partial|fail <reason>` (pass: meets the goal, no defects; "
         "partial: usable but needs fixes; fail: wrong or unusable).")

    (value/present sudo)
    (str "\nElevation is expected (" sudo "): batch it into one `privileged-request run` call.")))

(defn- child-context [ctx root own name run-id spec-path spec review-of]
  (let [base (:cwd ctx)
        files (get spec "files" [])
        has-files? (seq files)
        autoallow (if (and spec has-files?) (get spec "autoallow" true) true)]
    (cond-> (state/omap "ASK_PARENT" own
                        "ASK_WORKSPACE" root
                        "ASK_BASE" base
                        "ASK_READONLY" (if (and spec (not has-files?)) "1" "0")
                        "ASK_SPEC_FILES" (str/join "\n" files)
                        "ASK_SPEC_NAME" (if spec (spec/path-stem spec-path) "")
                        "ASK_WORKER_NAME" name
                        "ASK_AUTOALLOW" (if (true? autoallow) "1" "0")
                        "ASK_OUT_OF_SCOPE" (if spec (get spec "out_of_scope" "deny") "prompt")
                        "ASK_ACCEPT" (state/json-string (get spec "accept" []))
                        "ASK_NAME" name
                        "ASK_RUN_ID" run-id
                        "ASK_REVIEWS" review-of)
      spec (assoc "ASK_BASELINE" (state/json-string (verify/scope-snapshot ctx root base files))))))

(defn- insert-at-1 [argv & items]
  (vec (concat [(first argv)] items (rest argv))))

(defn- apply-role-profile [ctx argv role-cfg]
  (let [{:strs [disable skills only_mcp]} role-cfg
        argv (if (seq disable)
               (let [made (spec/run ctx (into [(str (fs/path (:bin-dir ctx) "agent-ext")) "overlay"] disable))]
                 (when-not (zero? (:exit made))
                   (spec/die (str "cannot build the role profile: " (text/trim-whitespace (:err made)))))
                 (insert-at-1 argv "--config" (text/trim-whitespace (:out made))))
               argv)]
    (cond-> argv
      (value/present skills) (insert-at-1 (str "--skills=" skills))
      (value/present only_mcp) (insert-at-1 (str "--only-mcp=" only_mcp)))))

(defn- child-argv [ctx agent model effort task role-cfg sandbox sudo ask-ctx]
  (let [argv (agent-argv ctx agent model effort task)
        argv (if (= agent "omp") (apply-role-profile ctx argv role-cfg) argv)
        linux? (= (:platform ctx) "linux")
        sandbox? (and sandbox (not= agent "agy") (not (value/present sudo))
                      linux? (some? ((:which-fn ctx) "bwrap")))]
    (if sandbox?
      (into (cond-> [(str (fs/path (:bin-dir ctx) "agent-sandbox"))
                     "--workspace" (get ask-ctx "ASK_WORKSPACE")]
              (= "1" (get ask-ctx "ASK_READONLY")) (conj "--readonly")
              true (conj "--"))
            argv)
      (let [sp ((:which-fn ctx) "setpriv")
            argv (if (and (not (value/present sudo)) linux? (some? sp))
                   (into [sp "--no-new-privs"] argv)
                   argv)]
        (warn! "ask: this child runs WITHOUT a sandbox")
        argv))))

(defn- confirm-agy-trust [ctx name]
  (loop [i 0]
    (when (< i 50)
      (let [screen (:out (spec/run ctx [(:hc ctx) "read" name]))]
        (if (and (str/includes? screen "Do you trust the contents of this project?")
                 (str/includes? screen "> Yes, I trust this folder"))
          (spec/run ctx [(:hc ctx) "send" "--force" name ""])
          (do ((:sleep-fn ctx) 0.2)
              (recur (inc i))))))))

(defn- launch-child! [ctx name own keep labels child-env argv]
  (let [command (into [(:hc ctx) "run" "--bg" (if keep "--keep" "--rm")
                       "--name" name "--parent" own "--cwd" (:cwd ctx)]
                      (concat (mapcat (fn [[k v]] (when (value/present v) ["--label" (str k "=" v)])) labels)
                              ["--" "env"] child-env argv))
        done (spec/run ctx command)]
    (when-not (zero? (:exit done))
      (spec/die (str "could not start child: " (text/trim-whitespace (:err done)))))
    (when (= "agy" (get labels "agent"))
      (confirm-agy-trust ctx name))
    (when (and (some? ((:which-fn ctx) "herdr-app"))
               (zero? (:exit (spec/run ctx ["herdr-app" "status"]))))
      (let [child (terminal ctx name)]
        (when (map? child)
          (spec/run ctx ["herdr-app" "do" "terminal.keep" "--terminal"
                         (get child "address") "--place" "tab"]))))))

(defn- record-start! [ctx name own labels project routed spec text]
  (let [{:strs [role agent model effort project_id run_id worktree task]} labels
        pool (quota/quota-row agent model)
        quota (quota/quota-snapshot ctx pool)]
    (apply spec/log ctx "start" name (str agent ":" model "\n\n" text)
           "role" role "model" (str agent ":" model)
           "pool" pool "routed" routed "effort" effort "run_id" run_id
           "project_id" project_id "project" project "worktree" worktree
           "cwd" (state/resolve-path* (:cwd ctx)) "parent" own "task" task
           "spec_files" (count (get spec "files" [])) "files" (get spec "files" []) "accept_n" (count (get spec "accept" []))
           "quota_age_s" (quota/quota-age ctx)
           (when (seq quota) ["quota" quota]))))

(defn- env-argv-strings [env ask-context]
  (let [skip-re #"^(?:HC_|HERDR_|ASK_|TERM|TMUX|ZELLIJ|KITTY_|ANTIGRAVITY_|SHLVL$|PWD$|OLDPWD$|_$)|TOKEN|SECRET|PASSWORD|API_KEY"
        inherited (for [[k v] env
                        :when (not (re-find skip-re (str k)))]
                    (str k "=" v))
        extra (for [[k v] ask-context]
                (str k "=" v))]
    (vec (concat inherited extra))))

(defn- ungraded-recent [ctx]
  (try
    (let [cutoff (- ((:now-fn ctx)) (* 24 3600.0))
          [reported graded]
          (reduce (fn [[reported graded :as acc] {:strs [event name at] :or {at 0}}]
                    (cond
                      (not (value/present name)) acc
                      (and (= event "report") (number? at) (>= at cutoff))
                      [(conj reported name) graded]
                      (= event "grade") [reported (conj graded name)]
                      :else acc))
                  [#{} #{}] (read-history ctx))]
      (vec (sort (remove graded reported))))
    (catch IOException _ [])))
