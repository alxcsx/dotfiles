(ns ai.local.local-ai-pull
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.cli :as cli]
            [dot.exec :as exec]
            [dot.os :as os]
            [dot.system :as system]))

(declare usage-text parse-args detect-host parse-manifest pad-fields pull-one! normalize-entry
         installed? profile-matches? format-list free-gb pull-commands download-plan
         prepare-download! run-download! move-download! module-dir find-manifest)

(defn run-cli [args {:keys [vars] :as opts}]
  (let [vars (into (into {} (System/getenv)) vars)
        parsed (parse-args args {:vars vars :command (:command opts)})
        {:keys [help error do-list mode profile host-name targets dry-run]} parsed]
    (cond
      help (do (println usage-text) 0)
      error (do (binding [*out* *err*] (println usage-text)) 2)
      :else
      (let [mdir (module-dir opts vars)
            [kind scope] (if (= mode :host) [:host host-name] [:global nil])
            manifest (find-manifest mdir scope)
            models-dir (or (:models-dir opts)
                           (not-empty (get vars "LLAMACPP_MODELS_DIR"))
                           (str (fs/path (:config (os/dirs vars)) "llamacpp" "models")))
            run-opts (assoc opts :models-dir models-dir :dry-run dry-run :vars vars)]
        (if-not (fs/regular-file? manifest)
          (do (binding [*out* *err*]
                (println (str "local-ai-pull: "
                              (if (= kind :host) "no host manifest" "missing manifest")
                              " '" manifest "'")))
              1)
          (let [entries (parse-manifest (slurp manifest) kind)]
            (if do-list
              (do (print (format-list entries kind scope models-dir)) (flush) 0)
              (let [selected (cond
                               (= kind :host) entries
                               (= mode :profile) (filter #(profile-matches? (:profiles %) profile) entries)
                               :else (let [aliases (set targets)]
                                       (filter #(contains? aliases (:alias %)) entries)))]
                (if (and (= kind :global) (empty? selected))
                  (do (binding [*out* *err*]
                        (println "local-ai-pull: no matching profile or alias"))
                      1)
                  (reduce (fn [_ entry]
                            (let [code (pull-one! entry run-opts)]
                              (if (zero? code) code (reduced code))))
                          0 selected))))))))))

(defn- find-manifest
  "The host's manifest, or the global one without a host, found as the installer finds it: the
  checkout two levels above the module may replace the module's. The path it was looked for when
  there is none."
  [mdir host]
  (let [mdir (fs/absolutize mdir)
        checkout (str (fs/parent (fs/parent mdir)))
        ctx {:config-root checkout :module "ai/local" :host host}]
    (str (if host
           (or (system/host-file ctx mdir "models.manifest")
               (fs/path checkout "hosts" host "ai" "local" "models.manifest"))
           (or (system/override ctx mdir "models.manifest")
               (fs/path mdir "models.manifest"))))))

(defn -main [& args]
  (let [module (-> (System/getProperty "babashka.file") fs/real-path fs/parent fs/parent)]
    (cli/run-main run-cli args {:module-dir (str module)})))

(defn parse-args
  ([args] (parse-args args {}))
  ([args {:keys [vars command]}]
   (loop [args (seq args)
          opts {:do-list false :mode nil :profile nil :host-name nil
                :targets [] :dry-run false :help false :empty (empty? args)}]
     (if-let [a (first args)]
       (let [more (next args)]
         (cond
           (#{"-h" "--help"} a) (assoc opts :help true)
           (= "--dry-run" a) (recur more (assoc opts :dry-run true))
           (= "--list" a) (recur more (assoc opts :do-list true))
           (= "--host" a)
           (if (and more (not (str/starts-with? (first more) "-")))
             (recur (next more) (assoc opts :mode :host :host-name (first more)))
             (recur more (assoc opts :mode :host
                                :host-name (detect-host (or vars {}) command))))
           (= "--profile" a)
           (if more
             (recur (next more) (assoc opts :mode :profile :profile (first more)))
             (assoc opts :error :usage))
           (str/starts-with? a "-") (assoc opts :error :usage)
           :else (recur more (update opts :targets conj a))))
       (cond
         (:help opts) opts
         (:error opts) opts
         (and (:empty opts) (nil? (:mode opts)) (not (:do-list opts))) (assoc opts :error :usage)
         (and (nil? (:mode opts)) (not (:do-list opts)) (empty? (:targets opts)))
         (assoc opts :error :usage)
         :else opts)))))

(defn parse-manifest
  "Parse models.manifest. :global lines are alias|profiles|repo|filename|gb;
  :host lines are alias|repo|remote_filename|local_filename|gb."
  [text kind]
  (->> (str/split-lines text)
       (keep (fn [line]
               (when-not (or (str/blank? line) (str/starts-with? line "#"))
                 (let [[a b c d e] (pad-fields line)
                       size (parse-long e)]
                   (when (and (seq a) (not (str/starts-with? a "#")))
                     (if (= kind :host)
                       {:alias a :repo b :remote-file c :local-file d
                        :size-gb size :size e}
                       {:alias a :profiles b :repo c :file d
                        :size-gb size :size e}))))))
       vec))

(defn pull-one! [entry {:keys [models-dir dry-run] :as opts}]
  (let [{:keys [alias size size-gb repo remote-file local-file] :as entry} (normalize-entry entry)
        dest (str models-dir "/" local-file)]
    (if (installed? models-dir local-file)
      (do (println (str "local-ai-pull: " alias " already present (" dest ")")) 0)
      (let [summary (str alias " (~" (or size size-gb) "G) from " repo "/" remote-file "...")]
        (if dry-run
          (do
            (doseq [cmd (pull-commands entry opts)]
              (println (str "[dry-run] " (cli/format-command cmd))))
            (println (str "local-ai-pull: would download " summary))
            0)
          (do
            (doseq [[op arg to requires-file] (download-plan entry opts)]
              (case op
                :mkdir (do (prepare-download! arg size-gb (or (:free-gb opts) free-gb))
                           (println (str "local-ai-pull: downloading " summary)))
                :exec (run-download! arg dest)
                :move (when (or (nil? requires-file) (installed? models-dir requires-file))
                        (move-download! arg to dest))))
            (if (installed? models-dir local-file)
              (do (println (str "local-ai-pull: ready -> " dest)) 0)
              (do (binding [*out* *err*]
                    (println (str "local-ai-pull: download failed for " dest)))
                  1))))))))

(defn normalize-entry
  "Global entries use :file for both remote and local names."
  [entry]
  (if (contains? entry :local-file)
    entry
    (assoc entry :remote-file (:file entry) :local-file (:file entry))))

(defn profile-matches? [profiles profile]
  (str/includes? (str "," profiles ",") (str "," profile ",")))

(defn profiles
  "The hardware profiles that have a preset in `dir`."
  [dir]
  (sort (map #(str/replace (str (fs/file-name %)) #"\.ini$" "") (fs/glob dir "*.ini"))))

(defn known-profile
  "The answered hardware profile, trimmed; throws unless `dir` has its preset."
  [dir answer]
  (let [profile (str/trim (str answer))
        known (profiles dir)]
    (when-not (some #{profile} known)
      (throw (ex-info (str "Unknown hardware profile '" profile "'. Choose one of: " (str/join ", " known)) {})))
    profile))

(defn installed? [models-dir file]
  (let [p (fs/path models-dir file)]
    (try
      (and (fs/regular-file? p) (pos? (fs/size p)))
      (catch Exception _ false))))

(defn format-list [entries kind scope models-dir]
  (let [lines (concat
               [(format "%-14s %-22s %-6s %s" "ALIAS" "SCOPE" "SIZE" "FILE")]
               (for [e entries
                     :let [file (if (= kind :host) (:local-file e) (:file e))
                           scope-name (if (= kind :host) scope (:profiles e))
                           size (or (:size e) (str (:size-gb e)))
                           mark (if (installed? models-dir file) " (installed)" "")]]
                 (format "%-14s %-22s %-6s %s%s"
                         (:alias e) scope-name (str size "G") file mark)))]
    (str (str/join "\n" lines) "\n")))

(defn free-gb [dir]
  (try
    (let [f (fs/file dir)
          usable (.getUsableSpace f)]
      (long (Math/ceil (/ (double usable) (double (* 1024 1024 1024))))))
    (catch Exception _ nil)))

(defn download-command [which repo remote-file models-dir]
  (cond
    (which "hf")
    ["hf" "download" repo remote-file "--local-dir" models-dir]

    (which "huggingface-cli")
    ["huggingface-cli" "download" repo remote-file "--local-dir" models-dir]

    :else
    ["curl" "-fL" "-C" "-" "-o" (str models-dir "/" remote-file ".part")
     (str "https://huggingface.co/" repo "/resolve/main/" remote-file)]))

(defn pull-commands
  "Commands needed to pull ENTRY into MODELS-DIR."
  [entry opts]
  (mapv (fn [[op arg dest]]
          (case op
            :mkdir ["mkdir" "-p" arg]
            :exec arg
            :move ["mv" arg dest]))
        (download-plan (normalize-entry entry) opts)))

(defn detect-host
  "Resolve the host via dot.os (DOT_HOST, persisted host file, macOS scutil
  LocalHostName fallback, hostname -s, uname -n)."
  ([vars] (detect-host vars nil))
  ([vars command]
   (let [p (os/platform vars)
         override (get vars "DOT_HOST")]
     (or (if command
           (os/host p override command)
           (os/host p override))
         ""))))

(defn module-dir [opts vars]
  (or (:module-dir opts)
      (not-empty (get vars "LOCAL_AI_MODULE_DIR"))
      (str (fs/path (fs/cwd) "ai" "local"))))

(def min-headroom-gb 8)

(def usage-text
  (str "Download GGUF models for local-ai on demand, checking free disk space first.\n"
       "Usage:\n"
       "  local-ai-pull --list\n"
       "  local-ai-pull --host [name] [--list]\n"
       "  local-ai-pull --profile <gpu-16gb|gpu-8gb|cpu>\n"
       "  local-ai-pull <alias> [alias...]\n"))

(defn- pad-fields [line]
  (vec (take 5 (concat (str/split line #"\|" -1) (repeat "")))))

(defn- download-plan [{:keys [repo remote-file local-file]} {:keys [models-dir which]}]
  (cons [:mkdir models-dir]
        ;; Live runs check space before resolving the downloader.
        (lazy-seq
         (let [download (download-command (or which fs/which) repo remote-file models-dir)
               remote-path (str models-dir "/" remote-file)]
           (cond-> [[:exec download]]
             (= "curl" (first download)) (conj [:move (str remote-path ".part") remote-path])
             (not= remote-file local-file) (conj [:move remote-path (str models-dir "/" local-file) remote-file]))))))

(defn- fail! [message code]
  (throw (ex-info message {:ops-exit code})))

(defn- run-download! [argv dest]
  (let [code (exec/run! argv {:inherit true})]
    (when-not (zero? code)
      (fail! (str "local-ai-pull: download failed for " dest) code))))

(defn- move-download! [from to dest]
  (let [target (if (fs/directory? to) (fs/path to (fs/file-name from)) to)]
    (try
      (when (fs/directory? target)
        (fail! (str "local-ai-pull: download failed for " dest) 1))
      (fs/move from target {:replace-existing true})
      (catch java.io.IOException _
        (fail! (str "local-ai-pull: download failed for " dest) 1)))))

(defn- prepare-download! [dir size-gb space]
  (fs/create-dirs dir)
  (let [avail (space dir)
        need (+ (long (or size-gb 0)) min-headroom-gb)]
    (when (and (some? avail) (< (long avail) need))
      (fail! (str "local-ai-pull: not enough free space in " dir
                  " (" avail "G free, need " size-gb "G + " min-headroom-gb
                  "G headroom)")
             1))))
