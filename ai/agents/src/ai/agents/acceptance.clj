(ns ai.agents.acceptance
  "Validation and normalization of structured acceptance results."
  (:require [ai.agents.text :as text]))

(declare normalize-result)

(defn normalize [value]
  (when (map? value)
    (let [passed (get value "passed")
          total (get value "total")
          results (get value "results")]
      (when (and (integer? passed) (integer? total) (<= 0 passed total 1000)
                 (sequential? results) (= (count results) total))
        (let [clean (transduce (map-indexed normalize-result)
                               (completing (fn [out result]
                                             (if result (conj out result) (reduced nil))))
                               [] results)]
          (when (and clean
                     (= passed (count (filter #(= "passed" (get % "status")) clean))))
            (array-map "passed" passed "total" total "results" clean)))))))

(def ^:private statuses #{"passed" "failed" "timed_out" "skipped"})

(defn- normalize-result [offset result]
  (let [expected (inc offset)
        index (get result "index")
        status (get result "status")
        command (get result "command")]
    (when (and (map? result) (integer? index) (= index expected)
               (statuses status) (string? command)
               (not (empty? command)) (<= (text/code-point-count command) 4000))
      (array-map "index" expected "status" status "command" command))))
