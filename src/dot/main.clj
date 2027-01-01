(ns dot.main
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.exec :as exec]
            [dot.migrate :as migrate]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.state :as state]
            [dot.step :as step]
            [dot.ui :as ui]))

(declare fail parse-args modules-for show-status! install! cli-env)

(defn run-cli!
  "Dispatch CLI args using a delayed environment supplier. Returns a process exit code."
  [args environment]
  (try
    (let [{:keys [action requested plan] :as opts} (parse-args args)
          action (or action (when plan "install"))]
      (cond
        (nil? action)
        (do (ui/line! "Usage: ./dot --plan | ./dot [FLAGS] <install [module...]|update|status>")
            (ui/line! "Flags: -v/--verbose, --dry-run, --no-halt, --plan, --no-deps") 1)
        (and (= action "update") (seq requested))
        (fail "update does not accept module names; use install instead.")
        (and (= action "status") plan)
        (fail "--plan requires install or update.")
        :else
        (let [env (merge (environment) (assoc opts :action (if (= action "update") "install" action)))]
          (when-not (seq (:host env)) (fail "Cannot determine the host name; set DOT_HOST."))
          (let [modules (modules-for env)
                rows (state/read-state env)]
            (if (= action "status")
              (do (show-status! modules rows) 0)
              (let [{:keys [modules] :as resolved}
                    (resolve/plan env modules rows #(ui/line! "+ " %1 " (required by " %2 ")"))]
                (if plan
                  (do (run! println modules) 0)
                  (exec/with-session env #(install! env resolved)))))))))
    (catch Exception e
      (ui/line! "[!] " (ex-message e))
      1)))

(defn -main [& args]
  (let [exit (run-cli! args cli-env)]
    (when-not (zero? exit) (System/exit exit))))

(defn- fail [message] (throw (ex-info message {})))

(defn- parse-args [args]
  (reduce (fn [opts arg]
            (case arg
              ("-v" "--verbose") (assoc opts :verbose true)
              "--dry-run" (assoc opts :dry-run true)
              "--no-halt" (assoc opts :halt? false)
              "--plan" (assoc opts :plan true)
              "--no-deps" (assoc opts :no-deps true)
              ("install" "update" "status") (assoc opts :action arg)
              (if (str/starts-with? arg "-")
                (fail (str "Unknown global flag: " arg))
                (update opts :requested conj arg))))
          {:requested [] :halt? true :dry-run false :verbose false} args))

(defn- modules-for [{:keys [requested action host] :as env}]
  (if (and (= action "install") (seq requested))
    requested
    (or (resolve/host-modules env)
        (let [message (str "No module list for " host "; create " (resolve/host-file env))]
          (if (= action "status")
            (do (ui/line! "[WARNING] " message) [])
            (fail message))))))

(defn- show-status! [modules rows]
  (let [selected (set modules)]
    (println (format "%-14s | %s" "module" "state"))
    (doseq [module modules]
      (println (format "%-14s | %s" module (if (state/installed? rows module) "installed" "missing"))))
    (doseq [row rows :let [module (state/row-module row)] :when (not (selected module))]
      (println (format "%-14s | extra" module)))))

(defn- install-module! [{:keys [module halt? dry-run] :as ctx} {:keys [requires install]}]
  (ui/module! ctx module)
  (try
    (let [mode (if dry-run :dry-run :run)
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

(defn- setup! [{:keys [dry-run halt?] :as env}]
  (let [mode (if dry-run :dry-run :run)
        run-phase! (fn [module title steps]
                     (ui/line! (ui/paint env :blue (str "=== [ " title " ] ===")))
                     (let [ctx (assoc env :module module)]
                       (when (and (pos? (:exit (step/run-steps! mode ctx (steps ctx)))) halt?)
                         (fail (str title " failed; halting.")))))]
    (when (os/is-os env "macos")
      (run-phase! "core" "macOS Requirements" compat/compat-ensure-deps))
    (ui/line! (ui/paint env :blue "=== [ Migrations ] ==="))
    (let [ctx (assoc env :module "migrations")]
      (when (and (pos? (:exit (migrate/run-pending! ctx 1 (migrate/global-migrations ctx)))) halt?)
        (fail "Migrations failed; halting.")))))

(defn- install! [{:keys [dry-run halt? state-dir state-file] :as env} {:keys [modules definitions]}]
  (let [env (cond-> env
              (not (contains? env :color?)) (assoc :color? (ui/tty?))
              (seq modules) (assoc :arch (os/arch)))]
    (when-not dry-run
      (try (state/remember-host! env)
           (catch java.io.IOException _ (fail (str "Cannot write " (fs/file state-dir "host"))))))
    (ui/begin! env)
    (when (seq modules) (setup! env))
    (loop [pending (seq modules), failed []]
      (if-let [module (first pending)]
        (let [{:keys [module-dir] :as definition} (definitions module)
              exit (install-module! (assoc env :module module :module-dir module-dir) definition)]
          (if (zero? exit)
            (do (when-not dry-run
                  (try (state/write-installed! env module)
                       (catch java.io.IOException _ (fail (str "Cannot update " state-file)))))
                (recur (next pending) failed))
            (let [message (str "Module '" module "' failed (exit status " exit "); ")]
              (if halt?
                (fail (str message "halting."))
                (do (ui/line! "[WARNING] " message "continuing.")
                    (recur (next pending) (conj failed module)))))))
        (if (seq failed)
          (do (ui/line! (ui/paint env :red "[!]") " Failed modules: " (str/join " " failed)) 1)
          (do (ui/line! (ui/paint env :green "[OK]") " All tasks complete! 🎉\n") 0))))))

(defn- cli-env []
  (let [vars (into {} (System/getenv))
        env (os/platform vars)]
    (assoc env :env vars :repo (str (fs/cwd)) :host (os/host env (vars "DOT_HOST")))))
