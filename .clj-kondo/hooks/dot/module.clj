(ns hooks.dot.module
  (:require [clj-kondo.hooks-api :as api]))

(def ^:private verbs
  '[requires install step sh sh-interactive ok? out which on os? ctx here host-file home config bin data cache state-home units
    mkdir link link-tree shell-links packages mise uv run-now!
    migration merge-json-step])

(defn defmodule
  "Lint (defmodule name opts) as the ns form it expands to."
  [{:keys [node]}]
  (let [[_ module-name opts] (:children node)
        extra (->> (partition 2 (:children opts))
                   (some (fn [[k v]] (when (= :require (api/sexpr k)) (:children v)))))
        refer (api/vector-node [(api/token-node 'dot.module) (api/keyword-node :refer)
                                (api/vector-node (map api/token-node verbs))])]
    {:node (api/list-node
            [(api/token-node 'ns) module-name
             (api/list-node (list* (api/keyword-node :require) refer extra))])}))

(defn step
  "Lint the option values and body of a step as plain expressions."
  [{:keys [node]}]
  (let [[_ & children] (:children node)]
    {:node (api/list-node
            (list* (api/token-node 'vector)
                   (remove (comp keyword? api/sexpr) children)))}))
