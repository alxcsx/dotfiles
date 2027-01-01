(ns ai.agents.spawn
  "Child agent routing, argv construction and launch."
  (:require [ai.agents.change :as change]
            [ai.agents.config-version :as config-version]
            [ai.agents.context :as context]
            [ai.agents.cooldown :as cooldown]
            [ai.agents.disabled :as disabled]
            [ai.agents.grade :as grade]
            [ai.agents.kit :as kit]
            [ai.agents.models :as models]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.quota :as quota]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [ai.agents.verify :as verify]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io IOException]))

(declare start-watcher! launch! record-launch! pick agent-argv partition-colon role-pin env-string quota* route-task spawn-parent
         child-task child-context warn! env-argv-strings child-argv launch-child!
         record-start! parent-session print-ungraded ungraded-recent local-model? sandbox-level require-local!)

(def ^:private max-children 3)
(def ^:private max-respawns 3)
(def ^:private launch-days 7)
;; Roles that promise to stay on this machine: llama.cpp models only, never picked by auto.
(def ^:private private-roles #{"local" "read"})
;; Reviews, lookups and small local models get a kit only when asked for one.
(def ^:private kitless-roles #{"review" "review-deep" "explore" "quick" "local" "read"})
(def ^:private blocked-models ["beam-free" "mimo-v2.6-flash" "glm-5.3-flash"])

(defn spawn
  ([ctx target args effort sudo keep sandbox review-of]
   (spawn ctx target args effort sudo keep sandbox review-of ""))
  ([ctx target args effort sudo keep sandbox review-of kit-flag]
   (launch! ctx (spawn-parent ctx)
            (cond-> (state/omap "target" target "args" (vec args) "effort" effort "sudo" sudo "keep" keep
                                "sandbox" sandbox "review_of" review-of "cwd" (str (:cwd ctx)) "attempt" 0
                                "limits" (select-keys (:env ctx) ["ASK_MAX_TIME" "ASK_MAX_COST" "ASK_CHECKIN_MINUTES"]))
              (value/present kit-flag) (assoc "kit" (kit/parse-kit-names kit-flag))))
   (print-ungraded ctx "ask: ")
   0))

(defn respawn
  "Start a child's recorded launch again under the same parent, on the next usable
  model. Returns [name agent:model]; dies when there is none."
  [ctx parent {:strs [attempt limits cwd] :as launch}]
  (when (>= attempt max-respawns)
    (spec/die (str "already restarted " attempt " times")))
  (let [own-env (into {} (remove (fn [[k _]] (str/starts-with? (str k) "ASK_"))) (:env ctx))]
    (launch! (assoc ctx :cwd cwd :env (merge own-env limits {"HC_TERMINAL_ID" parent}))
             parent
             (assoc launch "attempt" (inc attempt)))))

(defn- launch!
  "Pick a model, start the child and journal it. Returns [name agent:model]."
  [ctx own {:strs [target args effort sudo keep sandbox review_of attempt] :as request}]
  (let [spec-path (when (and (= "--spec" (first args)) (= 2 (count args))) (not-empty (second args)))
        spec (when spec-path (spec/load-spec ctx spec-path))
        roles (spec/roles-data ctx)
        [rows forced expiring] (quota* ctx)
        local-only? (or (true? (get request "local_only")) (private/on? (:env ctx) own))
        [target routed] (route-task ctx target args spec roles local-only?)
        _ (when local-only? (require-local! roles target))
        routed (if (pos? attempt) "respawn" routed)
        role-name (or (first (role-pin roles target)) target)
        role-cfg (get roles role-name)
        [kits kit-by] (kit/choose-kits ctx {:flag (get request "kit") :spec (get spec "kit") :role (get role-cfg "kit")
                                            :files (get spec "files")
                                            :auto? (and (not (contains? kitless-roles role-name)) (not (value/present review_of)))})
        ;; A respawn passes the first launch's kits, and keeps who chose them.
        kit-by (get request "kit_by" kit-by)
        [role agent model] (pick ctx target rows (if forced #{} expiring) kits)
        _ (when (and local-only? (not (local-model? agent model)))
            (spec/die (str "local-only is on: " agent ":" model " is not a llama.cpp model")))
        effort (if (and spec (not (value/present effort))) (get spec "effort" "") effort)
        effort (if (value/present effort)
                 effort
                 (if (or forced (= "low" (get rows (quota/quota-row agent model))))
                   (models/economy-effort agent model)
                   (get role-cfg "effort" "")))
        sudo (if (and spec (not (value/present sudo)))
               (or (value/present (get spec "sudo_reason"))
                   (when (true? (get spec "needs_sudo")) "declared in spec"))
               sudo)
        _ (when (and local-only? (value/present sudo))
            (spec/die "local-only is on: elevation requests are refused"))
        sandbox (sandbox-level ctx agent model sudo
                               (if local-only? ["offline"] [sandbox (get spec "sandbox") (get role-cfg "sandbox")]))
        kit-bundle (when (seq kits) (kit/resolve-kit-bundle ctx kits))
        kit-additions (when (seq kits) (kit/launch-additions ctx agent kit-bundle))
        root (spec/project-root ctx)
        diff-base (if (contains? request "diff_base")
                    (get request "diff_base")
                    (change/snapshot ctx root))
        run-id ((:token-hex ctx) 16)
        project (fs/file-name root)
        slug (-> (str/lower-case (str role "-" project))
                 (str/replace #"[^a-z0-9-]+" "-")
                 (text/slice-code-points 0 23)
                 (str/replace #"^-+|-+$" ""))
        name (str slug "-" ((:token-hex ctx) 4))
        text (if spec (spec/spec-task spec) (str/join " " args))
        ;; The label and the journal are read by cloud agents; a local-only task is in neither.
        summary (if local-only?
                  ""
                  (text/slice-code-points (str/join " " (text/split-whitespace (if spec (get spec "goal") text))) 0 120))
        task (cond-> (child-task text review_of sudo (:task kit-additions))
               (pos? attempt)
               (str "\nAnother agent began this task and stopped on a model error. Check "
                    "`git status` and `git diff` for its partial work and continue from there."))]
    (when (value/present sudo)
      (warn! (str "ask: SUDO NOTICE: this task may request elevation (" sudo ")")))
    (doseq [missing (:missing kit-bundle)]
      (warn! (str "ask: warning: kit skill '" missing "' is missing (run `agent-kit sync`)")))
    (let [ask-ctx (cond-> (merge (child-context ctx root own name run-id spec-path spec review_of)
                                 (:env kit-additions))
                    (get role-cfg "readonly") (assoc "ASK_READONLY" "1")
                    ;; No permission request may carry text to the parent.
                    local-only? (assoc private/env-var "1" "ASK_OUT_OF_SCOPE" "deny" "ASK_AUTOALLOW" "1"))
          child-env (env-argv-strings (:env ctx) ask-ctx)
          argv (child-argv ctx agent model effort task role-cfg sandbox sudo ask-ctx (:argv kit-additions))
          project-id (spec/project-key ctx)
          labels (cond-> (state/omap "ask" "1" "role" role "agent" agent "model" model "effort" effort
                                     "project" project-id "project_id" project-id "run_id" run-id
                                     "worktree" (state/resolve-path* root) "task" summary
                                     "keep" (if keep "1" "0") "where" (str project " / " role)
                                     "kit" (str/join "," kits))
                   local-only? (assoc private/label "1"))
          recorded (cond-> (assoc request "target" target)
                     (seq kits) (assoc "kit" kits "kit_by" kit-by)
                     (some? diff-base) (assoc "diff_base" diff-base)
                     local-only? (assoc "local_only" true))]
      ;; Before the launch: the child may fail at once.
      (record-launch! ctx run-id recorded)
      (launch-child! ctx name own keep labels child-env argv (some? (seq (get spec "accept"))) (boolean (seq kits)))
      (record-start! ctx name own labels project routed spec text kits kit-by)
      (println (str "started " name " (" agent (if (value/present model) (str ":" model) "") "), sandbox " sandbox
                    (when (seq kits) (str ", kit " (str/join "," kits) " (" kit-by ")")) "; "
                    "its reply arrives as REPORT(" name ")"))
      [name (str agent ":" model)])))

(defn pick
  "Resolve a role, role:model or agent[:model] to [role agent model]. The free copy of a paid
  model goes first; models that failed lately are skipped, with their whole pool when
  it was out of quota. Pools in `expiring` reset soon with quota to spare: they go
  before all, starting with the role's stronger `expiring` models. A role's `kits`
  map adds candidates per kit, after `expiring` and before its `agents`. role:model
  keeps the role's settings but runs only that model."
  [ctx target rows & [expiring kits]]
  (let [roles (spec/roles-data ctx)
        [pinned-role pinned-id] (role-pin roles target)
        off (disabled/entries (:bin-dir ctx))
        cooling (cooldown/active ctx)
        cooling-entry (partial cooldown/entry-for cooling)
        cooling? (comp some? cooling-entry)
        ready? (fn [[agent model]]
                 (and (some? ((:which-fn ctx) agent))
                      (not (disabled/disabled? off agent model))
                      (not (cooling? agent model))))
        catalog (delay (models/catalog (:env ctx)))
        free-twin (fn [model]
                    (when (str/starts-with? model "opencode-go/")
                      (when-let [twin (models/free-twin @catalog model)] ["opencode" twin])))]
    (cond
      pinned-role
      (do
        (when (and (private-roles pinned-role) (not (apply local-model? (partition-colon pinned-id))))
          (spec/die (str "role '" pinned-role "' only runs this machine's models, not '" pinned-id "'")))
        (into [pinned-role] (rest (pick ctx pinned-id rows))))

      (contains? roles target)
      (let [pool (fn [[agent model]] (quota/quota-row agent model))
            usable? (fn [[agent model :as candidate]]
                      (and (ready? candidate) (not (models/unknown? ctx agent model))))
            kit-candidates (->> (kit/parse-kit-names kits)
                                (mapcat (fn [k]
                                          (let [v (get-in roles [target "kits" k])]
                                            (cond (sequential? v) v (string? v) [v] :else []))))
                                (filter string?))
            candidates (for [id (concat kit-candidates (get-in roles [target "agents"]))
                             :let [[agent model :as listed] (partition-colon id)]
                             :when (or (not (private-roles target)) (local-model? agent model))
                             :let [twin (free-twin model)]
                             candidate (if twin [twin listed] [listed])]
                         [candidate (or (= candidate twin) (str/ends-with? model "-free"))])]
        (or
         (some (fn [candidate]
                 (when (and (contains? (set expiring) (pool candidate)) (usable? candidate))
                   (into [target] candidate)))
               (concat (map partition-colon (get-in roles [target "expiring"]))
                       (map first candidates)))
         (some
          (fn [wanted]
            (some
             (fn [[candidate free]]
               (when (and (or free (some #{(get rows (pool candidate) "unknown")} wanted))
                          (usable? candidate))
                 (into [target] candidate)))
             candidates))
          [["ok" "low"] ["unknown"]])
         (spec/die (str "no candidate for role '" target "' has quota (see agent-quota)"
                        (when (seq cooling)
                          (str "; cooling down: " (str/join ", " (map cooldown/describe (vals cooling)))))))))
      :else
      (let [target (if (= target "agy") "agy:hydrogen" target)
            [agent model] (partition-colon target)
            usable? (fn [m] (and (not (disabled/disabled? off "omp" m))
                                 (not (cooling? "omp" m))
                                 (not= "out" (get rows (quota/quota-row "omp" m)))))
            twin (free-twin model)
            model (if (= target "omp") (disabled/omp-default (:bin-dir ctx) usable?) model)]
        (when-not (some #(= agent %) disabled/agents)
          (spec/die (str "unknown role or agent '" target "' (roles: "
                         (str/join ", " (keys roles))
                         "; agents: " (str/join ", " disabled/agents) ")")))
        (when (disabled/disabled? off agent model)
          (spec/die (str "'" target "' is disabled (see ask --disabled; ask --enable <id>)")))
        (if (and twin (ready? twin))
          (into ["opencode"] twin)
          (do
            (when-let [entry (cooling-entry agent model)]
              (spec/die (str "cooling down after an error: " (cooldown/describe entry)
                             "; use a role to pick another, or ask --enable " (get entry "id"))))
            (when (models/unknown? ctx agent model)
              (spec/die (str "'" agent "' does not offer the model '" model "' ("
                             (if (local-model? agent model)
                               (str "this machine has: " (str/join ", " (models/local-aliases ctx)))
                               (str "see `" agent " models`"))
                             ")")))
            (when (and (= (get rows (quota/quota-row agent model)) "out")
                       (not (str/ends-with? model "-free")))
              (spec/die (str "'" target "' is out of quota (see agent-quota); use a role to pick another")))
            [agent agent model]))))))

(defn agent-argv [ctx agent model effort task]
  (let [model (or model "")
        effort (or effort "")
        env (:env ctx)]
    (when (some #(str/includes? model %) blocked-models)
      (spec/die (str "model '" model "' is blocked (broken tool calling)")))
    (let [exe ((:which-fn ctx) agent)]
      (when-not (some? exe)
        (spec/die (str "'" agent "' is not installed")))
      (let [model (models/model-id agent model effort)
            argv (cond-> [exe]
                   (value/present model) (into ["--model" model])
                   (and (value/present effort) (not= agent "opencode"))
                   (into [(if (= agent "omp") "--thinking" "--effort") effort])
                   (= agent "omp")
                   (into (cond-> []
                           ;; Opt-in: omp aborts at this limit without reporting. Check-ins replace it.
                           (value/present (env-string env "ASK_MAX_TIME" ""))
                           (into ["--max-time" (env-string env "ASK_MAX_TIME" "")])
                           (value/present (env-string env "ASK_MAX_COST" ""))
                           (into ["--max-cost" (env-string env "ASK_MAX_COST" "")]))))]
        (cond
          (= agent "agy") (conj argv "-i" task)
          (= agent "opencode") (conj (models/opencode-argv exe model) "--prompt" task)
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
                    " — run " grade/hint)))))

(defn- partition-colon [s]
  (let [[agent model] (str/split s #":" 2)]
    [agent (or model "")]))

(defn- role-pin
  "[role agent:model] of a role:model target, else nil. The model may be agent:model, an
  omp provider/model, or the bare name of a llama.cpp alias."
  [roles target]
  (let [[role model] (partition-colon target)]
    (when (and (contains? roles role) (value/present model))
      [role (cond
              (some #{(first (partition-colon model))} disabled/agents) model
              (str/includes? model "/") (str "omp:" model)
              :else (str "omp:llamacpp/" model))])))

(defn- env-string [env key default]
  (if (contains? env key) (get env key) default))

(defn- warn! [message]
  (binding [*out* *err*]
    (println message)
    (flush)))

(defn- quota*
  "[pool -> state, economy forced on?, pools to use up before they reset]."
  [ctx]
  (let [done (spec/run ctx [(str (fs/path (:bin-dir ctx) "agent-quota"))])
        out (or (:out done) "")
        lines (filter #(> (count %) 2) (map text/split-whitespace (text/split-lines-or-empty out)))
        rows (into {} (map (fn [[pool state]] [pool state])) lines)
        expiring (set (for [[pool _ route] lines :when (= route "prefer-now")] pool))
        forced (boolean (re-find #"(?m)^economy: ON \(forced\)" out))]
    [rows forced expiring]))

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

(defn- require-local!
  "Local-only accepts the private roles, their pins and explicit llama.cpp models, and
  refuses the rest rather than remap it."
  [roles target]
  (let [pinned-role (first (role-pin roles target))
        allowed? (cond
                   pinned-role (private-roles pinned-role)
                   (contains? roles target) (private-roles target)
                   :else (apply local-model? (partition-colon target)))]
    (when-not allowed?
      (spec/die (str "local-only is on: '" target "' may leave this machine (use "
                     (str/join ", " (sort private-roles)) " or omp:llamacpp/<alias>; ask --local-only off)")))))

(defn- route-task [ctx target args spec roles local-only?]
  (let [auto? (= target "auto")
        routed (cond auto? "auto" (contains? roles target) "role" :else "explicit")
        target (cond
                 (and auto? local-only?) "local"
                 auto?
                 (classify ctx (if spec (get spec "goal") (str/join " " args))
                           ;; The judge is a cloud model, so private roles are only ever asked for by name.
                           (apply dissoc roles private-roles))
                 :else target)
        upgrade? (and (= "quick" target) spec (not local-only?)
                      (or (> (count (get spec "files" [])) 1)
                          (> (text/code-point-count (get spec "goal" "")) 400)))
        chosen (if upgrade? "implement" target)]
    (when upgrade?
      (warn! (str "ask: spec too big for '" target "' (>1 file or long goal); using 'implement'")))
    (when (and spec (not (seq (get spec "files"))) (#{"implement" "hard" "local"} chosen))
      (warn! (str "ask: warning: read-only spec (no files[]) sent to '"
                  chosen "'; consider 'explore' or 'review'")))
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

(defn- child-task
  ([text review-of sudo] (child-task text review-of sudo ""))
  ([text review-of sudo kit-task]
   (cond-> text
     (value/present review-of)
     (str "\nYou are grading the work of '" review-of "'. Start your report with one line " grade/review-format)

     (value/present sudo)
     (str "\nElevation is expected (" sudo "): batch it into one `privileged-request run` call.")

     (not (empty? kit-task))
     (str kit-task))))

(defn- child-context
  [ctx root own name run-id spec-path spec review-of]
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
                        "ASK_CHECKIN_MINUTES" (env-string (:env ctx) "ASK_CHECKIN_MINUTES" "25")
                        "ASK_REVIEWS" review-of)
      spec (assoc "ASK_BASELINE" (state/json-string (verify/scope-snapshot ctx root base files))))))

(defn- insert-at-1 [argv & items]
  (vec (concat [(first argv)] items (rest argv))))

(defn- apply-role-profile [ctx argv role-cfg]
  (let [{:strs [disable only_mcp context tools rules]} role-cfg
        argv (if (seq disable)
               (let [made (spec/run ctx (into [(str (fs/path (:bin-dir ctx) "agent-ext")) "overlay"] disable))]
                 (when-not (zero? (:exit made))
                   (spec/die (str "cannot build the role profile: " (text/trim-whitespace (:err made)))))
                 (insert-at-1 argv "--config" (text/trim-whitespace (:out made))))
               argv)]
    (cond-> argv
      (value/present only_mcp) (insert-at-1 (str "--only-mcp=" only_mcp))
      ;; A small context window has no room for project rules and every tool.
      (false? context) (insert-at-1 "--no-context-files")
      (seq tools) (insert-at-1 (str "--tools=" (str/join "," tools)))
      (value/present rules) (insert-at-1 (str "--append-system-prompt=" rules)))))

(defn- omp-overlay [ctx file]
  (str (fs/path (fs/parent (fs/absolutize (:bin-dir ctx))) "omp" file)))

(defn- local-model? [agent model]
  (and (= agent "omp") (str/starts-with? (models/model-id agent (or model "") "") "llamacpp/")))

(defn- sandbox-level
  "The first level named in `wanted` (flag, spec, role), else on. `on` drops to off where
  it cannot work; `offline` is a promise, so it stops the launch instead."
  [ctx agent model sudo wanted]
  (let [level (or (some value/present wanted) "on")
        blocker (cond
                  (= agent "agy") "agy cannot run in it"
                  (value/present sudo) "elevation needs to leave it"
                  (not= "linux" (:platform ctx)) "it needs Linux"
                  (nil? ((:which-fn ctx) "bwrap")) "bwrap is not installed")]
    (when-not (some #{level} spec/sandbox-levels)
      (spec/die (str "unknown sandbox '" level "' (use " (str/join ", " spec/sandbox-levels) ")")))
    (when (= level "offline")
      (when-let [why (or blocker
                         (when-not (local-model? agent model) "it only reaches omp's llamacpp models")
                         (when (nil? ((:which-fn ctx) "socat")) "socat is not installed"))]
        (spec/die (str "no offline sandbox for " agent ":" model ": " why))))
    (if blocker "off" level)))

(defn- child-argv
  [ctx agent model effort task role-cfg sandbox sudo ask-ctx kit-argv]
  (let [argv (agent-argv ctx agent model effort task)
        argv (if (= agent "omp")
               (let [argv (cond-> (insert-at-1 (apply-role-profile ctx argv role-cfg) "--config" (omp-overlay ctx "child.yml"))
                            (local-model? agent model)
                            (insert-at-1 "--offline" "--config" (omp-overlay ctx "local.yml"))
                            (= sandbox "offline")
                            (insert-at-1 "--config" (omp-overlay ctx "offline.yml")))]
                 (if (seq kit-argv)
                   (vec (concat [(first argv)] kit-argv (rest argv)))
                   argv))
               argv)
        linux? (= (:platform ctx) "linux")]
    (if (not= sandbox "off")
      (into (cond-> [(str (fs/path (:bin-dir ctx) "agent-sandbox"))
                     "--workspace" (get ask-ctx "ASK_WORKSPACE")]
              (= "1" (get ask-ctx "ASK_READONLY")) (conj "--readonly")
              (= sandbox "offline") (conj "--offline")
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

(defn- launch-child! [ctx name own keep labels child-env argv accept? kit?]
  (let [command (into [(:hc ctx) "run" "--bg" (if keep "--keep" "--rm")
                       "--name" name "--parent" own "--cwd" (:cwd ctx)]
                      (concat (mapcat (fn [[k v]] (when (value/present v) ["--label" (str k "=" v)])) labels)
                              ["--" "env"] child-env argv))
        done (spec/run ctx command)]
    (when-not (zero? (:exit done))
      (spec/die (str "could not start child: " (text/trim-whitespace (:err done)))))
    (start-watcher! ctx name (get labels "agent") accept? kit?)
    (when (= "agy" (get labels "agent"))
      (confirm-agy-trust ctx name))
    (when (and (some? ((:which-fn ctx) "herdr-app"))
               (zero? (:exit (spec/run ctx ["herdr-app" "status"]))))
      (let [child (terminal ctx name)]
        (when (map? child)
          (spec/run ctx ["herdr-app" "do" "terminal.keep" "--terminal"
                         (get child "address") "--place" "tab"]))))))

(defn- start-watcher!
  "A detached `ask --watch` tells the parent when the child stalls; see ai.agents.watch."
  ([ctx name agent accept?] (start-watcher! ctx name agent accept? false))
  ([ctx name agent accept? kit?]
   (let [env (:env ctx)
         ;; accept[] and kit checks run after the turn while the child looks idle.
         idle-s (+ 60
                   (if accept? (:check-seconds ctx) 0)
                   (if kit? (or (:kit-check-seconds ctx) kit/check-seconds) 0))
         ;; omp's extension sends its own check-ins, with the tool calls so far.
         checkin-m (if (= "omp" agent) "0" (env-string env "ASK_CHECKIN_MINUTES" "25"))]
     (try
       (proc/detach! {:cmd [(fs/path (:bin-dir ctx) "ask") "--watch" name idle-s checkin-m]
                      :env (into {} (remove (fn [[k _]] (str/starts-with? (str k) "ASK_"))) env)
                      :dir (spec/resolve-dir ctx (:cwd ctx))})
       (catch Exception e
         (warn! (str "ask: no watcher for " name " (" (ex-message e) "); a stall will go unnoticed")))))))

(defn- record-launch!
  "Keep what was asked, for respawn; launches older than a week are dropped."
  [ctx run-id request]
  (let [path (state/launch-path (:env ctx) run-id)
        oldest (- ((:now-fn ctx)) (* launch-days 86400))]
    (state/write-json! path request)
    (doseq [old (fs/glob (fs/parent path) "*.json")]
      (try
        (when (< (/ (fs/file-time->millis (fs/last-modified-time old)) 1000.0) oldest)
          (fs/delete-if-exists old))
        (catch IOException _ nil)))))

(defn- record-start! [ctx name own labels project routed spec text kits kit-by]
  (let [{:strs [role agent model effort project_id run_id worktree task]} labels
        pool (quota/quota-row agent model)
        quota (quota/quota-snapshot ctx pool)
        kit-versions (when (seq kits) (kit/kit-versions ctx kits))
        kit-skills (when (seq kits) (kit/skill-sizes ctx kits))
        config (config-version/snapshot ctx role agent)
        [session parent-model] (parent-session (:env ctx))]
    (apply spec/log ctx "start" name (str agent ":" model "\n\n" (when-not (= "1" (get labels private/label)) text))
           "role" role "model" (str agent ":" model)
           "pool" pool "routed" routed "effort" effort "run_id" run_id
           "project_id" project_id "project" project "worktree" worktree
           "cwd" (state/resolve-path* (:cwd ctx)) "parent" own "task" task
           "spec_files" (count (get spec "files" [])) "files" (get spec "files" []) "accept_n" (count (get spec "accept" []))
           "quota_age_s" (quota/quota-age ctx) "kit_by" kit-by
           (concat (when (seq kits) ["kit" (vec kits) "kit_version" kit-versions "kit_skills" kit-skills])
                   (when (seq quota) ["quota" quota])
                   (when config ["config" config])
                   (when session ["parent_session" session])
                   (when parent-model ["parent_model" parent-model])))))

(defn- parent-session
  "[session-id model] of the Claude session that starts a child, to judge orchestrator models."
  [env]
  (when-let [session (value/present (get env "CLAUDE_CODE_SESSION_ID"))]
    (let [home (or (value/present (get env "CLAUDE_CONFIG_DIR")) (str (fs/path (str (get env "HOME")) ".claude")))
          projects (fs/path home "projects")
          transcript (when (fs/directory? projects)
                       (first (fs/glob projects (str "*/" session ".jsonl"))))]
      [session (context/transcript-model (some-> transcript str))])))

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
