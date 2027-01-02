(ns ai.agents.kit.sync
  "Fetch upstream skill folders, keeping the old copy when a fetch fails."
  (:require [ai.agents.spec :as spec]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.file CopyOption Files StandardCopyOption]))

(declare repo-url move-dir!)

(defn sync-repo!
  "Replace `dest` with a sparse shallow clone of `paths`; false keeps the old copy."
  [ctx owner repo paths dest]
  (let [parent (fs/parent dest)
        _ (fs/create-dirs parent)
        tmp (str (fs/create-temp-dir {:dir (str parent) :prefix (str ".sync-" repo "-")}))
        url (repo-url ctx owner repo)
        git! (fn [args] (spec/run ctx (into ["git"] args) {:dir (str parent)}))]
    (try
      (let [cloned (git! ["clone" "--depth=1" "--filter=blob:none" "--sparse" "--no-checkout" url tmp])
            sparse (when (zero? (:exit cloned))
                     (git! (into ["-C" tmp "sparse-checkout" "set" "--cone"] paths)))
            checked (when (and sparse (zero? (:exit sparse)))
                      (git! ["-C" tmp "checkout"]))]
        (if (and checked (zero? (:exit checked)))
          (let [backup (when (fs/exists? dest)
                         (str (fs/path parent (str ".old-" repo "-" (System/nanoTime)))))]
            (try
              (when backup (move-dir! dest backup))
              (move-dir! tmp dest)
              (when backup (fs/delete-tree backup))
              (println (str "synced " owner "/" repo " (" (count paths) " skills)"))
              true
              (catch Exception e
                (when (and backup (fs/exists? backup) (not (fs/exists? dest)))
                  (try (move-dir! backup dest) (catch Exception _ nil)))
                (binding [*out* *err*]
                  (println (str "agent-kit: failed replacing " owner "/" repo ": " (ex-message e))))
                false)))
          (let [err (or (not-empty (str/trim (or (:err checked) (:err sparse) (:err cloned) ""))) "git failed")]
            (binding [*out* *err*]
              (println (str "agent-kit: sync failed for " owner "/" repo " (keeping old copy): " err)))
            false)))
      (finally
        (when (fs/exists? tmp)
          (try (fs/delete-tree tmp) (catch Exception _ nil)))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- repo-url [ctx owner repo]
  (if-let [f (:repo-url-fn ctx)]
    (f owner repo)
    (str "https://github.com/" owner "/" repo ".git")))

(defn- move-dir! [from to]
  (Files/move (fs/path from) (fs/path to)
              (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))
