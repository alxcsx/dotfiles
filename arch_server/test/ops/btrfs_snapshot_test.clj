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
            old (mapv #(str (fs/path root %)) ["home-old one" "home-old two"])
            env {"PATH" (str root ":" (System/getenv "PATH"))
                 "FIXTURE" (str root) "LOG" log "REAL_FIND" (str (fs/which "find"))}
            run! (fn [mode]
                   (spit log "")
                   (let [result @(proc/process {:cmd ["bash" "arch_server/backup/btrfs-snapshot.sh"]
                                                :extra-env (assoc env "MODE" mode) :out :string :err :string})]
                     (assoc result :events (fs/read-all-lines log))))]
        (spit (str stub) "#!/bin/sh
case ${0##*/} in
  mountpoint) [ \"$MODE\" = scan-error ] ;;
  mkdir|mount) exit 0 ;;
  umount) printf 'unmount\\n' >>\"$LOG\" ;;
  find) shift; [ \"$MODE\" != scan-error ] && exec \"$REAL_FIND\" \"$FIXTURE\" \"$@\"; exit 3 ;;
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
        (doseq [name ["mountpoint" "mkdir" "mount" "umount" "find" "btrfs"]]
          (fs/create-sym-link (fs/path root name) stub))
        (let [{:keys [exit out events]} (run! "no-expiry")]
          (is (zero? exit))
          (is (re-find #"^created /mnt/btrfs/snapshots/home-\d{4}-\d{2}-\d{2}_\d{4}\n$" out))
          (is (= ["unmount"] events)))
        (doseq [path old] (fs/create-dir path))
        (apply proc/shell "touch" "-d" "10 days ago" old)
        (let [{:keys [exit out events]} (run! "delete-error")]
          (is (pos? exit))
          (is (= (set old) (set (butlast events))))
          (is (= "unmount" (last events)))
          (is (= [(str "pruned " (second events))] (filter #(str/starts-with? % "pruned ") (str/split-lines out)))))
        (let [{:keys [exit events]} (run! "scan-error")]
          (is (pos? exit))
          (is (empty? events)))))))
