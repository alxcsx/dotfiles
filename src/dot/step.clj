(ns dot.step
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.answers :as answers]
            [dot.exec :as exec]
            [dot.system :as system]
            [dot.ui :as ui]
            [malli.core :as m]
            [malli.error :as me]))

(declare interpret! perform! decline! resolve-answer announce! run-action!)

(defn command
  "The step's argv. A :cmd given as a function of ctx is only called here, when it is needed."
  [{:keys [cmd]} ctx]
  (if (fn? cmd) (cmd ctx) cmd))

(defn on-os
  "Select a Linux or Darwin branch for the named step; never silently fall through."
  [{:keys [module os]} desc branches]
  (let [branch (case os "linux" (:linux branches) "darwin" (:darwin branches) nil)]
    (if (some? branch)
      branch
      (throw (ex-info (str "Module " module ", step \"" desc "\": unhandled OS " os) {})))))

(defn run-steps!
  "Interpret steps, with no predicates/actions in :plan. Returns exit, next step number, and results."
  ([mode ctx steps] (run-steps! mode ctx 1 steps))
  ([mode ctx first-number steps]
   (when-not (#{:plan :dry-run :run} mode)
     (throw (ex-info (str "Unknown step mode: " mode) {})))
   (loop [steps (seq steps), n first-number, results [], exit 0]
     (if-let [step (first steps)]
       (let [ctx (assoc ctx :step-number n)
             status (try
                      (interpret! mode ctx step)
                      (catch Exception e
                        (if (= mode :plan)
                          (throw e)
                          (do (ui/result! ctx :red "[!]" (ui/prefix ctx) " Step failed!")
                              (ui/line! "\t\t" (ui/paint ctx :red (ex-message e)))
                              :failed))))
             results (conj results {:desc (:desc step) :status status})
             exit (if (= :failed status) 1 exit)]
         (if (and (= :failed status) (:halt? ctx true))
           {:exit exit :next-number (inc n) :results results}
           (recur (next steps) (inc n) results exit)))
       {:exit exit :next-number n :results results}))))

(defn- backup! [{:keys [state-dir] :as ctx} target]
  (let [path (fs/path (if (fs/absolute? target) target (fs/path (system/root ctx :module-root) target)))]
    (when (or (fs/regular-file? path) (fs/sym-link? path))
      (let [absolute (str (fs/real-path (fs/parent path)) "/" (fs/file-name path))
            backup (str state-dir "/backups" absolute)]
        (fs/create-dirs (fs/parent backup))
        (fs/copy (fs/real-path path) backup {:replace-existing true})
        (ui/line! (ui/paint ctx :blue "[BACKUP]") " Saved " (ui/paint ctx :yellow target) " to " backup)))))

(defn- run-action! [{:keys [verbose] :as ctx} {:keys [cmd backup interactive] action :fn}]
  (let [quiet? (not (or interactive verbose)), verbose? (and verbose (not interactive))]
    (when-let [target (cond
                        (string? backup) backup
                        backup (if (= "git" (first cmd)) (get cmd 2) (peek cmd)))]
      (backup! ctx target))
    (when verbose? (ui/line! "\t" (ui/paint ctx :yellow "--- Verbose Output ---")))
    (try
      (if cmd
        (select-keys @(exec/process {:cmd cmd :dir (system/root ctx :module-root) :in (if interactive :inherit "")
                                     :out (if quiet? :discard :inherit)
                                     :err (if quiet? :string :inherit)})
                     [:exit :err])
        (let [out (if quiet? (java.io.StringWriter.) *err*)
              result (binding [*out* (if quiet? (java.io.PrintWriter. (java.io.Writer/nullWriter)) *out*)
                               *err* out]
                       (action ctx))]
          {:exit (cond (int? result) result (false? result) 1 :else 0)
           :err (when quiet? (str out))}))
      (finally
        (when verbose? (ui/line! "\t" (ui/paint ctx :yellow "----------------------")))))))

(defn- execute!
  "Run the step's action. An interactive one gets the real terminal from a frontend."
  [ctx {:keys [interactive] :as step}]
  (if interactive
    (exec/with-terminal ctx #(run-action! ctx step) #(not (zero? (:exit %))))
    (run-action! ctx step)))

(def ^:private step-schema
  [:and
   :map
   [:fn {:error/message "missing :desc"}
    (fn [step] (string? (:desc step)))]
   [:fn {:error/message "needs exactly one of :cmd or :fn"}
    (fn [step] (not= (some? (:cmd step)) (some? (get step :fn))))]
   [:fn {:error/message ":cmd must be a non-empty vector of strings or a function"}
    (fn [step] (let [cmd (:cmd step)] (or (nil? cmd) (fn? cmd) (and (vector? cmd) (seq cmd) (every? string? cmd)))))]
   [:fn {:error/message ":fn must be a function"}
    (fn [step] (let [action (get step :fn)] (or (nil? action) (fn? action))))]
   [:fn {:error/message ":skip-if must be a function"}
    (fn [step] (let [v (:skip-if step)] (or (nil? v) (fn? v))))]
   [:fn {:error/message ":run-if must be a function"}
    (fn [step] (let [v (:run-if step)] (or (nil? v) (fn? v))))]
   [:fn {:error/message ":ask must be a function"}
    (fn [step] (let [v (:ask step)] (or (nil? v) (fn? v))))]
   [:fn {:error/message ":backup needs a target path or :cmd"}
    (fn [step] (or (not (:backup step)) (string? (:backup step)) (some? (:cmd step))))]])

(defn- step-problem
  "Why `step` is malformed, or nil when it is valid."
  [step]
  (when-let [errors (some-> (m/explain step-schema step) me/humanize)]
    (first (filter string? (tree-seq coll? seq errors)))))

(defn- interpret! [mode ctx {:keys [desc skip-if run-if] :as step}]
  (when-let [problem (step-problem step)]
    (throw (ex-info (str "Invalid step in module " (:module ctx) ": " desc " (" problem ")") {})))
  (if (= mode :plan)
    :planned
    (do
      (exec/check-stopped! ctx)
      (announce! ctx desc)
      (cond
        (and skip-if (skip-if ctx))
        (do (ui/result! ctx :green "[SKIP]" (ui/prefix ctx) " Skipping step \"" desc "\". Condition already met.")
            (when (:verbose ctx) (ui/line! "\t\t" (ui/paint ctx :red "[VERBOSE]") " condition: skip-if"))
            :skipped)
        (and run-if (not (run-if ctx)))
        (do (ui/result! ctx :yellow "[NOOP]" "Skipping step \"" desc "\". Condition to run not met.")
            (when (:verbose ctx) (ui/line! "\t\t" (ui/paint ctx :red "[VERBOSE]") " condition: run-if"))
            :noop)
        (= mode :dry-run) (perform! :dry-run ctx step)
        :else (perform! :run ctx step)))))

(defn- announce! [{:keys [frontend module counted?] :as ctx} desc]
  (when frontend
    ((:on-step frontend) {:module module :desc desc :counted? counted?}))
  (ui/step! ctx desc))

(defn- resolve-answer
  "The answer to a step's question. A dry run never prompts: only a flag or a saved answer counts.
   A prompt needs the real terminal."
  [{:keys [dry-run] :as ctx} asked]
  (let [given (answers/preset ctx asked)]
    (cond
      dry-run given
      (some? given) given
      :else (exec/with-terminal ctx #(answers/answer ctx asked)))))

(defn- perform!
  "Preview or execute a step whose conditions are met, once its question is answered."
  [mode ctx {:keys [desc cmd backup] :as step}]
  (let [asked (answers/question step ctx)
        dry? (= mode :dry-run)
        answer (when asked (resolve-answer (assoc ctx :dry-run dry?) asked))]
    (cond
      (false? answer) (decline! ctx desc asked)
      dry? (do (ui/result! ctx :yellow "[DRY-RUN]" "Would execute: " (if cmd (str/join " " (command step ctx)) desc))
               (when backup (ui/result! ctx :yellow "[DRY-RUN]" "Would backup target."))
               :dry-run)
      :else
      (let [ctx (assoc ctx :answer answer)
            {:keys [exit err]} (execute! ctx (cond-> step cmd (assoc :cmd (command step ctx))))]
        (if (zero? exit)
          (do (ui/result! ctx :green "[OK]" (ui/prefix ctx) " Success") :ok)
          (do (ui/result! ctx :red "[!]" (ui/prefix ctx) " Step failed!")
              (doseq [line (str/split-lines (or err ""))]
                (ui/line! "\t\t" (ui/paint ctx :red line)))
              :failed))))))

(defn- decline! [ctx desc {:keys [hint]}]
  (ui/result! ctx :yellow "[NOOP]" "Skipping step \"" desc "\". Answered no.")
  (when hint (ui/line! hint))
  :declined)
