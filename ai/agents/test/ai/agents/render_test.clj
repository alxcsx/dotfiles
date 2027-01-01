(ns ai.agents.render-test
  (:require [ai.agents.analytics.render :as render]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare report)

(deftest helper-behavior
  (testing "duration formatting"
    (is (= "-" (render/fmt-dur nil)))
    (is (= "0s" (render/fmt-dur 0.4)))
    (is (= "60s" (render/fmt-dur 59.6)))
    (is (= "1m" (render/fmt-dur 60)))
    (is (= "2m" (render/fmt-dur 125.5)))))

(deftest renders-new-tables-and-hides-empty-ones
  (testing "new tables"
    (let [out (with-out-str
                (render/render-text
                 (report {"uncredited_grades" 2
                          "model_kits" [{"model" "omp:m" "kit" "debunk" "runs" 2
                                         "accept" [2 2] "kit_first" [1 2]
                                         "kit_final" [2 2]
                                         "grades" {"pass" 1 "partial" 1 "fail" 0}
                                         "pass_pct" 50.0 "p50_s" 10
                                         "avg_tokens" {"input" 100 "output" 50}
                                         "cost_per_run" 0.5
                                         "bounces_per_run" 0.5}]
                          "kit_versions" [{"kit" "debunk" "version" "aaaa00000001" "runs" 2
                                           "checks" {"prose" {"bounced" 2 "waived" 1
                                                              "open" 0 "not_run" 1}}}]
                          "model_work" [{"model" "omp:m" "runs" 2 "requests" 10 "calls" 20
                                         "calls_per_request" 2.0 "failed_pct" 10.0
                                         "repeated_pct" 5.0 "result_chars" 100
                                         "permission_waits" 1}]})))]
      (is (str/includes? out "Grades left out (no model served 80% of requests): 2"))
      (is (str/includes? out "Models x kits (passed/runs of accept[]"))
      (is (str/includes? out "2/2      1/2      2/2"))
      (is (str/includes? out "Kit checks by version (newest first):"))
      (is (str/includes? out "Model work (medians per run):"))
      (is (str/includes? out "2.00"))))
  (testing "empty tables print nothing"
    (is (= "no telemetry recorded yet\n" (with-out-str (render/render-text (report {})))))
    (let [out (with-out-str
                (render/render-text
                 (report {"models" [{"role" "implement" "model" "omp:m" "started" 1 "reported" 1
                                     "done" 0 "completion_pct" 100.0 "p50_s" 5 "p95_s" 10
                                     "checked" 0 "passed" 0 "grades" {} "avg_quota_drop_pct" {}}]})))]
      (is (not (str/includes? out "Models x kits")))
      (is (not (str/includes? out "Kit checks by version")))
      (is (not (str/includes? out "Model work")))
      (is (not (str/includes? out "Grades left out"))))))

(deftest the-kit-table-shows-a-dash-for-what-is-missing
  (let [row {"kit" "debunk" "runs" 2 "grades" {} "pass_pct" nil "passed" 0 "checked" 0 "bounces" 0 "quota_pct" {}}
        out (with-out-str
              (render/render-text
               (report {"kits" [(assoc row "versions" [(assoc row "version" "v1")]
                                       "skills" [{"skill" "own/debunk" "chars" 400 "read" 0 "measured" 0}])]})))
        [_ _ total version skill] (drop-while #(not (str/starts-with? % "Kits")) (str/split-lines out))]
    (is (= ["debunk" "all" "2" "-" "-" "-" "-" "-" "-" "-" "-" "-" "-" "-" "-"]
           (str/split (str/trim total) #"\s+")))
    (is (= "v1" (second (str/split (str/trim version) #"\s+"))))
    (is (= "      skill own/debunk: read in - runs, 400 chars" skill))))

(deftest summary-shows-median-checks-and-writes
  (is (= "no delegations logged yet\n" (with-out-str (render/render-summary (report {})))))
  (let [out (with-out-str
              (render/render-summary
               (report {"models" [{"role" "implement" "model" "omp:m" "started" 2 "reported" 2
                                   "p50_s" 125 "checked" 2 "passed" 1 "write_auto" 3 "write_prompted" 1}
                                  {"role" "review" "model" "omp:n" "started" 1 "reported" 0
                                   "p50_s" nil "checked" 0 "passed" 0}]})))]
    (is (re-find #"(?m)^implement\s+omp:m\s+2\s+2\s+2m\s+1/2\s+3/1$" out))
    (is (re-find #"(?m)^review\s+omp:n\s+1\s+0\s+-\s+-\s+-$" out))))

(defn- report [more]
  (merge {"models" [] "kits" [] "model_kits" [] "kit_versions" [] "model_work" []
          "uncredited_grades" 0 "gate" {"total" 0} "verify" {"total" 0} "suggestions" []}
         more))
