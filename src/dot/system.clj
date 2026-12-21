(ns dot.system
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.exec :as exec]))

(defn command-output
  "Stdout of `cmd`, trimmed by default, or nil when missing or unsuccessful."
  ([cmd] (command-output cmd str/trim))
  ([cmd normalize]
   (let [{:keys [exit out]} (exec/probe cmd :string)]
     (when (= 0 exit) (normalize out)))))

(defn host-file [{:keys [host]} module-dir rel-path]
  (when (seq host)
    (let [path (fs/path module-dir "hosts" host rel-path)]
      (when (fs/exists? path) (str path)))))
