(ns extra.mntssh.cli-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.exec :as exec]
            [extra.mntssh.cli :as mntssh]))

(declare capture)

(deftest mntssh-commands-and-dry-run
  (let [p (mntssh/parse-args ["user@host:/path"])]
    (is (= "mount" (:action p)))
    (is (= "ro" (:mode p)))
    (is (= "user@host:/path" (:target p))))
  (is (= "rw" (:mode (mntssh/parse-args ["--rw" "host"]))))
  (let [p (mntssh/parse-args ["-u" "user@host"])]
    (is (= "umount" (:action p)))
    (is (= "user@host" (:target p))))
  (is (= "list" (:action (mntssh/parse-args ["-l"]))))
  (is (:help (mntssh/parse-args ["--dry-run" "--help"])))
  (is (:dry-run (mntssh/parse-args ["--dry-run" "host"])))
  (is (:empty (mntssh/parse-args [])))
  (is (:error (mntssh/parse-args ["--bogus"])))
  (is (:error (mntssh/parse-args ["h1" "h2"])))
  (is (= "host" (mntssh/host-from-target "user@host:/path")))
  (is (= "host" (mntssh/host-from-target "host")))
  (is (= "host" (mntssh/host-from-target "user@host")))
  (is (= "host" (mntssh/host-from-target "host:/path")))
  (fs/with-temp-dir [root {}]
    (let [base (fs/path root "mnt")
          existing (fs/path root "existing")]
      (fs/create-dirs existing)
      (is (= (str (fs/canonicalize existing))
             (mntssh/resolve-mount-dir (str base) (str existing))))
      (is (= (str base "/host")
             (mntssh/resolve-mount-dir (str base) "user@host:/path")))))
  (let [ro (mntssh/mount-command "user@host:/path" "/home/u/mnt" "ro" "linux")]
    (is (= "user@host:/path" (:remote ro)))
    (is (= "/home/u/mnt/host" (:mount-dir ro)))
    (is (= ["sshfs" "user@host:/path" "/home/u/mnt/host"
            "-o" "reconnect" "-o" "ServerAliveInterval=15"
            "-o" "ServerAliveCountMax=3" "-o" "follow_symlinks" "-o" "ro"]
           (:command ro))))
  (let [rw-mac (mntssh/mount-command "host" "/mnt" "rw" "darwin")]
    (is (= "host:" (:remote rw-mac)))
    (is (= ["sshfs" "host:" "/mnt/host"
            "-o" "reconnect" "-o" "ServerAliveInterval=15"
            "-o" "ServerAliveCountMax=3" "-o" "follow_symlinks"
            "-o" "volname=host"]
           (:command rw-mac))))
  (is (= [["umount" "/m"] ["diskutil" "unmount" "/m"]]
         (mntssh/umount-commands "/m" "darwin" (constantly false))))
  (is (= [["fusermount3" "-u" "/m"]]
         (mntssh/umount-commands "/m" "linux" #(= % "fusermount3"))))
  (is (= [["fusermount" "-u" "/m"]]
         (mntssh/umount-commands "/m" "linux" #(= % "fusermount"))))
  (is (= [["umount" "/m"]]
         (mntssh/umount-commands "/m" "linux" (constantly false))))
  (fs/with-temp-dir [root {}]
    (let [base (fs/path root "mnt")
          h1 (fs/path base "h1")
          h2 (fs/path base "h2")]
      (fs/create-dirs h1)
      (fs/create-dirs h2)
      (let [opts {:os "linux" :mounted-fn #(= (str %) (str h1))}]
        (is (= (str h1) (mntssh/list-mounts (str base) opts)))
        (is (= (str "No active mounts under " base)
               (mntssh/list-mounts (str base) (assoc opts :mounted-fn (constantly false))))))
      (is (= (str "No mounts under " (fs/path root "missing"))
             (mntssh/list-mounts (str (fs/path root "missing")) {}))))
    (let [base (fs/path root "mnt")
          vars {"HOME" (str root) "DOT_OS" "linux" "MNTSSH_DIR" (str base)}
          opts {:vars vars :mounted-fn (constantly false) :which (constantly false)}]
      (let [r (capture #(mntssh/run-cli ["--dry-run" "--rw" "user@host:/path"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) (str "[dry-run] mkdir -p " base "/host")))
        (is (str/includes? (:out r) (str "[dry-run] sshfs user@host:/path " base "/host")))
        (is (not (str/includes? (:out r) " -o ro")))
        (is (not (fs/exists? (fs/path base "host")))))
      (let [r (capture #(mntssh/run-cli ["--dry-run" "-u" "host"]
                                        (assoc opts :mounted-fn (constantly true))))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) (str "[dry-run] umount " base "/host"))))
      (let [r (capture #(mntssh/run-cli ["-u" "host"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) (str "mntssh: not mounted: " base "/host")))))))

(deftest host-is-not-mistaken-for-a-folder
  ;; "src" is a folder of the working directory the suite runs from.
  (is (fs/directory? "src"))
  (is (= "/mnt/src" (mntssh/resolve-mount-dir "/mnt" "src")))
  (is (= (str (fs/canonicalize "src")) (mntssh/resolve-mount-dir "/mnt" "./src"))))

(deftest mntssh-cli-errors-and-live-commands
  (fs/with-temp-dir [root {}]
    (let [base (fs/path root "mnt")
          vars {"HOME" (str root) "DOT_OS" "linux" "MNTSSH_DIR" (str base)}]
      (is (= 1 (:exit (capture #(mntssh/run-cli [] {:vars vars})))))
      (is (= 1 (:exit (capture #(mntssh/run-cli ["--bogus"] {:vars vars})))))
      (is (= 1 (:exit (capture #(mntssh/run-cli ["-u"] {:vars vars})))))
      (let [r (capture #(mntssh/run-cli ["host"] {:vars vars :which (constantly false)}))]
        (is (= 1 (:exit r)))
        (is (str/includes? (:err r) "sshfs not found")))
      (is (not (fs/exists? base)))
      (let [calls (atom [])
            umount-fails (atom false)]
        (with-redefs [exec/run! (fn [argv opts]
                                  (swap! calls conj [argv opts])
                                  (if (and (= "umount" (first argv)) @umount-fails) 5 0))]
          (let [r (capture #(mntssh/run-cli ["user@host:/path"]
                                            {:vars vars :which (constantly true)
                                             :mounted-fn (constantly false)}))]
            (is (= 0 (:exit r)))
            (is (str/includes? (:out r) (str "Mounted user@host:/path -> " base "/host (ro)")))
            (is (= [[["sshfs" "user@host:/path" (str base "/host")
                      "-o" "reconnect" "-o" "ServerAliveInterval=15"
                      "-o" "ServerAliveCountMax=3" "-o" "follow_symlinks" "-o" "ro"]
                     {:inherit true}]] @calls)))
          (reset! calls [])
          (let [r (capture #(mntssh/run-cli ["-u" "host"]
                                            {:vars (assoc vars "DOT_OS" "darwin")
                                             :which (constantly false)
                                             :mounted-fn (constantly true)}))]
            (is (= 0 (:exit r)))
            (is (= [["umount" (str base "/host")]] (mapv first @calls))))
          (reset! calls [])
          (reset! umount-fails true)
          (let [r (capture #(mntssh/run-cli ["-u" "host"]
                                            {:vars (assoc vars "DOT_OS" "darwin")
                                             :which (constantly false)
                                             :mounted-fn (constantly true)}))]
            (is (= 0 (:exit r)))
            (is (= [["umount" (str base "/host")] ["diskutil" "unmount" (str base "/host")]]
                   (mapv first @calls)))))))
    (is (true? (mntssh/is-mounted? "/m" {:os "linux" :which #(when (= "mountpoint" %) %)
                                         :run-capture (fn [_] {:exit 0})})))
    (is (true? (mntssh/is-mounted? "/m" {:os "darwin" :which (constantly false)
                                         :run-capture (fn [_] {:exit 0 :out "x on /m (macfuse)\n"})})))
    (is (false? (mntssh/is-mounted? "/m" {:os "darwin" :which (constantly false)
                                          :run-capture (fn [_] {:exit 0 :out "x on /other\n"})})))))

(defn capture [f]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (binding [*out* out *err* err]
      (let [code (f)]
        {:exit code :out (str out) :err (str err)}))))
