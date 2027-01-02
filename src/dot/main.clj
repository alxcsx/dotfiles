(ns dot.main
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.answers :as answers]
            [dot.compat :as compat]
            [dot.doctor :as doctor]
            [dot.drift :as drift]
            [dot.exec :as exec]
            [dot.migrate :as migrate]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.state :as state]
            [dot.step :as step]
            [dot.ui :as ui]))

(declare fail parse-args parse-arg add-answer init! select! stored-answers! modules-for dependencies show-status!
         show-options! install! cli-env listed-state unlisted-state)

(def ^:private usage
  ["Usage: ./dotsh --plan | ./dotsh [FLAGS] <command> [module...]"
   "Commands:"
   "  install [module...]  Install the given modules, or this host's list"
   "  update               Install this host's list again"
   "  status               Show the state of this host's modules"
   "  doctor               Report broken links, stopped units and pending manual steps"
   "  drift                List installed packages that no module declares"
   "  init [module...]     Create this host's module list (default: dev/base core/zsh)"
   "  select module...     Use these modules on this host instead of its list (--reset undoes it)"
   "  options [module...]  List the questions install would ask (--save-host, --reset)"
   "  help                 Show this help"
   "Flags:"
   "  -h, --help           Show this help"
   "  -v, --verbose        Show more output"
   "  --dry-run            Show what would run without writing anything"
   "  --no-halt            Continue after a failure"
   "  --plan               Print the modules in install order"
   "  --no-deps            Skip hard dependencies"
   "  --yes ID             Answer yes to a question, and keep the answer"
   "  --no ID              Answer no to a question, and keep the answer"
   "  --set ID=VALUE       Answer a text question, and keep the answer"
   "  --save-host          With options: merge local answers into hosts/<host>/answers.edn"
   "  --reset              With options: delete local answers; with select: drop the selection"])

(defn run-cli!
  "Dispatch CLI args using a delayed environment supplier. Returns a process exit code."
  [args environment]
  (try
    (let [{:keys [action requested plan help reset save-host answer-flags] :as opts} (parse-args args)
          action (or action (when plan "install"))]
      (cond
        help (do (run! println usage) 0)
        (and (nil? action) (seq requested))
        (fail (str "Unknown command: " (first requested) " (see ./dotsh help)"))
        (nil? action) (do (run! ui/line! usage) 1)
        (and (= action "update") (seq requested))
        (fail "update does not accept module names; use install instead.")
        (and (#{"status" "doctor" "drift"} action) (seq requested))
        (fail (str action " does not accept module names."))
        (and (#{"status" "init" "doctor" "drift" "select" "options"} action) plan)
        (fail "--plan requires install or update.")
        (and reset (not (#{"select" "options"} action))) (fail "--reset requires select or options.")
        (and save-host (not= action "options")) (fail "--save-host requires options.")
        (and reset save-host) (fail "--save-host and --reset cannot be combined.")
        (and (= action "options") (or reset save-host) (or (seq requested) (seq answer-flags)))
        (fail "options --save-host and --reset take no module names or answers.")
        (and (= action "select") (= (boolean reset) (boolean (seq requested))))
        (fail "select needs either module names or --reset.")
        (and (seq answer-flags) (not (#{"install" "update" "options"} action)))
        (fail "--yes, --no and --set require install, update or options.")
        :else
        (let [env (merge (environment) (assoc opts :action (if (= action "update") "install" action)))]
          (when-not (seq (:host env)) (fail "Cannot determine the host name; set DOT_HOST."))
          (case (if (and (= action "options") (or reset save-host)) "stored-answers" action)
            "stored-answers" (do (stored-answers! env) 0)
            "init" (do (init! env) 0)
            "select" (do (select! env) 0)
            "drift" (drift/run! env)
            "doctor" (doctor/run! env (resolve/plan env (modules-for env)))
            (let [modules (modules-for env)
                  rows (state/read-state env)]
              (if (= action "status")
                (do (show-status! env modules rows) 0)
                (let [{:keys [modules] :as resolved}
                      (resolve/plan env modules #(ui/line! "+ " %1 " (required by " %2 ")"))]
                  (answers/check-flags! env resolved)
                  (cond
                    (= action "options") (do (show-options! env resolved) 0)
                    plan (do (run! println modules) 0)
                    :else (exec/with-session env #(install! env resolved))))))))))
    (catch Exception e
      (ui/line! "[!] " (ex-message e))
      1)))

(defn -main [& args]
  (let [exit (run-cli! args cli-env)]
    (when-not (zero? exit) (System/exit exit))))

(defn- fail [message] (throw (ex-info message {})))

(defn- parse-args [args]
  (loop [[arg & more] args
         opts {:requested [] :halt? true :dry-run false :verbose false}]
    (cond
      (nil? arg) opts
      (#{"--yes" "--no" "--set"} arg) (recur (rest more) (add-answer opts arg (first more)))
      :else (recur more (parse-arg opts arg)))))

(defn- parse-arg [opts arg]
  (case arg
    ("-v" "--verbose") (assoc opts :verbose true)
    "--dry-run" (assoc opts :dry-run true)
    "--no-halt" (assoc opts :halt? false)
    "--plan" (assoc opts :plan true)
    "--no-deps" (assoc opts :no-deps true)
    "--reset" (assoc opts :reset true)
    "--save-host" (assoc opts :save-host true)
    ("-h" "--help" "help") (assoc opts :help true)
    ("install" "update" "status" "init" "doctor" "drift" "select" "options")
    (if (:action opts)
      (fail (str "Unexpected argument: " arg " (the command is already " (:action opts) ")"))
      (assoc opts :action arg))
    (if (str/starts-with? arg "-")
      (fail (str "Unknown global flag: " arg))
      (update opts :requested conj arg))))

(defn- add-answer [opts flag operand]
  (when (or (str/blank? operand) (str/starts-with? operand "-"))
    (fail (str flag (if (= flag "--set") " needs ID=VALUE." " needs a question id."))))
  (if (= flag "--set")
    (let [[id value] (str/split operand #"=" 2)]
      (when-not value (fail "--set needs ID=VALUE."))
      (assoc-in opts [:answer-flags id] value))
    (assoc-in opts [:answer-flags operand] (= flag "--yes"))))

(defn- modules-for [{:keys [requested action host] :as env}]
  (if (and (#{"install" "options"} action) (seq requested))
    requested
    (or (resolve/host-modules env)
        (let [message (str "No module list for " host "; create " (resolve/host-file env))]
          (if (= action "status")
            (do (ui/line! "[WARNING] " message) [])
            (fail message))))))

(defn- init! [{:keys [requested dry-run] :as env}]
  (let [file (resolve/host-file env)
        modules (if (seq requested) (distinct requested) ["dev/base" "core/zsh"])]
    (when (fs/exists? file)
      (fail (str file " already exists; not overwriting it.")))
    ;; Rejects unknown modules, and ones this OS cannot install.
    (resolve/plan (assoc env :no-deps true) modules)
    (when-not dry-run
      (fs/create-dirs (fs/parent file))
      (spit file (str (str/join "\n" modules) "\n")))
    (ui/line! (if dry-run "Would create " "Created ") file ": " (str/join " " modules))))

(defn- select! [{:keys [requested reset dry-run] :as env}]
  (if reset
    (do (when-not dry-run (resolve/reset-selection! env))
        (ui/line! (if dry-run "Would remove " "Removed ") (resolve/selection-file env)))
    (let [modules (distinct requested)]
      ;; Rejects unknown modules, and ones this OS cannot install.
      (resolve/plan (assoc env :no-deps true) modules)
      (when-not dry-run (resolve/select! env modules))
      (ui/line! (if dry-run "Would select " "Selected ") (str/join " " modules)
                " in " (resolve/selection-file env)))))

(defn- stored-answers!
  "options --reset and --save-host."
  [{:keys [reset dry-run] :as env}]
  (if reset
    (let [file (answers/reset-local! env)]
      (ui/line! (if dry-run "Would remove " "Removed ") file))
    (let [local (answers/save-host! env)]
      (if (seq local)
        (ui/line! (if dry-run "Would save " "Saved ") (str/join " " (sort (keys local))) " to " (answers/host-file env))
        (ui/line! "No local answers to save.")))))

(defn- show-options! [env resolved]
  (let [shown (fn [value]
                (case value true "yes" false "no" nil "-" value))]
    (doseq [{:keys [module id type text default saved source]} (answers/questions env resolved)]
      (println (str id " (" module ", " (if (= type :yes-no) "yes/no" "text")
                    ", default " (shown default) ", answer " (shown saved)
                    (case source :local " local" :host " from host file" nil "")
                    "): " text)))))

(defn dependencies
  "The modules the host list installs, including those pulled in through :needs."
  [env modules]
  (try
    (set (:modules (resolve/plan env modules)))
    (catch Exception e
      (ui/line! "[WARNING] Cannot resolve dependencies: " (ex-message e))
      #{})))

(defn listed-state
  "The status of a module of this host's list."
  [env rows module]
  (cond
    (not (state/installed? rows module)) "missing"
    (state/changed? env rows module) "changed"
    :else "installed"))

(defn unlisted-state
  "The status of an installed module that is not in the list. needed holds the list's dependencies."
  [needed module]
  (if (contains? needed module) "dependency" "extra"))

(defn- show-status! [env modules rows]
  (let [selected (set modules)
        needed (dependencies env modules)
        others (remove selected (map state/row-module rows))
        width (apply max 14 (map count (concat modules others)))
        line (str "%-" width "s | %s")]
    (println (format line "module" "state"))
    (doseq [module modules]
      (println (format line module (listed-state env rows module))))
    (doseq [module others]
      (println (format line module (unlisted-state needed module))))))

(defn- install-module! [{:keys [module halt? dry-run] :as ctx} {:keys [requires install]}]
  (ui/module! ctx module)
  (try
    (let [ctx (assoc ctx :counted? true)
          mode (if dry-run :dry-run :run)
          migrated (:exit (migrate/run-pending! ctx 1 (migrate/module-migrations ctx)))
          required (when-not (and halt? (pos? migrated))
                     (step/run-steps! mode ctx (requires ctx)))]
      (cond
        (not required) migrated
        (and halt? (pos? (:exit required))) (:exit required)
        :else (max migrated
                   (:exit required)
                   (:exit (step/run-steps! mode ctx (:next-number required) (install ctx))))))
    (catch Exception e
      (ui/line! "[!] " (ex-message e))
      1)))

(defn- setup!
  "The macOS requirements and global migrations. Returns the titles of the failed ones."
  [{:keys [dry-run halt?] :as env}]
  (let [phase! (fn [title exit]
                 (when (pos? exit)
                   (when halt? (fail (str title " failed; halting.")))
                   title))
        banner! (fn [title] (ui/line! (ui/paint env :blue (str "=== [ " title " ] ==="))))
        requirements (when (os/is-os env "macos")
                       (banner! "macOS Requirements")
                       (let [ctx (assoc env :module "core")]
                         (phase! "macOS Requirements"
                                 (:exit (step/run-steps! (if dry-run :dry-run :run) ctx
                                                         (compat/compat-ensure-deps ctx))))))
        _ (banner! "Migrations")
        ctx (assoc env :module "migrations")
        migrations (phase! "Migrations"
                           (:exit (migrate/run-pending! ctx 1 (migrate/global-migrations ctx))))]
    (filterv some? [requirements migrations])))

(defn- install! [{:keys [dry-run halt? state-dir state-file] :as env} {:keys [modules definitions]}]
  (let [env (cond-> env
              (not (contains? env :color?)) (assoc :color? (ui/tty?))
              (seq modules) (assoc :arch (os/arch)))]
    (when-not dry-run
      (try (state/remember-host! env)
           (catch java.io.IOException _ (fail (str "Cannot write " (fs/file state-dir "host")))))
      (answers/save! env))
    (ui/begin! env)
    (loop [pending (seq modules), failed [], failed-setup (if (seq modules) (setup! env) [])]
      (if-let [module (first pending)]
        (let [{:keys [module-dir] :as definition} (definitions module)
              exit (install-module! (assoc env :module module :module-dir module-dir) definition)]
          (if (zero? exit)
            (do (exec/check-stopped! env)
                (when-not dry-run
                  (try (state/write-installed! env module)
                       (catch java.io.IOException _ (fail (str "Cannot update " state-file)))))
                (recur (next pending) failed failed-setup))
            (let [message (str "Module '" module "' failed (exit status " exit "); ")]
              (if halt?
                (fail (str message "halting."))
                (do (ui/line! "[WARNING] " message "continuing.")
                    (recur (next pending) (conj failed module) failed-setup))))))
        (if (or (seq failed) (seq failed-setup))
          (do (when (seq failed-setup)
                (ui/line! (ui/paint env :red "[!]") " Failed setup: " (str/join ", " failed-setup)))
              (when (seq failed)
                (ui/line! (ui/paint env :red "[!]") " Failed modules: " (str/join " " failed)))
              1)
          (do (ui/line! (ui/paint env :green "[OK]") " All tasks complete! 🎉\n") 0))))))

(defn cli-env
  "The context of a run in the current checkout. :repo is that checkout, where the engine, config and
  module roots all are unless set (see dot.system/root)."
  []
  (let [vars (into {} (System/getenv))
        env (os/platform vars)]
    (assoc env :env vars :repo (str (fs/cwd)) :host (os/host env (vars "DOT_HOST")))))
