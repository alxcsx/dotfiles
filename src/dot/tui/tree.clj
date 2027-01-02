(ns dot.tui.tree
  "The modules as a tree grouped by their first path segment. Pure."
  (:require [clojure.string :as str]))

(declare group-of)

(defn nodes
  "The visible rows in order: {:kind :group :id g :members names :folded? b}, each followed by its
   modules unless folded, and {:kind :module :id name :label text :depth 0|1 :group g}. A module
   whose name has no slash stands alone."
  [{:keys [modules folded]}]
  (let [names (mapv :name modules)
        members (group-by group-of names)]
    (vec (for [entry (distinct (map (fn [name] (or (group-of name) [name])) names))
               node (if (vector? entry)
                      [{:kind :module :id (first entry) :label (first entry) :depth 0}]
                      (cons {:kind :group :id entry :members (members entry) :folded? (contains? folded entry)}
                            (when-not (contains? folded entry)
                              (for [name (members entry)]
                                {:kind :module :id name :label (subs name (inc (count entry))) :depth 1 :group entry}))))]
           node))))

(defn node-at
  "The tree row under the cursor, nil below the tree."
  [{:keys [cursor] :as screen}]
  (get (nodes screen) cursor))

(defn subject
  "The module or group the cursor is about: the row's own, or the option's module."
  [{:keys [cursor options] :as screen}]
  (let [visible (nodes screen)]
    (if (< cursor (count visible))
      (:id (visible cursor))
      (:module (get (vec options) (- cursor (count visible)))))))

(defn toggle-members
  "ticked with the whole group ticked, or unticked when it already was."
  [ticked members]
  (if (every? ticked members)
    (reduce disj ticked members)
    (into ticked members)))

(defn- group-of [name]
  (when-let [at (str/index-of name "/")]
    (subs name 0 at)))
