(ns dot.btrfs
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [dot.exec :as exec]
            [dot.os :as os]
            [dot.system :as system]))

(declare existing-ancestor subvolume? create-subvolume! migrate!)

(defn ensure-btrfs-subvol [ctx dir]
  (let [dir (str (fs/absolutize dir))
        parent (fs/parent dir)
        linux? (os/is-os ctx "linux")]
    {:desc (str "Ensure btrfs subvolume " dir)
     :run-if (fn [_]
               (and linux? (not (fs/sym-link? dir)) (exec/which "btrfs")
                    (= "btrfs" (system/command-output ["stat" "-f" "-c" "%T" (str (existing-ancestor dir))]))))
     :skip-if (fn [_] (and linux? (subvolume? dir)))
     :fn (fn [_]
           (cond
             (or (fs/sym-link? dir) (subvolume? dir)) nil
             (fs/directory? dir) (migrate! dir parent)
             (fs/exists? dir) (throw (ex-info (str "Not a directory: " dir) {:dir dir}))
             :else (do (fs/create-dirs parent) (create-subvolume! dir))))}))

(defn- existing-ancestor [path]
  (if (fs/exists? path) path (recur (fs/parent path))))

(defn- subvolume? [dir]
  (and (not (fs/sym-link? dir)) (fs/directory? dir)
       (= "256" (system/command-output ["stat" "-c" "%i" dir]))))

(defn- create-subvolume! [dir]
  (zero? (:exit @(proc/process {:cmd ["btrfs" "subvolume" "create" dir]
                                :out :discard :err :inherit}))))

(defn- migrate! [dir parent]
  (let [holding (fs/create-temp-dir {:dir parent :prefix ".dot-btrfs-"})
        original (fs/path holding "original")]
    (try
      (fs/move dir original)
      (catch Exception e
        (fs/delete holding)
        (throw e)))
    (try
      (when-not (create-subvolume! dir)
        (throw (ex-info (str "Could not create btrfs subvolume " dir) {:dir dir})))
      (catch Exception e
        (try
          (fs/move original dir)
          (fs/delete holding)
          (catch Exception rollback
            (throw (ex-info (str "Could not restore " dir "; original directory is at " original)
                            {:original original :dir dir :create-error (ex-message e)} rollback))))
        (throw e)))
    ;; Moving across subvolume boundaries can require copying whole directory trees.
    (doseq [entry (fs/list-dir original)]
      (when-not (zero? (:exit @(proc/process {:cmd ["mv" "--" (str entry) dir] :err :inherit})))
        (throw (ex-info (str "Partial migration; remaining files are at " original)
                        {:original original :dir dir}))))
    (fs/delete original)
    (fs/delete holding)))
