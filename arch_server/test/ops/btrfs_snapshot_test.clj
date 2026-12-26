(ns ops.btrfs-snapshot-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest retention-reports-errors-and-cleans-up-its-own-mount
  (when (= "Linux" (System/getProperty "os.name"))
    (fs/with-temp-dir [root {}]
      (let [stub (fs/path root "stub")
            log (str (fs/path root "log"))
            top (str (fs/path root "top"))
            snapshots (fs/create-dirs (fs/path top "snapshots"))
            snapshot #(str (fs/path snapshots %))
            old (mapv snapshot ["home-2020-01-01_0000" "home-2020-01-01_0015"])
            recent (snapshot (str "home-" (.format (java.time.LocalDateTime/now)
                                                   (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd_0000"))))
            script (str (fs/path root "script.sh"))
            env {"PATH" (str root ":" (System/getenv "PATH")) "LOG" log}
            run! (fn []
                   (spit log "")
                   (let [result @(proc/process {:cmd ["bash" script]
                                                :extra-env env :out :string :err :string})]
                     (assoc result :events (fs/read-all-lines log))))]
        (spit script (str/replace (slurp "arch_server/backup/btrfs-snapshot.sh")
                                  #"(?m)^TOP=\S+" (str "TOP=" top)))
        (spit (str stub) "#!/bin/sh
case ${0##*/} in
  mountpoint) exit 1 ;;
  mkdir|mount) exit 0 ;;
  umount) printf 'unmount\\n' >>\"$LOG\" ;;
  btrfs)
    case $2 in
      snapshot) exit 0 ;;
      delete)
        if [ ! -s \"$LOG\" ]; then printf '%s\\n' \"$3\" >>\"$LOG\"; exit 4; fi
        printf '%s\\n' \"$3\" >>\"$LOG\" ;;
      *) exit 2 ;;
    esac ;;
esac
")
        (fs/set-posix-file-permissions stub "rwx------")
        (doseq [name ["mountpoint" "mkdir" "mount" "umount" "btrfs"]]
          (fs/create-sym-link (fs/path root name) stub))
        (let [{:keys [exit out events]} (run!)]
          (is (zero? exit))
          (is (re-find #"^created .*/snapshots/home-\d{4}-\d{2}-\d{2}_\d{4}\n$" out))
          (is (= ["unmount"] events)))
        ;; A snapshot inherits the mtime of /home: only the date in its name counts.
        (doseq [path (conj old recent)] (fs/create-dir path))
        (proc/shell "touch" "-d" "10 days ago" recent)
        (let [{:keys [exit out events]} (run!)]
          (is (pos? exit))
          (is (= (set old) (set (butlast events))))
          (is (= "unmount" (last events)))
          (is (= [(str "pruned " (second events))] (filter #(str/starts-with? % "pruned ") (str/split-lines out)))))))))
