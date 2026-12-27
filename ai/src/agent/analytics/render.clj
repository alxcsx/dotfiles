(ns agent.analytics.render
  "Text and summary table rendering for agent analytics."
  (:require [agent.state :as state]
            [agent.text :as text]
            [agent.value :as value]
            [clojure.string :as str]))

(declare model-columns summary-columns kit-columns)

(defn fmt-dur [seconds]
  (cond
    (nil? seconds) "-"
    (< seconds 60) (str (value/round seconds) "s")
    :else (str (value/round (Math/floor (/ (double seconds) 60.0))) "m")))

(defn render-text [report]
  (let [models (get report "models")
        kits (get report "kits")
        gate (get report "gate")
        verify (get report "verify")]
    (if (and (empty? models)
             (empty? kits)
             (not (pos? (get gate "total" 0)))
             (not (pos? (get verify "total" 0))))
      (println "no telemetry recorded yet")
      (let [lines (atom [])
            emit! (fn [s] (swap! lines conj s))]
        (when (seq models)
          (emit! (format model-columns "role" "model" "run" "rep" "end" "comp"
                         "p50" "p95" "checks" "turns" "acc" "p/g/f" "burn"))
          (doseq [m models]
            (let [checks (if (pos? (get m "checked" 0))
                           (str (state/value-text (get m "passed")) "/" (state/value-text (get m "checked")))
                           "-")
                  turns-str (if (some? (get m "avg_turns"))
                              (state/value-text (get m "avg_turns"))
                              "-")
                  acc (if (some? (get m "avg_accept_s"))
                        (str (state/value-text (get m "avg_accept_s")) "s")
                        "-")
                  burn (let [items (sort-by key (get m "avg_quota_drop_pct"))]
                         (if (seq items)
                           (str/join ", "
                                     (for [[w v] items]
                                       (str (state/value-text w) ":" (state/value-text v) "%")))
                           "-"))
                  gr (get m "grades")
                  pgf (if (seq gr)
                        (str (state/value-text (get gr "pass" 0)) "/"
                             (state/value-text (get gr "partial" 0)) "/"
                             (state/value-text (get gr "fail" 0)))
                        "-")]
              (emit! (format model-columns
                             (state/value-text (get m "role"))
                             (state/value-text (get m "model"))
                             (state/value-text (get m "started"))
                             (state/value-text (get m "reported"))
                             (state/value-text (get m "done"))
                             (format "%.0f%%" (double (get m "completion_pct")))
                             (fmt-dur (get m "p50_s")) (fmt-dur (get m "p95_s"))
                             checks turns-str acc pgf burn)))))

        (let [rated (filter #(some? (get % "quality_pct")) models)]
          (when (seq rated)
            (emit! "")
            (emit! "Quality ranking by role (reviewer/orchestrator grade; pass%, n graded):")
            (doseq [role (sort (set (map #(get % "role") rated)))]
              (doseq [m (sort-by #(- (double (get % "quality_pct")))
                                 (filter #(= role (get % "role")) rated))]
                (emit! (format "  %-10s %-36s %5.0f%%  n=%s"
                               (state/value-text role)
                               (state/value-text (get m "model"))
                               (double (get m "quality_pct"))
                               (state/value-text (reduce + 0 (vals (get m "grades"))))))))))

        (let [pool-burn (get report "pool_burn_pct")]
          (when (seq pool-burn)
            (emit! "")
            (emit! "Quota burned per pool (sum of drops across probes):")
            (doseq [[pool wins] pool-burn]
              (emit! (format "  %-8s %s" (state/value-text pool)
                             (str/join ", "
                                       (for [[w v] wins]
                                         (str (state/value-text w) ":" (state/value-text v) "%"))))))))

        (let [attributed (get report "attributed_burn_pct")]
          (when (seq attributed)
            (emit! "Attributed to delegated runs (start->report, runs sharing a pool excluded):")
            (doseq [[model wins] attributed]
              (emit! (format "  %-36s %s" (state/value-text model)
                             (str/join ", "
                                       (for [[w v] wins]
                                         (str (state/value-text w) ":" (state/value-text v) "%"))))))))

        (let [bad (filter #(or (pos? (get % "exited" 0))
                               (pos? (get % "abandoned" 0)))
                          models)]
          (when (seq bad)
            (emit! (str "Exited without report / abandoned: "
                        (str/join ", "
                                  (for [m bad]
                                    (str (state/value-text (get m "model")) " "
                                         (state/value-text (get m "exited")) "/"
                                         (state/value-text (get m "abandoned")))))))))

        (when (pos? (get gate "total" 0))
          (emit! "")
          (emit! (str "Gate friction: " (state/value-text (get gate "total")) " events ("
                      (state/value-text (get gate "denied")) " denied, "
                      (state/value-text (get gate "allowed")) " allowed, "
                      (state/value-text (get gate "trusted" 0)) " of them trusted tools, "
                      (state/value-text (get gate "total_wait_s")) "s waited, avg "
                      (state/value-text (get gate "avg_wait_s")) "s, max "
                      (state/value-text (get gate "max_wait_s")) "s)"))
          (doseq [item (take 5 (get gate "top"))]
            (emit! (str "  " (state/value-text (get item "count")) "x ["
                        (state/value-text (get item "decision")) "] "
                        (state/value-text (get item "client")) " "
                        (state/value-text (get item "tool")) ": "
                        (text/first-n (get item "reason") 90))))
          (doseq [item (get gate "reviews")]
            (emit! (str "  review: " (state/value-text (get item "count")) "x "
                        (state/value-text (get item "tag")) " " (state/value-text (get item "decision")))))
          (doseq [item (get gate "bursty")]
            (emit! (str "  burst: " (state/value-text (get item "name")) " ran "
                        (state/value-text (get item "count")) "x "
                        (state/value-text (get item "tool"))))))

        (when (seq kits)
          (emit! "")
          (emit! "Kits:")
          (emit! (format kit-columns "kit" "runs" "pass" "checks" "bounces"))
          (doseq [k kits]
            (let [pass (if (some? (get k "pass_pct"))
                         (format "%.0f%%" (double (get k "pass_pct")))
                         "-")
                  checks (if (pos? (get k "checked" 0))
                           (str (state/value-text (get k "passed")) "/" (state/value-text (get k "checked")))
                           "-")]
              (emit! (format kit-columns
                             (state/value-text (get k "kit"))
                             (state/value-text (get k "runs"))
                             pass
                             checks
                             (state/value-text (get k "bounces" 0)))))))

        (when (pos? (get verify "total" 0))
          (emit! "")
          (emit! (str "Verify runs: " (state/value-text (get verify "passed")) "/"
                      (state/value-text (get verify "total")) " passed (avg "
                      (state/value-text (get verify "avg_s")) "s)")))

        (when (seq (get report "suggestions"))
          (emit! "")
          (emit! "Choke points & suggestions:")
          (doseq [s (get report "suggestions")]
            (emit! (str "  - " s))))

        (doseq [line @lines] (println line))))))

(defn render-summary [report]
  (let [models (get report "models")]
    (if (empty? models)
      (println "no delegations logged yet")
      (do
        (println (format summary-columns "role" "model" "started" "reported"
                         "median" "checks ok" "writes(auto/ask)"))
        (doseq [m models]
          (let [p50 (get m "p50_s")
                median (if (some? p50)
                         (str (value/div-floor (long p50) 60) "m")
                         "-")
                checks (if (pos? (get m "checked" 0))
                         (str (state/value-text (get m "passed")) "/" (state/value-text (get m "checked")))
                         "-")
                wa (get m "write_auto" 0)
                wp (get m "write_prompted" 0)
                writes (if (or (pos? wa) (pos? wp))
                         (str (state/value-text wa) "/" (state/value-text wp))
                         "-")]
            (println (format summary-columns
                             (state/value-text (get m "role"))
                             (state/value-text (get m "model"))
                             (state/value-text (get m "started"))
                             (state/value-text (get m "reported"))
                             median checks writes))))))))

(def ^:private model-columns "%-10s %-36s %4s %4s %4s %5s %5s %5s %7s %5s %5s %7s %s")
(def ^:private summary-columns "%-10s %-40s %7s %8s %7s %9s %16s")
(def ^:private kit-columns "  %-12s %4s %6s %7s %7s")
