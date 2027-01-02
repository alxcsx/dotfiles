(ns dot.exec
  (:refer-clojure :exclude [run!])
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.ui :as ui]))

(declare ^:dynamic *session* stdin-tty? refresh-sudo! keep-alive! install-env on-terminal without-prompt)

(defn tty-input? []
  (boolean (and *session* @(:tty? *session*))))

(defn check-stopped!
  "Throw once the frontend of this run asked it to stop."
  [{:keys [frontend]}]
  (when (some-> frontend :stopped? deref)
    (throw (ex-info "Stopped." {}))))

(defn with-terminal
  "Call f with the real terminal. A frontend that owns the screen steps aside for it and gets it back;
   failed? tells it from f's result whether there is something left to read."
  ([ctx f] (with-terminal ctx f (constantly false)))
  ([{:keys [frontend]} f failed?]
   (if frontend
     ((:terminal! frontend) f failed?)
     (f))))

(defn process
  "Start a command. Direct sudo commands and installers that invoke sudo share a run-scoped cache.
   Under a frontend, output is not discarded, and a command that may prompt gets the terminal."
  [{:keys [cmd elevated?] :as opts}]
  (let [frontend (:frontend *session*)
        sudo? (= "sudo" (first cmd))
        tty? (and (or sudo? elevated?) (tty-input?))
        opts (cond-> (dissoc opts :elevated?)
               (and frontend (= :discard (:out opts))) (assoc :out :inherit))]
    (check-stopped! *session*)
    (cond
      (and frontend tty?) (if (= :cached ((:sudo! frontend)))
                            (do @(:keepalive *session*)
                                (proc/process (cond-> opts sudo? without-prompt)))
                            (on-terminal opts))
      (and frontend (or (= :inherit (:in opts)) (:inherit opts))) (on-terminal opts)
      :else (do (when tty? @(:sudo *session*))
                (proc/process (cond-> opts (and sudo? (not tty?)) without-prompt))))))

(defn which [program]
  (if-let [paths (:paths *session*)]
    (fs/which program {:paths paths})
    (fs/which program)))

(defn probe
  "Run a command quietly if available. Return its process result, or nil if missing."
  ([cmd] (probe cmd :discard))
  ([cmd out]
   (when-let [program (first cmd)]
     (when (which program)
       @(proc/process {:cmd cmd :out out :err :discard})))))

(defn probe-ok?
  "True when cmd runs successfully."
  [cmd]
  (boolean (when-let [result (probe cmd)] (zero? (:exit result)))))

(defn run!
  "Run cmd with stdout discarded and stderr inherited unless opts override, returning exit status."
  ([cmd] (run! cmd {}))
  ([cmd opts]
   (:exit @(process (merge {:cmd cmd :out :discard :err :inherit} opts)))))

(defn run-command!
  "Run an install action, forwarding stderr to the step and returning the exit status."
  [{:keys [repo module-root verbose]} cmd opts]
  (let [{:keys [exit err]} @(process (merge {:cmd cmd :dir (or module-root repo) :in ""
                                             :out (if verbose :inherit :discard)
                                             :err :string}
                                            opts))]
    (when (and (string? err) (seq err)) (binding [*out* *err*] (print err)))
    exit))

(defn with-session [ctx run!]
  (let [env (install-env ctx)
        keepalive (volatile! nil)
        stopped? (atom false)
        session {:paths (str/split (env "PATH") #":" -1)
                 :tty? (delay (and (not (:dry-run ctx)) (stdin-tty?)))
                 :stopped? stopped?
                 :frontend (:frontend ctx)
                 :sudo (delay (vreset! keepalive (refresh-sudo!)))
                 :keepalive (delay (vreset! keepalive (keep-alive!)))}]
    (binding [*session* session
              proc/*defaults* (assoc proc/*defaults* :env env
                                     :program-resolver (fn [{:keys [program]}]
                                                         (if (fs/parent program)
                                                           program
                                                           (or (some-> (which program) fs/absolutize str)
                                                               (throw (ex-info (str "Command not found: " program) {}))))))]
      (try (run!)
           (finally
             (reset! stopped? true)
             (when-let [worker @keepalive]
               (future-cancel worker)))))))

(def ^:dynamic ^:private *session* nil)
(def ^:private refresh-ms 60000)

(defn- stdin-tty? []
  (zero? (:exit @(proc/process {:cmd ["/bin/sh" "-c" "test -t 0"] :in :inherit}))))

(defn- refresh-sudo! []
  (ui/line! "[i] Authenticating sudo access for installation...")
  (when-not (zero? (:exit @(proc/process {:cmd ["sudo" "-v"] :inherit true})))
    (throw (ex-info "Sudo authentication failed; installation requires admin rights." {})))
  (ui/line! "[OK] Sudo credentials cached.")
  (keep-alive!))

(defn- keep-alive! []
  (future
    (loop []
      (Thread/sleep refresh-ms)
      (when-not @(:stopped? *session*)
        @(proc/process {:cmd ["sudo" "-n" "-v"] :in :inherit :out :discard :err :discard})
        (recur)))))

(defn- without-prompt
  "sudo that fails instead of prompting."
  [{:keys [cmd] :as opts}]
  (assoc opts :cmd (into ["sudo" "-n"] (next cmd))))

(defn- on-terminal
  "Run the command to its end while it has the terminal."
  [opts]
  (with-terminal *session*
    #(let [started (proc/process opts)]
       @started
       started)
    #(not (zero? (:exit @%)))))

(defn- install-env [{:keys [repo module-root dirs env dry-run]}]
  (let [repo (or module-root repo) ; dot.system requires this namespace, so not system/root
        base (merge (into {} (System/getenv)) env
                    (into {} (keep (fn [[k dir]] (when-let [path (dirs dir)] [k path])))
                          {"HOME" :home, "XDG_CONFIG_HOME" :config, "XDG_DATA_HOME" :data
                           "XDG_CACHE_HOME" :cache, "XDG_STATE_HOME" :state-home, "XDG_BIN_HOME" :bin}))
        mise-data (or (not-empty (base "MISE_DATA_DIR")) (str (dirs :data) "/mise"))
        path (str/join ":" (distinct (concat [(dirs :bin) (str mise-data "/shims") (str (dirs :home) "/.local/bin")]
                                             (str/split (base "PATH" "") #":" -1))))
        base (assoc base "PATH" path "UV_PYTHON_PREFERENCE" "system")
        ;; Every module's snippet, installed or not, read by Bash; core/zsh/.zshenv reads only the
        ;; installed ones. See "Shell snippets" in src/dot/README.md.
        sources (mapv (comp str fs/absolutize) (sort (fs/glob repo "**/shell/env.zsh")))]
    (if (and (not dry-run) (seq sources))
      (let [script "for f; do source \"$f\" || exit; done; exec /usr/bin/env -0"
            {:keys [exit out]} @(proc/process {:cmd (into ["/bin/bash" "-c" script "bash"] sources)
                                               :dir repo :env base :out :string :err :inherit})]
        (when-not (zero? exit)
          (throw (ex-info (str "Could not load " (str/join " " sources)) {})))
        (merge base
               (into {} (comp (remove empty?) (map #(str/split % #"=" 2))
                              (remove (comp #{"PWD" "OLDPWD" "SHLVL" "_"} first)))
                     (str/split out #"\u0000"))
               (select-keys base ["CLAUDE_CONFIG_DIR" "HF_HOME"])))
      base)))
