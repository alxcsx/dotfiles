(ns ai.agents.analytics.render
  "Text and summary table rendering for agent analytics."
  (:require [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [clojure.string :as str]))

(declare model-columns summary-columns kit-columns model-kit-columns kit-version-columns work-columns
         pass-text grade-text tokens-text kit-line)

(defn fmt-dur [seconds]
  (cond
    (nil? seconds) "-"
    (< seconds 60) (str (value/round seconds) "s")
    :else (str (value/round (Math/floor (/ (double seconds) 60.0))) "m")))

(defn render-text [report]
  (let [models (get report "models")
        kits (get report "kits")
        model-kits (get report "model_kits")
        kit-versions (get report "kit_versions")
        model-work (get report "model_work")
        uncredited (get report "uncredited_grades" 0)
        gate (get report "gate")
        verify (get report "verify")]
    (if (and (empty? models)
             (empty? kits)
             (empty? model-kits)
             (empty? kit-versions)
             (empty? model-work)
             (not (pos? uncredited))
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
                  pgf (grade-text (get m "grades"))]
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
                                    (str (state/value-text (get m "role")) " "
                                         (state/value-text (get m "model")) " "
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

        (when-let [by (seq (get report "kit_by"))]
          (emit! "")
          (emit! (str "Kits chosen by (runs): " (str/join ", " (for [[who n] by] (str who " " n))))))

        (when (seq kits)
          (emit! "")
          (emit! "Kits (quality: great/good/ok/poor; old: pass/partial/fail without a word; late: tokens after the first stop):")
          (emit! (format kit-columns "kit" "version" "runs" "quality" "old" "pass" "checks" "bnc" "fup"
                         "tokens" "$/run" "$/100ln" "quota/run" "late" "kept"))
          (doseq [k kits]
            (emit! (kit-line k "all"))
            (doseq [row (get k "versions")]
              (emit! (kit-line row (get row "version"))))
            (doseq [skill (get k "skills")]
              (emit! (format "      skill %s: read in %s runs, %s chars"
                             (get skill "skill")
                             (if (pos? (get skill "measured" 0))
                               (str (get skill "read") "/" (get skill "measured"))
                               "-")
                             (get skill "chars"))))))

        (when (pos? uncredited)
          (emit! "")
          (emit! (str "Grades left out (no model served 80% of requests): "
                      (state/value-text uncredited))))

        (when (seq model-kits)
          (emit! "")
          (emit! "Models x kits (passed/runs of accept[], and of the kit checks at the first and last stop):")
          (emit! (format model-kit-columns "model" "kit" "runs" "accept" "kit 1st" "kit end" "p/g/f"
                         "pass%" "p50" "tokens" "cost" "bounces"))
          (doseq [row model-kits]
            (emit! (format model-kit-columns
                           (state/value-text (get row "model"))
                           (state/value-text (get row "kit"))
                           (state/value-text (get row "runs"))
                           (pass-text (get row "accept"))
                           (pass-text (get row "kit_first"))
                           (pass-text (get row "kit_final"))
                           (grade-text (get row "grades"))
                           (if (some? (get row "pass_pct"))
                             (format "%.0f%%" (double (get row "pass_pct")))
                             "-")
                           (fmt-dur (get row "p50_s"))
                           (tokens-text (get row "avg_tokens"))
                           (if (some? (get row "cost_per_run"))
                             (format "$%.2f" (double (get row "cost_per_run")))
                             "-")
                           (format "%.2f" (double (get row "bounces_per_run" 0.0)))))))

        (when (seq kit-versions)
          (emit! "")
          (emit! "Kit checks by version (newest first):")
          (emit! (format kit-version-columns "kit" "version" "runs" "check"
                         "bounced" "waived" "open" "not_run"))
          (doseq [row kit-versions]
            (let [checks (get row "checks")]
              (if (seq checks)
                (doseq [[check counts] checks]
                  (emit! (format kit-version-columns
                                 (state/value-text (get row "kit"))
                                 (state/value-text (get row "version"))
                                 (state/value-text (get row "runs"))
                                 (state/value-text check)
                                 (state/value-text (get counts "bounced" 0))
                                 (state/value-text (get counts "waived" 0))
                                 (state/value-text (get counts "open" 0))
                                 (state/value-text (get counts "not_run" 0)))))
                (emit! (format kit-version-columns
                               (state/value-text (get row "kit"))
                               (state/value-text (get row "version"))
                               (state/value-text (get row "runs"))
                               "-" "0" "0" "0" "0"))))))

        (when (seq model-work)
          (emit! "")
          (emit! "Model work (medians per run):")
          (emit! (format work-columns "model" "runs" "req" "calls" "calls/req"
                         "fail%" "rep%" "chars" "waits"))
          (doseq [row model-work]
            (emit! (format work-columns
                           (state/value-text (get row "model"))
                           (state/value-text (get row "runs"))
                           (state/value-text (get row "requests"))
                           (state/value-text (get row "calls"))
                           (if (some? (get row "calls_per_request"))
                             (format "%.2f" (double (get row "calls_per_request")))
                             "-")
                           (if (some? (get row "failed_pct"))
                             (format "%.1f%%" (double (get row "failed_pct")))
                             "-")
                           (if (some? (get row "repeated_pct"))
                             (format "%.1f%%" (double (get row "repeated_pct")))
                             "-")
                           (state/value-text (get row "result_chars"))
                           (state/value-text (get row "permission_waits"))))))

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

(defn- pass-text [[passed runs]]
  (if (pos? (or runs 0)) (str passed "/" runs) "-"))

(defn- grade-text [grades]
  (if (seq grades)
    (str (state/value-text (get grades "pass" 0)) "/"
         (state/value-text (get grades "partial" 0)) "/"
         (state/value-text (get grades "fail" 0)))
    "-"))

(defn- tokens-text [avg]
  (if (seq avg)
    (state/value-text (long (value/sum (vals avg))))
    "-"))

(defn- kit-line
  "One row of the kit table; `-` where nothing was recorded."
  [row version]
  (let [shown (fn [v pattern] (if (some? v) (format pattern v) "-"))
        number (fn [k pattern] (shown (some-> (get row k) double) pattern))
        counts (fn [k words] (if-let [found (get row k)] (str/join "/" (map #(get found % 0) words)) "-"))
        checked (get row "checked" 0)
        quota (get row "quota_pct")]
    (format kit-columns
            (state/value-text (get row "kit"))
            (state/value-text version)
            (state/value-text (get row "runs"))
            (counts "quality" ["great" "good" "ok" "poor"])
            (counts "old_grades" ["pass" "partial" "fail"])
            (number "pass_pct" "%.0f%%")
            (if (pos? checked) (str (get row "passed") "/" checked) "-")
            (if (or (pos? checked) (pos? (get row "bounces" 0))) (str (get row "bounces")) "-")
            (number "followups_per_run" "%.1f")
            (shown (get row "median_tokens") "%d")
            (number "cost_per_run" "$%.2f")
            (number "cost_per_100_lines" "$%.2f")
            (if (seq quota) (str/join " " (for [[window pct] quota] (str window ":" pct "%"))) "-")
            (number "after_first_pct" "%.0f%%")
            (number "kept_pct" "%.0f%%"))))

(def ^:private model-columns "%-10s %-36s %4s %4s %4s %5s %5s %5s %7s %5s %5s %7s %s")
(def ^:private summary-columns "%-10s %-40s %7s %8s %7s %9s %16s")
(def ^:private kit-columns "  %-10s %-12s %4s %9s %7s %5s %6s %4s %4s %8s %6s %7s %-16s %4s %4s")
(def ^:private model-kit-columns "%-34s %-8s %4s %8s %8s %8s %7s %6s %5s %8s %7s %4s")
(def ^:private kit-version-columns "  %-10s %-12s %4s %-16s %7s %6s %6s %7s")
(def ^:private work-columns "%-34s %4s %5s %5s %8s %6s %6s %7s %5s")
