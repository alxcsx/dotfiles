(ns ai.agents.deps
  "Malli coordinates and dependency bootstrap for ai.agents.spec."
  (:require [babashka.deps :as deps]))

(def malli-coords
  '{:deps {metosin/malli {:mvn/version "0.16.4"}}})

(defn ensure-malli!
  "Load malli when the launcher did not inherit it from bb.edn; idempotent."
  []
  (when-not (try
              (boolean (requiring-resolve 'malli.core/validate))
              (catch Exception _ false))
    (deps/add-deps malli-coords)))
