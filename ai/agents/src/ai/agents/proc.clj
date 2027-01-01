(ns ai.agents.proc
  "Shared process, clock, PATH and git helpers for the agent tools."
  (:require [babashka.fs :as fs]
            [babashka.process :as bp]
            [clojure.string :as str]))

(defn run-process
  "Run a process and return its result map. On timeout, kill it and throw."
  [opts timeout-ms]
  (let [p (bp/process opts)
        res (if (some? timeout-ms) (deref p timeout-ms ::timeout) @p)]
    (if (= res ::timeout)
      (do
        (try (bp/destroy-tree p {:force true})
             (catch Exception _ nil))
        (throw (ex-info "process timed out" {:type :timeout})))
      res)))

(defn run-capture
  "Run a command capturing UTF-8 stdout and stderr. Returns {:exit :out :err}.
  Throws on timeout after killing the process."
  [opts timeout-ms]
  (let [res (run-process (merge {:in :closed :out :string :err :string} opts) timeout-ms)]
    {:exit (:exit res) :out (or (:out res) "") :err (or (:err res) "")}))

(defn detach!
  "Start a command in its own session after `delay` seconds; it outlives this process
  and the terminal. Returns the process."
  [{:keys [cmd env dir delay] :or {delay 0}}]
  (bp/process {:cmd (into ["perl" "-MPOSIX=setsid" "-e"
                           "setsid() > 0 or exit 1; sleep shift; exec {$ARGV[0]} @ARGV;"
                           "--" (str delay)]
                          (map str) cmd)
               :env env :dir dir :in :closed :out :discard :err :discard}))

(defn now-seconds []
  (let [i (java.time.Instant/now)]
    (+ (.getEpochSecond i) (/ (double (.getNano i)) 1e9))))

(defn which-in
  "Resolve a command in env PATH, with empty PATH segments meaning the current directory."
  [env cmd]
  (let [cmd (str cmd)]
    (if (str/includes? cmd "/")
      (try
        (when (and (fs/regular-file? cmd) (fs/executable? cmd)) cmd)
        (catch Exception _ nil))
      (let [paths (mapv #(if (empty? %) "." %)
                        (str/split (or (get env "PATH" "/bin:/usr/bin") "") #":" -1))
            opts {:paths paths}]
        (when-let [candidate (fs/which cmd opts)]
          (some-> (if (fs/regular-file? candidate)
                    candidate
                    (first (filter fs/regular-file? (fs/which-all cmd opts))))
                  str))))))

(defn git-root
  "Top-level directory of the git worktree containing dir, or nil outside one."
  ([dir] (git-root nil dir))
  ([env dir]
   (try
     (let [opts (cond-> {:cmd ["git" "-C" (str dir) "rev-parse" "--show-toplevel"]
                         :in :closed :err :discard}
                  env (assoc :env env))
           res (run-capture opts 5000)]
       (when (zero? (:exit res))
         (not-empty (str/trim (:out res)))))
     (catch Exception _ nil))))
