(ns dot.catalog
  "The one module discovery: every folder below a module root that has a module.clj."
  (:require [babashka.fs :as fs]))

;; The root's own folders that hold the installer and its fixtures, not modules.
(def ^:private not-modules #{"src" "test"})

(defn discover
  "The modules below root as {:id :dir :source}, sorted by id. :id is the folder's path from root,
  :source the root it came from. Hidden folders are not searched."
  [root]
  (let [root (fs/normalize (fs/absolutize root))]
    (->> (fs/glob root "**/module.clj")
         (keep (fn [file]
                 (let [dir (fs/parent file)
                       path (fs/relativize root dir)]
                   (when-not (not-modules (str (first (fs/components path))))
                     {:id (str path) :dir (str dir) :source (str root)}))))
         (sort-by :id))))
