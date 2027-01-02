(ns extra.mntssh.cli
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.cli :as cli]
            [dot.exec :as exec]
            [dot.os :as os]))

(def usage-text
  (str "Usage:\n"
       "  mntssh <user@host[:path]> [--ro | --rw]   Mount remote dir at ~/mnt/<host> (default: --ro)\n"
       "  mntssh -u | --umount <host|user@host|dir>  Unmount ~/mnt/<host> (or a path with a /)\n"
       "  mntssh -l | --list                         List active mounts under ~/mnt\n"
       "  mntssh -h | --help                         Show this help"))

(declare parse-args list-mounts do-umount! resolve-mount-dir mount! print-command)

(defn run-cli [args {:keys [vars] :as opts}]
  (let [vars (into (into {} (System/getenv)) vars)
        platform (os/platform vars)
        os (if (os/is-os platform "macos") "darwin" "linux")
        base (or (not-empty (get vars "MNTSSH_DIR"))
                 (str (fs/path (:home (os/dirs vars)) "mnt")))
        {:keys [help error empty action mode target dry-run]} (parse-args args)
        opts (assoc opts :os os :vars vars :mode mode :dry-run dry-run)]
    (cond
      help (do (println usage-text) 0)
      error (do (binding [*out* *err*]
                  (println error)
                  (println usage-text))
                1)
      (and empty (not= action "list"))
      (do (binding [*out* *err*] (println usage-text)) 1)

      (= action "list") (do (println (list-mounts base opts)) 0)

      (nil? target)
      (do (binding [*out* *err*]
            (println "mntssh: missing target")
            (println usage-text))
          1)

      (= action "umount") (do-umount! (resolve-mount-dir base target) opts)

      :else (mount! target base opts))))

(defn -main [& args]
  (cli/run-main run-cli args {}))

(defn parse-args [args]
  (let [empty? (empty? args)]
    (loop [args (seq args)
           st {:action "mount" :mode "ro" :target nil :help false
               :dry-run false :empty empty?}]
      (if-let [a (first args)]
        (let [more (next args)]
          (cond
            (#{"-h" "--help"} a) (assoc st :help true)
            (= "--dry-run" a) (recur more (assoc st :dry-run true))
            (#{"-l" "--list"} a) (recur more (assoc st :action "list"))
            (#{"-u" "--umount" "--unmount"} a)
            (if (and more (nil? (:target st)))
              (recur (next more) (assoc st :action "umount" :target (first more)))
              (recur more (assoc st :action "umount")))
            (= "--ro" a) (recur more (assoc st :mode "ro"))
            (= "--rw" a) (recur more (assoc st :mode "rw"))
            (str/starts-with? a "-") (assoc st :error (str "mntssh: unknown option: " a))
            :else
            (if (nil? (:target st))
              (recur more (assoc st :target a))
              (assoc st :error (str "mntssh: unexpected argument: " a)))))
        st))))

(defn host-from-target [target]
  (let [after-at (if (str/includes? target "@")
                   (subs target (inc (str/index-of target "@")))
                   target)]
    (first (str/split after-at #":" 2))))

(defn resolve-mount-dir [base target]
  (if (and (str/includes? target "/") (fs/directory? target))
    (str (fs/canonicalize target))
    (str base "/" (host-from-target target))))

(defn is-mounted? [dir {:keys [os which run-capture mounted-fn]}]
  (if mounted-fn
    (boolean (mounted-fn dir))
    (let [which (or which fs/which)
          capture (or run-capture #(deref (proc/process {:cmd % :out :string :err :string})))]
      (if (and (= os "linux") (which "mountpoint"))
        (zero? (:exit (capture ["mountpoint" "-q" dir])))
        (str/includes? (:out (capture ["mount"])) (str " on " dir " "))))))

(defn list-mounts [base opts]
  (if-not (fs/directory? base)
    (str "No mounts under " base)
    (let [dirs (->> (fs/list-dir base)
                    (filter fs/directory?)
                    (sort-by str))
          mounted (filter #(is-mounted? (str %) opts) dirs)]
      (if (empty? mounted)
        (str "No active mounts under " base)
        (str/join "\n" (map str mounted))))))

(defn umount-commands [dir os which]
  (if (= os "darwin")
    [["umount" dir] ["diskutil" "unmount" dir]]
    (cond
      (which "fusermount3") [["fusermount3" "-u" dir]]
      (which "fusermount") [["fusermount" "-u" dir]]
      :else [["umount" dir]])))

(defn do-umount! [dir opts]
  (if-not (is-mounted? dir opts)
    (do (println (str "mntssh: not mounted: " dir)) 0)
    (let [cmds (umount-commands dir (:os opts) (or (:which opts) fs/which))]
      (if (:dry-run opts)
        (do (doseq [c cmds] (print-command c)) 0)
        (let [code (reduce (fn [_ cmd]
                             (let [code (exec/run! cmd {:inherit true})]
                               (if (zero? code) (reduced code) code)))
                           0 cmds)]
          (when (zero? code) (println (str "Unmounted " dir)))
          code)))))

(defn mount-command [target base mode os]
  (let [remote (if (str/includes? target ":") target (str target ":"))
        host (host-from-target target)
        mount-dir (str base "/" host)
        opts (concat ["-o" "reconnect"
                      "-o" "ServerAliveInterval=15"
                      "-o" "ServerAliveCountMax=3"
                      "-o" "follow_symlinks"]
                     (when (= mode "ro") ["-o" "ro"])
                     (when (= os "darwin") ["-o" (str "volname=" host)]))]
    {:remote remote
     :host host
     :mount-dir mount-dir
     :command (into ["sshfs" remote mount-dir] opts)}))

(defn mount! [target base {:keys [mode os dry-run] :as opts}]
  (let [{:keys [remote mount-dir command]} (mount-command target base mode os)
        which (or (:which opts) fs/which)]
    (if (and (not dry-run) (not (which "sshfs")))
      (do
        (binding [*out* *err*]
          (println "mntssh: sshfs not found.")
          (println (if (= os "darwin")
                     "  Install macFUSE + sshfs (e.g. brew install --cask macfuse && brew install gromgit/fuse/sshfs-mac)"
                     "  Install sshfs (e.g. sudo pacman -S sshfs)")))
        1)
      (do
        (if dry-run
          (when-not (fs/directory? mount-dir)
            (print-command ["mkdir" "-p" mount-dir]))
          (fs/create-dirs mount-dir))
        (when (is-mounted? mount-dir opts)
          (println (str "mntssh: remounting " mount-dir " (" mode ")..."))
          (do-umount! mount-dir opts))
        (if dry-run
          (do (print-command command) 0)
          (let [code (exec/run! command {:inherit true})]
            (if (zero? code)
              (do (println (str "Mounted " remote " -> " mount-dir " (" mode ")")) 0)
              code)))))))

(defn- print-command [argv]
  (println (str "[dry-run] " (cli/format-command argv))))
