(ns ai.agents.ask
  "Delegate to a child agent in Herdr core (hc)."
  (:require [ai.agents.ask.cli :as cli]
            [ai.agents.ask.reap :as reap]
            [ai.agents.ask.report :as report]
            [ai.agents.cooldown :as cooldown]
            [ai.agents.disabled :as disabled]
            [ai.agents.grade :as grade]
            [ai.agents.kit :as kit]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text :refer [slice-code-points]]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [ai.agents.verify :as verify]
            [ai.agents.watch :as watch]
            [ai.agents.why :as why]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.file FileAlreadyExistsException]))

(declare run-cli context failure* watch-child respawn-failed! todo-progress dispatch-cli own-child)

(def trusted-run-id
  "See `report/trusted-run-id`."
  report/trusted-run-id)

(def report
  "See `report/report`."
  report/report)

(def close-tasks
  "See `reap/close-tasks`."
  reap/close-tasks)

(def reap-stale-runs
  "See `reap/reap-stale-runs`."
  reap/reap-stale-runs)

(def prune-tasks
  "See `reap/prune-tasks`."
  reap/prune-tasks)

(def decide
  "See `cli/decide`."
  cli/decide)

(def pending
  "See `cli/pending`."
  cli/pending)

(defn -main [& argv]
  (try
    (let [code (run-cli (vec argv) (context (cli/system-env)))]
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
    (cli/require-cli-args argv 1)
    (let [flag (first argv)
          args (subvec argv 1)]
      (if (str/starts-with? flag "-")
        (if-let [[option minimum value] (get cli/spawn-flags flag)]
          (do
            (cli/require-cli-args args minimum)
            (if (zero? minimum)
              (recur args (assoc opts option value))
              (recur (subvec args 1) (assoc opts option (first args)))))
          (dispatch-cli ctx flag args))
        (let [[args {:keys [effort sudo keep sandbox review-of kit]}] (cli/options-after-role args opts)]
          (cli/require-cli-args args 1)
          (spawn/spawn ctx flag args effort sudo keep sandbox review-of kit))))))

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
       :mono-fn (fn [] (cli/mono-seconds))
       :sleep-fn (fn [seconds] (Thread/sleep (long (* seconds 1000))))
       :token-hex (fn [n] (cli/random-hex n))
       :which-fn (fn [cmd] (proc/which-in env cmd))
       :tty-fn (fn [] (cli/own-terminal? env))
       :platform (if (cli/linux-platform?) "linux" "other")
       :check-seconds 90
       :kit-check-seconds kit/check-seconds
       :review-of ""}
      opts))))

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
      (report/drop-packet! ctx outbox "checkin" text)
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
            rid (report/trusted-run-id ctx labels true)]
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
          (let [progress (value/present (get (cli/latest-progress ctx) name))]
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
    (report/drop-packet! ctx outbox "failure" text)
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
        rid (report/trusted-run-id ctx labels true)
        marker (report/reported-marker ctx name)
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
            (report/close-later ctx address)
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
              :marker (report/reported-marker ctx name)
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

(defn- own-child [ctx ref]
  (or (some
       (fn [t]
         (when (contains? #{(get t "address") (get t "name")} ref)
           (when (not= (get-in t ["labels" "project"]) (spec/project-key ctx))
             (spec/die (str "'" ref "' works on another project; run ask from there")))
           t))
       (spawn/children ctx))
      (spec/die (str "'" ref "' is not one of your children (see ask --ls)"))))

(defn- dispatch-cli [ctx flag args]
  (let [[arg1] args]
    (case flag
      "--reply" (do (cli/require-cli-args args 1) (report ctx (str/join " " args)))
      "--report" (report ctx (slurp *in*))
      "--checkin" (checkin ctx (slurp *in*))
      "--failure" (failure ctx (slurp *in*))
      "--progress" (do (cli/require-cli-args args 1) (checkin ctx (progress-packet (str/join " " args))))
      "--local-only" (do (cli/require-cli-args args 1) (cli/local-only ctx arg1))
      "--open" (do (cli/require-cli-args args 1) (cli/open-held ctx arg1))
      "--to" (do (cli/require-cli-args args 2)
                 (let [child (own-child ctx arg1)
                       message (str/join " " (next args))
                       env (:env ctx)]
                   (when (and (private/on? env (get env "HC_TERMINAL_ID"))
                              (not (private/child? {} (get child "labels"))))
                     (spec/die (str "local-only is on: '" arg1 "' is not a local-only child; nothing was sent")))
                   (spawn/hc ctx "send" (get child "address") message)
                   (grade/log-follow-up! ctx child message))
                 0)
      "--grade" (do (cli/require-cli-args args 2) (grade/record! ctx arg1 (next args)))
      "--why" (do (cli/require-cli-args args 1) (why/run ctx arg1))
      "--stats" (cli/stats-cli ctx args)
      ("--disable" "--enable") (do (cli/require-cli-args args 1)
                                   (when (= flag "--enable") (cooldown/clear! ctx arg1))
                                   (cli/print-disabled (disabled/set-disabled! (:bin-dir ctx) arg1 (= flag "--disable")))
                                   0)
      "--watch" (do (cli/require-cli-args args 3) (apply watch-child ctx (take 3 args)))
      "--guide" (do (print (slurp (state/config-file (:env ctx) (fs/parent (fs/absolutize (:bin-dir ctx))) "DELEGATING.md"))) (flush) 0)
      "--sync" (do (disabled/sync! (:bin-dir ctx)) 0)
      "--disabled" (do (cli/print-disabled (disabled/entries (:bin-dir ctx)))
                       (doseq [entry (vals (cooldown/active ctx))]
                         (println (str "cooling down: " (cooldown/describe entry))))
                       0)
      "--ls" (cli/list-children ctx)
      "--wait" (cli/wait-cli ctx (when arg1 (own-child ctx arg1)))
      "--done" (do (cli/require-cli-args args 1)
                   (close-tasks ctx (if (= "--all" arg1)
                                      (spawn/delegated-tasks ctx (value/present (get-in ctx [:env "HC_TERMINAL_ID"])) false)
                                      [(own-child ctx arg1)]))
                   0)
      "--prune" (prune-tasks ctx)
      "--pending" (pending ctx)
      ("--allow" "--deny") (do (cli/require-cli-args args 1)
                               (decide ctx (subs flag 2) arg1 (str/join " " (next args))))
      "--verify" (do (cli/require-cli-args args 1)
                     (verify/verify ctx arg1 (get args 1 ".")))
      ("-h" "--help") (do (println cli/doc-text) 0)
      (spec/die cli/doc-text 2))))
