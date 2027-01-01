(ns ai.agents.ask
  "Delegate to a child agent in Herdr core (hc)."
  (:require [ai.agents.acceptance :as acceptance]
            [ai.agents.change :as change]
            [ai.agents.cooldown :as cooldown]
            [ai.agents.disabled :as disabled]
            [ai.agents.gate-io :as gate-io]
            [ai.agents.grade :as grade]
            [ai.agents.kit :as kit]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.quota :as quota]
            [ai.agents.spec :as spec]
            [ai.agents.spawn :as spawn]
            [ai.agents.state :as state]
            [ai.agents.text :as text :refer [code-point-count slice-code-points split-lines-or-empty trim-whitespace]]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [ai.agents.verify :as verify]
            [ai.agents.watch :as watch]
            [ai.agents.why :as why]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered])
  (:import [java.io IOException]
           [java.nio.charset StandardCharsets]
           [java.nio.file CopyOption FileAlreadyExistsException Files StandardCopyOption]
           [java.security SecureRandom]
           [java.util HexFormat]))

(declare options-after-role failure* watch-child
         drop-packet! respawn-failed! todo-progress print-disabled run-cli context require-cli-args dispatch-cli system-env
         reported-marker move-replace! close-later save-handoff-report refresh-quota
         latest-progress active-run reap-terminals unique-terminal record-gone! reap-idle!
         is-active-task mono-seconds random-hex linux-platform? own-terminal?
         local-only open-held)

(def ^:private report-chars 1200)
(def ^:private report-max-lines 15)

(def ^:private doc-text
  (str "Delegate to a child agent in Herdr core (hc).\n"
       "\n"
       "  ask [options] <role|agent[:model]> <task...>   start a named child for one task\n"
       "  ask [options] <role|agent[:model]> --spec <file.json>\n"
       "      <role:model> keeps the role's sandbox and limits but runs only that model, with no fallback:\n"
       "         ask read:local-general ..., ask review:agy:sonnet ...\n"
       "      --effort <level>   --sudo <reason>   --keep (stay open after reporting)\n"
       "      --kit <a,b>        attach kits from agents/kits.json (skills, brief, stop checks; see agent-kit);\n"
       "                         without it a spec's files[] choose them; `none` attaches nothing\n"
       "      --sandbox <level>  overrides the spec's `sandbox`, then the role's; Linux, not agy:\n"
       "         offline  as `on`, without network except this machine's llama.cpp (default for `local`, `read`)\n"
       "         on       writes only to the project, secrets hidden, network open (default)\n"
       "         off      no sandbox (also --no-sandbox, and what --sudo implies)\n"
       "  ask auto <task...>               let the judge model choose the role\n"
       "  ask --to <child> <text...>       follow up with one of your children\n"
       "  ask --local-only on|off|status   only llama.cpp children, offline; their reports are held from you\n"
       "                                   (also ASK_LOCAL_ONLY=1, which `off` cannot override)\n"
       "  ask --open <child>               print a held report, in your own terminal only\n"
       "  ask --reply <text...>            (child) report to your parent\n"
       "  ask --progress [n/m] <text...>   (child) record progress; omp and agy todo lists do it by themselves\n"
       "  ask --ls                         your live children and their latest progress\n"
       "  ask --wait [child]               wait until your children (or one child) stop working\n"
       "  ask --done <child>|--all         close children\n"
       "  ask --prune                      close done/idle children and remove finished terminals\n"
       "  ask --pending                    permission requests addressed to you\n"
       "  ask --allow|--deny <req-id> [reason...]\n"
       "  ask --verify <spec.json> [dir]   run the spec's accept[] commands\n"
       "  ask --for <child> review ...      a review child grades <child> (its report starts \"VERDICT <grade> <reason>\")\n"
       grade/help
       "  ask --why <child>                one run: grade, task, checks, cost, what was kept, likely cause\n"
       "  ask --stats [--detail] [--days N] reports, duration and accept[] results per model\n"
       "                                   (last 30 days; --days 0 for all, also with --milestones)\n"
       "  ask --stats --milestones [--days N] time, errors and pains per milestone kind; split of the work\n"
       "  ask --disable|--enable <id>      switch an agent, provider (copilot), provider/model or agent:model off or on\n"
       "  ask --disabled                   list what is switched off\n"
       "  ask --guide                      how to delegate: roles, specs, kits, grades, model ranking, local models\n"
       "  ask --sync                       regenerate omp's model roles from roles.json\n"
       "\n"
       "Roles are listed in agents/roles.json; the first candidate with quota wins.\n"
       "Pools that reset within a day with 30% or more left go first (route prefer-now).\n"
       "Children send CHECKIN(<child>) every 25 minutes of work and keep going\n"
       "(ASK_CHECKIN_MINUTES, 0 = never; ASK_MAX_TIME=<duration> adds a hard stop).\n"
       "A child whose model fails sends FAILED(<child>): quota and outage errors restart\n"
       "the task on the next model, and the failed one is skipped until its reset time\n"
       "(30 minutes if unknown; ask --disabled lists it, ask --enable <agent:model> clears it).\n"
       "A child that sits idle or ends without a report sends FAILED(<child>) as well: each\n"
       "has a watcher that reads its hc state, costs no tokens and ends with it.\n"
       "A child belongs to the terminal and git project that started it, ends with its\n"
       "parent, and is closed and removed once it has reported."))

(def ^:private ^HexFormat hex (HexFormat/of))

(def ^:private spawn-flags
  {"--effort" [:effort 1]
   "--sudo" [:sudo 1]
   "--for" [:review-of 2]
   "--keep" [:keep 0 true]
   "--sandbox" [:sandbox 1]
   "--no-sandbox" [:sandbox 0 "off"]
   "--kit" [:kit 1]})

(defn -main [& argv]
  (try
    (let [code (run-cli (vec argv) (context (system-env)))]
      (flush)
      (when-not (zero? code)
        (System/exit code)))
    (catch clojure.lang.ExceptionInfo e
      (if-let [code (::spec/exit (ex-data e))]
        (do
          (binding [*out* *err*]
            (println (str "ask: " (::spec/message (ex-data e))))
            (flush))
          (System/exit code))
        (throw e)))))

(defn run-cli [argv ctx]
  (loop [argv (vec argv)
         opts
         {:effort "" :sudo "" :keep false :sandbox "" :review-of "" :kit ""}]
    (require-cli-args argv 1)
    (let [flag (first argv)
          args (subvec argv 1)]
      (if (str/starts-with? flag "-")
        (if-let [[option minimum value] (get spawn-flags flag)]
          (do
            (require-cli-args args minimum)
            (if (zero? minimum)
              (recur args (assoc opts option value))
              (recur (subvec args 1) (assoc opts option (first args)))))
          (dispatch-cli ctx flag args))
        (let [[args {:keys [effort sudo keep sandbox review-of kit]}] (options-after-role args opts)]
          (require-cli-args args 1)
          (spawn/spawn ctx flag args effort sudo keep sandbox review-of kit))))))

(defn- options-after-role
  "[task args, opts] of the arguments after the role: options are also taken there,
  before the task and on both sides of --spec, and never become the task's text."
  [args opts]
  (loop [args (vec args) opts opts spec nil]
    (let [[flag value] args
          [option minimum fixed] (get spawn-flags flag)]
      (cond
        (and option (zero? minimum)) (recur (subvec args 1) (assoc opts option fixed) spec)
        option (do (require-cli-args args 2)
                   (recur (subvec args 2) (assoc opts option value) spec))
        (and (= "--spec" flag) (nil? spec)) (do (require-cli-args args 2)
                                                (recur (subvec args 2) opts value))
        (and flag (re-matches #"--[a-z][a-z-]*" flag)) (spec/die (str "unknown option after the role: " flag))
        (and spec flag) (spec/die (str "--spec takes no task text: " flag))
        :else [(if spec ["--spec" spec] args) opts]))))

(defn context
  "Build the explicit context map used by every public function."
  ([env] (context env {}))
  ([env opts]
   (let [bin (or (:bin-dir opts) (not-empty (get env "AGENT_BB_BIN_DIR")) (state/tool-bin-dir))
         cwd (or (:cwd opts) (System/getProperty "user.dir"))]
     (merge
      {:env env
       :bin-dir bin
       :hc (or (value/present (get env "AGENT_GATE_HC")) "hc")
       :cwd cwd
       :now-fn (fn [] (proc/now-seconds))
       :mono-fn (fn [] (mono-seconds))
       :sleep-fn (fn [seconds] (Thread/sleep (long (* seconds 1000))))
       :token-hex (fn [n] (random-hex n))
       :which-fn (fn [cmd] (proc/which-in env cmd))
       :tty-fn (fn [] (own-terminal? env))
       :platform (if (linux-platform?) "linux" "other")
       :check-seconds 90
       :kit-check-seconds kit/check-seconds
       :review-of ""}
      opts))))

(defn trusted-run-id
  ([ctx] (trusted-run-id ctx nil true))
  ([ctx labels] (trusted-run-id ctx labels true))
  ([ctx labels allow-env]
   (let [value (when (map? labels) (get labels "run_id"))]
     (if (state/valid-run-id? value)
       value
       (when allow-env
         (let [env-value (get (:env ctx) "ASK_RUN_ID")]
           (when (state/valid-run-id? env-value) env-value)))))))

(defn report
  "Send a child's result to the parent; returns an exit code."
  [ctx text]
  (let [env (:env ctx)
        outbox (get env "ASK_OUTBOX")]
    (if (value/present outbox)
      (let [t0 (spec/mono-now ctx)
            [accept-out acceptance] (verify/check-accept-result ctx)
            accept-s (when (value/present (get env "ASK_ACCEPT"))
                       (value/round (- (spec/mono-now ctx) t0) 1))
            stripped (trim-whitespace text)
            rid (trusted-run-id ctx nil true)
            kit-res (kit/finalize-report ctx rid stripped acceptance
                                         (str accept-out (if (empty? stripped) "finished" stripped)))]
        (if (:bounce kit-res)
          (do
            (println (:bounce kit-res))
            5)
          (let [text (:text kit-res)
                tokens (usage/from-env env)
                work (usage/work-from-env env)
                payload (cond-> (state/omap "text" text)
                          tokens (assoc "tokens" tokens)
                          (some? accept-s) (assoc "accept_s" accept-s)
                          (some? acceptance) (assoc "acceptance" acceptance)
                          (some? (:kit-checks kit-res)) (assoc "kit_checks" (:kit-checks kit-res))
                          (some? (:kit-bounces kit-res)) (assoc "kit_bounces" (:kit-bounces kit-res))
                          (some? (:kit-result kit-res)) (assoc "kit_result" (:kit-result kit-res))
                          (some? work) (assoc "work" work))
                token ((:token-hex ctx) 4)
                draft (str (fs/path (str outbox) (str ".report-" token)))
                final (str (fs/path (str outbox) (str "report-" token ".json")))]
            (fs/spit draft (state/json-string payload))
            (move-replace! draft final)
            0)))
      (let [own (spawn/me ctx)
            own-info (spawn/terminal ctx own)]
        (when (or (not (map? own-info))
                  (not= "1" (get-in own-info ["labels" "ask"]))
                  (not (value/present (get own-info "parent"))))
          (spec/die "this terminal is not a delegated child"))
        (let [name (or (value/present (get own-info "name"))
                       (get own-info "address"))
              marker (reported-marker ctx name)]
          (if (fs/exists? marker)
            (do
              (println (str "ask: " name " already reported; do not retry --reply"))
              (when (not= "1" (get-in own-info ["labels" "keep"]))
                (close-later ctx (get own-info "address")))
              0)
            (let [local? (private/child? env (get own-info "labels"))
                  raw-acceptance (get env "ASK_ACCEPTANCE")
                  acceptance (when (value/present raw-acceptance)
                               (acceptance/normalize (state/parse-json raw-acceptance)))
                  parse-float (fn [s]
                                (try (Double/parseDouble (str/trim s))
                                     (catch Exception _ nil)))
                  [accept-s accept-out acceptance]
                  ;; A local-only child's accept[] only ever runs inside its offline sandbox.
                  (if (or local? (some? acceptance))
                    (let [accept-s (when (value/present (get env "ASK_ACCEPT_S"))
                                     (parse-float (get env "ASK_ACCEPT_S")))]
                      [accept-s "" acceptance])
                    (let [t0 (spec/mono-now ctx)
                          [accept-out acceptance] (verify/check-accept-result ctx)
                          a-s (when (value/present (get env "ASK_ACCEPT"))
                                (value/round (- (spec/mono-now ctx) t0) 1))
                          a-s (if (some? a-s)
                                a-s
                                (when (value/present (get env "ASK_ACCEPT_S"))
                                  (parse-float (get env "ASK_ACCEPT_S"))))]
                      [a-s accept-out acceptance]))
                  labels (or (get own-info "labels") {})
                  rid (trusted-run-id ctx labels true)
                  stripped (trim-whitespace text)
                  body (verify/without-sibling-edits
                        ctx name (str accept-out (if (empty? stripped) "finished" stripped)))
                  ;; Nor do kit checks: only relayed results count.
                  kit-res (kit/finalize-report (cond-> ctx local? (assoc-in [:env "ASK_KIT_DONE"] "1"))
                                               rid stripped acceptance body)
                  work (usage/work-from-env env)]
              (if (:bounce kit-res)
                (do
                  (println (:bounce kit-res))
                  5)
                (let [text (:text kit-res)
                      found (re-find #"^CHECKS (\d+)/(\d+)" text)
                      checks-kvs (if found
                                   ["checks" [(parse-long (nth found 1))
                                              (parse-long (nth found 2))]]
                                   [])
                      lines (split-lines-or-empty text)
                      long? (or (> (code-point-count text) report-chars)
                                (> (count lines) report-max-lines))
                      saved1 (cond
                               local? (private/save! env name text)
                               long? (save-handoff-report ctx name text))
                      kit-header (re-find #"(?m)^KIT .+$" text)
                      raw-preview (when long?
                                    (slice-code-points (str/join "\n" (take 5 lines)) 0 300))
                      preview (when long?
                                (if (and (some? kit-header) (not (str/includes? raw-preview kit-header)))
                                  (str raw-preview "\n" kit-header)
                                  raw-preview))
                      message (cond
                                local? (private/held-message name text acceptance)
                                long? (str preview "… (full report: " saved1 ")")
                                :else text)
                      parent-info (spawn/terminal ctx (get own-info "parent"))
                      ;; Before sending, so no FAILED can follow the report.
                      _ (try
                          (fs/create-dirs (fs/parent marker))
                          (fs/spit marker (str (long ((:now-fn ctx)))))
                          (catch Exception _ nil))
                      delivered (if (some? parent-info)
                                  (zero? (:exit (spec/run ctx [(:hc ctx) "send"
                                                               (get own-info "parent")
                                                               (str "REPORT(" name "): " message)])))
                                  false)
                      saved (if-not delivered
                              (let [p (if local? saved1 (save-handoff-report ctx name text))]
                                (println (str "ask: parent unreachable; report saved to " p
                                              ". Do not retry; stop now."))
                                p)
                              saved1)
                      provider (quota/quota-row (or (get labels "agent") "")
                                                (or (get labels "model") ""))
                      _ (refresh-quota ctx)
                      scope-match (re-find #"(?m)^SCOPE: outside files\[\]: (.*)$" text)
                      scope-out (if scope-match
                                  (count (str/split (nth scope-match 1) #", " -1))
                                  (when (str/includes? text "SCOPE ok") 0))
                      snap (quota/quota-snapshot ctx provider)
                      extra (state/omap
                             "turns" (get own-info "turn")
                             "tokens" (usage/from-env env)
                             "accept_s" accept-s
                             "quota" (when (seq snap) snap)
                             "quota_age_s" (quota/quota-age ctx)
                             "pool" provider
                             "delivered" delivered
                             "report_path" saved
                             "scope_out" scope-out
                             "run_id" rid
                             "acceptance" (if local? (private/counts acceptance) acceptance)
                             "kit_checks" (:kit-checks kit-res)
                             "kit_bounces" (:kit-bounces kit-res)
                             "kit_result" (when-not local? (:kit-result kit-res))
                             "work" work
                             "change" (change/measure! ctx rid))
                      extra-kvs (mapcat (fn [[k v]] (when (some? v) [k v])) extra)
                      _ (apply spec/log ctx "report" name (if local? "" text) (concat checks-kvs extra-kvs))]
                  (when-let [reviewed (value/present (get env "ASK_REVIEWS"))]
                    ;; The reason after the verdict word is the child's own text.
                    (let [verdict (if local? (str (re-find #"(?mi)^VERDICT \w+" text)) text)]
                      (grade/record-verdict! ctx verdict reviewed name)))
                  (when (not= "1" (get-in own-info ["labels" "keep"]))
                    (close-later ctx (get own-info "address")))
                  (if delivered 0 3))))))))))

(defn checkin
  "Record a child's packet; the child keeps going. `text` is JSON:
  {note, done, total} is progress, journaled without waking the parent, and so
  is an agent's native todo list ({phases}, {steps} or {todos}, see todo-progress);
  {subagent} is a finished subagent of the child, journaled too;
  {minutes, note} asks the parent for guidance and quotes the last progress."
  [ctx text]
  (let [env (:env ctx)
        outbox (value/present (get env "ASK_OUTBOX"))]
    (if outbox
      (drop-packet! ctx outbox "checkin" text)
      (let [packet (state/parse-json! text)
            {:strs [minutes note done total subagent]} (merge packet (todo-progress packet))
            tokens (usage/normalize (get packet "tokens"))
            counts (mapcat (fn [k] (when (nat-int? (get packet k)) [k (get packet k)])) ["calls" "errors"])
            {:strs [name address parent labels]} (spawn/terminal ctx (spawn/me ctx))
            name (or (value/present name) address)
            local? (private/child? env labels)
            ;; Of a local-only child only numbers pass.
            short-text #(if local? "" (slice-code-points (str %) 0 80))
            note (if local? "" (slice-code-points (str/join " " (text/split-whitespace (str note))) 0 300))
            minutes (if (and local? (some? minutes)) (if (number? minutes) (long minutes) 0) minutes)
            rid (trusted-run-id ctx labels true)]
        (when-not (and (= "1" (get labels "ask")) (value/present parent))
          (spec/die "this terminal is not a delegated child"))
        (cond
          (map? subagent)
          (let [{:strs [id agent model seconds]} subagent]
            (apply spec/log ctx "subagent" name (short-text id) "run_id" rid
                   "agent" (short-text agent) "model" (short-text model)
                   (concat (when (nat-int? seconds) ["seconds" seconds]) counts))
            0)

          (nil? minutes)
          (let [{:strs [phase]} (todo-progress packet)]
            (apply spec/log ctx "progress" name note "run_id" rid
                   (concat (when (and (int? done) (int? total)) ["done" done "total" total])
                           ["source" (if (todo-progress packet) "todo" "manual")]
                           (when (value/present phase) ["phase" (short-text phase)])
                           (when tokens ["tokens" tokens])
                           counts))
            0)

          :else
          (let [progress (value/present (get (latest-progress ctx) name))]
            (spec/log ctx "checkin" name note "minutes" minutes "run_id" rid)
            (:exit (spec/run ctx [(:hc ctx) "send" parent
                                  (str "CHECKIN(" name "): still working after " minutes "m. "
                                       (when progress (str "Progress: " progress ". ")) note
                                       " — it continues unless you steer: ask --to " name
                                       " '<guidance>' | ask --done " name)]))))))))

(defn failure
  "Handle a child's model error, JSON {name, status, message, reset, retry_after, kind}:
  skip the model for a while and tell the parent. Quota and outage errors also restart
  the task on the next model and close this child. Returns 0 when this child is done, else 4."
  [ctx text]
  (if-let [outbox (value/present (get-in ctx [:env "ASK_OUTBOX"]))]
    (drop-packet! ctx outbox "failure" text)
    (let [{:strs [parent labels] :as child} (spawn/terminal ctx (spawn/me ctx))]
      (when-not (and (= "1" (get labels "ask")) (value/present parent))
        (spec/die "this terminal is not a delegated child"))
      (failure* ctx child (state/parse-json! text)))))

(defn- failure* [ctx {:strs [name address parent labels]} packet]
  (let [name (or (value/present name) address)
        model (str (get labels "agent") ":" (get labels "model"))
        kind (cooldown/kind packet)
        local? (private/child? (:env ctx) labels)
        said (str/join " " (text/split-whitespace (str (get packet "name") " " (get packet "message"))))
        message (if local? "" (slice-code-points said 0 300))
        until (cooldown/until ((:now-fn ctx)) packet)
        rid (trusted-run-id ctx labels true)
        marker (reported-marker ctx name)
        tell (fn [outcome]
               (spec/run ctx [(:hc ctx) "send" parent
                              (str "FAILED(" name "): " kind " error on " model
                                   (when-not local? (str ": " message)) " — " outcome)]))]
    (when (#{"quota" "outage" "login"} kind)
      (cooldown/record! ctx model kind until message))
      ;; First of all, so the watcher does not tell the parent again.
    (fs/create-dirs (fs/parent marker))
    (fs/spit (watch/told-path (:env ctx) name) kind)
    (if (fs/exists? marker)
      0
      (let [{:keys [started reason handled]} (when (#{"quota" "outage"} kind)
                                               (respawn-failed! ctx parent rid marker))]
        (cond
          handled 0
          started
          (let [[new-name new-model] started]
            (spec/log ctx "exit" name message "reason" "respawned" "kind" kind
                      "respawned_as" new-name "run_id" rid)
            (tell (str "restarted as " new-name " (" new-model "); nothing to do"))
            (close-later ctx address)
            0)
          :else
          (do
            (spec/log ctx "failure" name message "kind" kind "run_id" rid)
            (tell (str (when reason (if local? "not restarted. " (str "not restarted: " reason ". ")))
                       (when (= "login" kind) (str "Log in again, then ask --enable " model ". "))
                       (if (= "exited" kind)
                         "It is gone; start the task again if it is still needed."
                         (str "It is idle: ask --to " name " '<guidance>' | ask --done " name))))
            ;; Again: a hook may have kept the child busy all this while.
            (fs/spit (watch/told-path (:env ctx) name) kind)
            4))))))

(defn- watch-child
  "Body of the detached `ask --watch <child> <idle seconds> <check-in minutes>`."
  [ctx name idle-s checkin-m]
  (watch/run ctx
             {:name name :idle-s (parse-long idle-s) :checkin-m (or (parse-double checkin-m) 0)
              :marker (reported-marker ctx name)
              :fail! (fn [child packet] (failure* ctx child packet))
              :checkin! (fn [child packet]
                          (checkin (assoc-in ctx [:env "HC_TERMINAL_ID"] (get child "address"))
                                   (state/json-string packet)))}))

(defn todo-progress
  "Progress of a native todo list, or nil when the packet has none: omp sends
  {phases [{name tasks [{content status}]}]}, agy {steps [{title status}]},
  opencode {todos [{content status}]}. The note is the open step, else the last."
  [{:strs [phases steps todos]}]
  (let [items (if (sequential? phases)
                (for [phase phases, task (get phase "tasks")] (assoc task "phase" (get phase "name")))
                (or steps todos))
        done? #(contains? #{"done" "completed"} (get % "status"))
        items (when (sequential? items) (remove #(#{"abandoned" "cancelled"} (get % "status")) items))]
    (when (seq items)
      (let [open (or (first (filter #(= "in_progress" (get % "status")) items))
                     (first (remove done? items))
                     (last items))]
        {"note" (or (get open "content") (get open "title"))
         "phase" (get open "phase")
         "done" (count (filter done? items))
         "total" (count items)}))))

(defn progress-packet
  "Packet for `ask --progress [n/m] <text>`."
  [text]
  (let [[_ done total note] (re-matches #"(?s)\s*(\d{1,4})/(\d{1,4})(?:\s+(.*))?" text)]
    (state/json-string (if done
                         (state/omap "note" (or note "") "done" (parse-long done) "total" (parse-long total))
                         (state/omap "note" text)))))

(defn close-tasks
  "Close terminals, log done events, and print closed names."
  [ctx targets]
  (if (empty? targets)
    (println "no matching children")
    (doseq [t targets]
      (let [rid (trusted-run-id ctx (or (get t "labels") {}) false)
            turn (get t "turn")
            kvs (concat (when (some? turn) ["turns" turn])
                        (when rid ["run_id" rid]))]
        (apply spec/log ctx "done" (get t "name") "closed" kvs)
        (spawn/hc ctx "kill" (get t "address"))
        (println (str "closed " (get t "name"))))))
  0)

(defn reap-stale-runs
  "Close/log orphaned runs in history.jsonl whose hc terminal exited or went idle."
  [ctx]
  (let [events (try (spawn/read-history ctx) (catch Exception _ nil))
        active (reduce active-run (ordered/ordered-map) events)]
    (when-let [terminals (and (seq active) (reap-terminals ctx))]
      (let [now ((:now-fn ctx))]
        (doseq [[[name rid] entry] active
                :let [age (- now (get entry "at" now))
                      t (unique-terminal ctx (get terminals name) rid)]]
          (cond
            (nil? t) (when (>= age 300) (record-gone! ctx name rid entry))
            (not (is-active-task t)) (reap-idle! ctx name rid now (get t "address"))))))))

(defn prune-tasks
  "Close done/idle children and remove finished terminals."
  [ctx]
  (reap-stale-runs ctx)
  (let [own (get (:env ctx) "HC_TERMINAL_ID")
        live (spawn/delegated-tasks ctx (value/present own) false)
        done-live (filterv #(not (is-active-task %)) live)
        closed (atom 0)]
    (doseq [t done-live]
      (let [rid (trusted-run-id ctx (or (get t "labels") {}) false)
            turn (get t "turn")
            kvs (concat (when (some? turn) ["turns" turn])
                        (when rid ["run_id" rid]))]
        (apply spec/log ctx "done" (get t "name") "pruned" kvs)
        (spawn/hc ctx "kill" (get t "address"))
        (println (str "closed " (get t "name")))
        (swap! closed inc)))
    (let [live-addrs (set (map #(get % "address") live))]
      (doseq [t (spawn/delegated-tasks ctx (value/present own) true)]
        (when (and (not (contains? live-addrs (get t "address")))
                   (not (is-active-task t)))
          (when (zero? (:exit (spec/run ctx [(:hc ctx) "rm" (get t "address")])))
            (println (str "removed " (get t "name")))
            (swap! closed inc)))))
    (when (zero? @closed)
      (println "no done children"))
    0))

(defn decide
  "Atomically write a permission decision for a pending request."
  [ctx decision request reason]
  (let [env (:env ctx)
        dir (state/gate-requests-dir env)
        path (fs/path dir (str request ".req.json"))]
    (when (or (str/includes? request "/") (not (fs/regular-file? path)))
      (spec/die (str "no pending request '" request "'")))
    (let [req (state/parse-json! (fs/slurp path))
          owner (if (contains? req "parent") (get req "parent") "")
          own (get env "HC_TERMINAL_ID")]
      (when-not (or (nil? own) (= "" own) (= own owner))
        (spec/die (str "request '" request "' belongs to '" (state/value-text owner) "'")))
      (gate-io/write-decision! dir request decision reason)
      (gate-io/log-decision! env req decision reason)
      (println (str decision " " request (if (value/present reason) (str " (" reason ")") "")))
      0)))

(defn pending
  "Print pending permission requests addressed to this terminal."
  [ctx]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")
        requests (gate-io/pending-requests (state/gate-requests-dir env))
        found (atom false)]
    (doseq [r requests
            :when (not (and (value/present own) (not= (get r "parent") own)))]
      (reset! found true)
      (let [val (or (value/present (get r "command"))
                    (get r "path"))]
        (println (str (state/value-text (get r "id")) "\t[" (state/value-text (get r "tag")) "]\t"
                      (state/value-text (get r "worker")) " (" (state/value-text (get r "client")) " "
                      (state/value-text (get r "tool")) "): " (state/value-text val)))))
    (when-not @found (println "no pending permission requests"))
    0))

(defn- reported-marker [ctx name]
  (state/join-path (state/reported-dir (:env ctx))
                   (str/replace (str name) #"[^A-Za-z0-9._-]+" "_")))

(defn- drop-packet!
  "Leave a packet for the process outside the sandbox."
  [ctx outbox prefix text]
  (let [token ((:token-hex ctx) 4)
        draft (str (fs/path outbox (str "." prefix "-" token)))]
    (fs/spit draft text)
    (move-replace! draft (str (fs/path outbox (str prefix "-" token ".json"))))
    0))

(defn- respawn-failed!
  "Start a failed child's task again. The report marker is claimed first, so a child
  is replaced once and cannot report as well. Returns {:started [name model]}, {:reason why}
  or {:handled true} when another call claimed it."
  [ctx parent rid marker]
  (let [launch (when rid (state/read-json (state/launch-path (:env ctx) rid)))
        claimed (when launch
                  (fs/create-dirs (fs/parent marker))
                  (try (fs/create-file marker) (catch FileAlreadyExistsException _ nil)))]
    (cond
      (nil? launch) {:reason "its launch was not recorded"}
      (nil? claimed) {:handled true}
      :else
      (try
        {:started (spawn/respawn ctx parent launch)}
        (catch Exception e
          (fs/delete-if-exists marker)
          {:reason (or (::spec/message (ex-data e)) (ex-message e))})))))

(defn- move-replace! [from to]
  ;; fs/move interprets an existing directory as a destination container.
  (Files/move (fs/path from) (fs/path to)
              (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))

(defn- close-later [ctx address]
  (try
    (proc/detach! {:cmd [(:hc ctx) "kill" address] :delay 3
                   :env (:env ctx) :dir (spec/resolve-dir ctx (:cwd ctx))})
    (catch Exception _ nil)))

(defn- save-handoff-report [ctx name text]
  (let [root (spec/project-root ctx)
        dir (state/handoff-dir root)
        path (state/join-path dir (str name ".md"))]
    (fs/create-dirs dir)
    (when-not (fs/starts-with? (state/resolve-path* path) (state/resolve-path* root))
      (spec/die (str "refusing to write the report outside the project: " path)))
    (fs/spit path (str "# Report from " name "\n\n" text "\n"))
    path))

(defn- refresh-quota [ctx]
  (let [age (quota/quota-age ctx)]
    (when-not (and (some? age) (< age 20))
      (try
        (spec/run ctx [(str (fs/path (:bin-dir ctx) "agent-quota")) "--refresh"] {:timeout 60})
        (catch Exception _ nil)))))

(defn- task-state [t]
  (or (value/present (get-in t ["status" "state"]))
      (value/present (get t "state"))
      ""))

(defn- is-active-task [t]
  (contains? #{"working" "blocked" "running"} (task-state t)))

(defn- active-run [active {event "event" name "name" rid "run_id" :as entry}]
  (if (value/present name)
    (let [key [name (when (and (string? rid) (not-empty rid)) rid)]]
      (case event
        "start" (assoc active key entry)
        ("report" "done" "exit") (dissoc active key)
        active))
    active))

(defn- reap-terminals [ctx]
  (try
    (let [{:keys [exit out]} (spec/run ctx [(:hc ctx) "ls" "--all" "--json" "--label" "ask=1"] {:timeout 2})
          data (when (zero? exit) (state/parse-json! out))]
      (when (map? data)
        (group-by #(get % "name")
                  (filter #(and (map? %) (value/present (get % "name")))
                          (get data "terminals" [])))))
    (catch Exception _ nil)))

(defn- unique-terminal [ctx candidates rid]
  (let [matches? #(= rid (get-in % ["labels" "run_id"]))
        candidates (if rid
                     (or (seq (filterv matches? candidates))
                         (filterv #(matches? (spawn/terminal ctx (get % "address"))) candidates))
                     candidates)]
    (when (= 1 (count candidates)) (first candidates))))

(defn- record-gone! [ctx name rid entry]
  (let [pool (value/present (get entry "pool"))
        snap (when pool (quota/quota-snapshot ctx pool))]
    (apply spec/log ctx "exit" name "reaped (terminal gone)"
           (concat ["reason" "terminal_gone"]
                   (when pool ["pool" pool])
                   (when (seq snap) ["quota" snap])
                   (when rid ["run_id" rid])))))

(defn- reap-idle! [ctx name rid now address]
  (let [detail (spawn/terminal ctx address)
        since-ms (get detail "status_ms")]
    (when (and (map? detail)
               (not (true? (get detail "keep")))
               (not= "1" (get-in detail ["labels" "keep"]))
               (#{"idle" "done" "error"} (task-state detail))
               (number? since-ms)
               (>= (- now (/ (double since-ms) 1000.0)) 1800)
               (zero? (:exit (spec/run ctx [(:hc ctx) "kill" address]))))
      (let [turn (get detail "turn")]
        (apply spec/log ctx "done" name "auto-reaped"
               (concat ["reason" "auto_reaped"]
                       (when (some? turn) ["turns" turn])
                       (when rid ["run_id" rid])))))))

(defn- own-child [ctx ref]
  (or (some
       (fn [t]
         (when (contains? #{(get t "address") (get t "name")} ref)
           (when (not= (get-in t ["labels" "project"]) (spec/project-key ctx))
             (spec/die (str "'" ref "' works on another project; run ask from there")))
           t))
       (spawn/children ctx))
      (spec/die (str "'" ref "' is not one of your children (see ask --ls)"))))

(defn- exec-inherit [ctx path args]
  (:exit (proc/run-process {:cmd (mapv str (cons path args))
                            :dir (spec/resolve-dir ctx (:cwd ctx))
                            :env (into {} (map (fn [[k v]] [(str k) (str v)])) (:env ctx))
                            :inherit true}
                           nil)))

(defn- latest-progress
  "Child name -> its newest progress as text, `n/m note`."
  [ctx]
  (into {} (for [{:strs [event name text done total]} (try (spawn/read-history ctx) (catch IOException _ nil))
                 :when (= event "progress")]
             [name (str/trim (str (when total (str done "/" total " ")) text))])))

(defn- list-children [ctx]
  (doseq [:let [progress (latest-progress ctx)]
          t (spawn/children ctx)]
    (let [labels (get t "labels")]
      (println (str (state/value-text (get t "name")) "\t"
                    (state/value-text (get labels "agent")) ":" (state/value-text (get labels "model" ""))
                    "\tturn " (state/value-text (get t "turn"))
                    (when-let [p (get progress (get t "name"))] (str "\t" p))))))
  (spawn/print-ungraded ctx "")
  0)

(defn- wait-cli [ctx child]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")
        found (when child (own-child ctx child))
        waited (cond found [found] (value/present own) (spawn/children ctx))
        ;; hc's output can quote a child's screen.
        quiet? (or (private/on? env own) (some #(private/child? env (get % "labels")) waited))
        target (if found [(get found "address")] ["--children" "all"])
        {:keys [exit out err]} (spec/run ctx (into [(:hc ctx) "wait"] target))
        out (trim-whitespace out)]
    (when-not (zero? exit)
      (spec/die (if quiet? "hc wait failed" (or (not-empty (trim-whitespace err)) out))))
    (cond
      quiet? (println "stopped waiting; output withheld (local-only)")
      (not-empty out) (println out))
    0))

(defn- local-only
  "`ask --local-only on|off|status`, for the caller's own terminal."
  [ctx action]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")]
    (case action
      "on" (let [path (private/toggle-path env (spawn/me ctx))]
             (fs/create-dirs (fs/parent path))
             (fs/spit path "")
             (println "local-only on; children already running are not affected"))
      "off" (do (fs/delete-if-exists (private/toggle-path env (spawn/me ctx)))
                (when (private/env-on? env)
                  (spec/die "local-only stays on: ASK_LOCAL_ONLY=1 is set"))
                (println "local-only off"))
      "status" (println (str "local-only " (cond (private/env-on? env) "on (ASK_LOCAL_ONLY=1)"
                                                 (private/on? env own) "on"
                                                 :else "off")))
      (spec/die "usage: ask --local-only on|off|status" 2))
    0))

(defn- open-held
  "Print a held report to the user, never to a program that captures the output."
  [ctx child]
  (when-not ((:tty-fn ctx))
    (spec/die "ask --open prints only in your own terminal (stdin and stdout must be a terminal)"))
  (let [path (private/report-path (:env ctx) child)]
    (when-not (fs/regular-file? path)
      (spec/die (str "no held report for '" child "'")))
    (println (private/printable (slurp path)))
    0))

(defn- own-terminal? [env]
  (zero? (:exit (proc/run-process {:cmd ["sh" "-c" "test -t 0 && test -t 1"]
                                   :in :inherit :out :inherit :err :inherit :env env}
                                  nil))))

(defn- stats-cli [ctx args]
  (reap-stale-runs ctx)
  (change/record-fates! ctx)
  (let [filtered (remove #{"--detail"} args)
        args (if (some #{"--detail" "--milestones"} args) filtered (cons "--summary" filtered))]
    (exec-inherit ctx (str (fs/path (:bin-dir ctx) "agent-analytics")) args)))

(defn- print-disabled [entries]
  (println (if (seq entries) (str "disabled: " (str/join ", " entries)) "nothing disabled")))

(defn- require-cli-args [args minimum]
  (when (< (count args) minimum) (spec/die doc-text 2)))

(defn- dispatch-cli [ctx flag args]
  (let [[arg1] args]
    (case flag
      "--reply" (do (require-cli-args args 1) (report ctx (str/join " " args)))
      "--report" (report ctx (slurp *in*))
      "--checkin" (checkin ctx (slurp *in*))
      "--failure" (failure ctx (slurp *in*))
      "--progress" (do (require-cli-args args 1) (checkin ctx (progress-packet (str/join " " args))))
      "--local-only" (do (require-cli-args args 1) (local-only ctx arg1))
      "--open" (do (require-cli-args args 1) (open-held ctx arg1))
      "--to" (do (require-cli-args args 2)
                 (let [child (own-child ctx arg1)
                       message (str/join " " (next args))
                       env (:env ctx)]
                   (when (and (private/on? env (get env "HC_TERMINAL_ID"))
                              (not (private/child? {} (get child "labels"))))
                     (spec/die (str "local-only is on: '" arg1 "' is not a local-only child; nothing was sent")))
                   (spawn/hc ctx "send" (get child "address") message)
                   (grade/log-follow-up! ctx child message))
                 0)
      "--grade" (do (require-cli-args args 2) (grade/record! ctx arg1 (next args)))
      "--why" (do (require-cli-args args 1) (why/run ctx arg1))
      "--stats" (stats-cli ctx args)
      ("--disable" "--enable") (do (require-cli-args args 1)
                                   (when (= flag "--enable") (cooldown/clear! ctx arg1))
                                   (print-disabled (disabled/set-disabled! (:bin-dir ctx) arg1 (= flag "--disable")))
                                   0)
      "--watch" (do (require-cli-args args 3) (apply watch-child ctx (take 3 args)))
      "--guide" (do (print (slurp (str (fs/path (fs/parent (spec/roles-path ctx)) "DELEGATING.md")))) (flush) 0)
      "--sync" (do (disabled/sync! (:bin-dir ctx)) 0)
      "--disabled" (do (print-disabled (disabled/entries (:bin-dir ctx)))
                       (doseq [entry (vals (cooldown/active ctx))]
                         (println (str "cooling down: " (cooldown/describe entry))))
                       0)
      "--ls" (list-children ctx)
      "--wait" (wait-cli ctx arg1)
      "--done" (do (require-cli-args args 1)
                   (close-tasks ctx (if (= "--all" arg1)
                                      (spawn/delegated-tasks ctx (value/present (get-in ctx [:env "HC_TERMINAL_ID"])) false)
                                      [(own-child ctx arg1)]))
                   0)
      "--prune" (prune-tasks ctx)
      "--pending" (pending ctx)
      ("--allow" "--deny") (do (require-cli-args args 1)
                               (decide ctx (subs flag 2) arg1 (str/join " " (next args))))
      "--verify" (do (require-cli-args args 1)
                     (verify/verify ctx arg1 (get args 1 ".")))
      ("-h" "--help") (do (println doc-text) 0)
      (spec/die doc-text 2))))

(defn- ordered-environ []
  (try
    (let [s (String. ^bytes (fs/read-all-bytes "/proc/self/environ") StandardCharsets/UTF_8)
          parts (str/split s #"\u0000" -1)]
      (reduce (fn [m entry]
                (let [i (.indexOf ^String entry "=")]
                  (if (neg? i)
                    m
                    (assoc m (subs entry 0 i) (subs entry (inc i))))))
              (ordered/ordered-map)
              parts))
    (catch Exception _
      (into (ordered/ordered-map) (System/getenv)))))

(defn- system-env []
  (let [sys (into {} (System/getenv))
        ord (ordered-environ)]
    (if (= (set (keys sys)) (set (keys ord)))
      (reduce-kv (fn [m k _] (assoc m k (get sys k))) ord sys)
      (into (ordered/ordered-map) sys))))

(defn- mono-seconds []
  (/ (double (System/nanoTime)) 1e9))

(defn- random-hex [n]
  (let [bs (byte-array n)
        rnd (SecureRandom.)]
    (.nextBytes rnd bs)
    (.formatHex hex bs)))

(defn- linux-platform? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "linux"))
