(ns agent.analytics.kits
  "Model, kit and work telemetry summaries for agent analytics."
  (:require [agent.state :as state]
            [agent.usage :as usage]
            [agent.value :as value]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered]))

(declare credit-run enrich-runs kit-suggestions kit-version-rows model-kit-rows work-rows)

(defn percentile [values pct]
  (when (seq values)
    (let [s (vec (sort values))
          n (count s)
          idx (min (dec n)
                   (max 0 (long (value/round (* (dec n) (double pct))))))]
      (nth s (int idx)))))

(defn event-kits
  "Kit names on a start event, as a deduplicated vector."
  [e]
  (let [raw (get e "kit")]
    (cond
      (sequential? raw) (vec (distinct (keep value/present raw)))
      (string? raw) (vec (distinct (keep value/present (str/split raw #","))))
      :else [])))

(defn kit-versions
  "Kit version hashes from a start event's optional `kit_version` map."
  [e]
  (let [raw (get e "kit_version")]
    (if (map? raw)
      (into (ordered/ordered-map)
            (for [[kit version] raw
                  :when (and (value/present kit) (value/present version))]
              [kit version]))
      (ordered/ordered-map))))

(defn check-group
  "The check an id belongs to: what comes before its first colon, else the id."
  [id]
  (let [s (str id)
        i (.indexOf s ":")]
    (if (neg? i) s (subs s 0 i))))

(defn summarize-kits
  "Per-kit summary (`kits`), one row per kit, from raw run records and grades."
  [runs grades]
  (let [stats
        (reduce
         (fn [m [_name run]]
           (let [rep (:report run)
                 kc (when (map? rep) (get rep "kit_checks"))
                 [done total] (when (sequential? kc) kc)
                 checked? (and (number? done) (number? total))
                 b (let [raw (when (map? rep) (get rep "kit_bounces"))]
                     (if (integer? raw) raw 0))]
             (reduce
              (fn [m kit]
                (let [r (get m kit {:runs 0 :passed 0 :checked 0 :bounces 0})
                      r (-> r (update :runs inc) (update :bounces + b))]
                  (assoc m kit (if checked?
                                 (-> r
                                     (update :checked inc)
                                     (update :passed + (if (== done total) 1 0)))
                                 r))))
              m (:kits run))))
         (ordered/ordered-map)
         runs)
        graded
        (reduce
         (fn [m [name grade]]
           (reduce
            (fn [m kit]
              (update m kit (fn [counts]
                              (update (or counts (ordered/ordered-map))
                                      grade (fnil inc 0)))))
            m
            (:kits (get runs name))))
         {}
         grades)]
    (vec
     (for [kit (sort (keys stats))]
       (let [r (get stats kit)
             gr (or (get graded kit) (ordered/ordered-map))
             graded-total (reduce + 0 (vals gr))
             pass-pct (when (pos? graded-total)
                        (value/round (/ (* 100.0 (get gr "pass" 0)) graded-total) 1))]
         (state/omap
          "kit" kit
          "runs" (:runs r)
          "grades" gr
          "pass_pct" pass-pct
          "passed" (:passed r)
          "checked" (:checked r)
          "bounces" (:bounces r)))))))

(defn analyze
  "Kit and work summaries. `runs` are raw run records by name, `grades` grade by run name,
  `prices` a fn of [agent model], `roles` the roles.json map.
  Returns the enriched credited runs and the new stats tables."
  [runs grades prices roles]
  (let [enriched (enrich-runs runs grades)
        credited-grades (into {}
                              (keep (fn [[name run]]
                                      (when (and (:grade-included? run) (:grade run))
                                        [name (:grade run)])))
                              enriched)
        old-kits (summarize-kits runs credited-grades)
        uncredited (count (for [[name _run] runs
                                :when (and (contains? grades name)
                                           (not (get-in enriched [name :grade-included?])))]
                            name))]
    {:kits old-kits
     :runs enriched
     :model-kits (model-kit-rows enriched prices)
     :kit-versions (kit-version-rows enriched)
     :work (work-rows enriched)
     :uncredited-grades uncredited
     :suggestions (kit-suggestions enriched roles)}))

;; ---------------------------------------------------------------------------
;; Crediting

(defn- split-model
  "[agent model]; a colon after a slash belongs to the model (`ollama/qwen3:32b`)."
  [id]
  (if-let [[_ agent model] (re-matches #"([^:/]+):(.*)" (str id))]
    [agent model]
    [nil (str id)]))

(defn- bare-id [id]
  (second (split-model id)))

(defn- full-model [start-model bare known]
  (let [[start-agent _] (split-model start-model)
        known-full (get known bare)
        same-agent (when start-agent
                     (first (sort (filter #(= (first (split-model %)) start-agent) known-full))))]
    (cond
      (= (bare-id start-model) bare) start-model
      same-agent same-agent
      (= 1 (count known-full)) (first known-full)
      start-agent (str start-agent ":" bare)
      :else bare)))

(defn- run-work [run]
  (or (:work-correction run) (:work run)))

(defn- credit-run [run known]
  (let [work (run-work run)
        models (when (map? work) (get work "models"))
        counts (if (map? models)
                 (into {}
                       (for [[model n] models
                             :when (and (value/present model) (number? n) (pos? n))]
                         [(bare-id model) n]))
                 {})
        total (reduce + 0.0 (vals counts))]
    (if (map? models)
      (let [winner (when (pos? total)
                     (->> counts
                          (filter (fn [[_ n]] (>= (* 5.0 (double n)) (* 4.0 total))))
                          (sort-by (fn [[model n]] [(- (double n)) model]))
                          first))]
        (if winner
          {:model (full-model (:model run) (first winner) known)
           :grade? true}
          {:model (:model run)
           :grade? false}))
      {:model (:model run)
       :grade? true})))

(defn- enrich-runs [runs grades]
  (let [known (reduce (fn [m run]
                        (let [id (:model run)]
                          (if (value/present id)
                            (update m (bare-id id) (fnil conj #{}) id)
                            m)))
                      {}
                      (vals runs))]
    (reduce-kv
     (fn [out name run]
       (let [{:keys [model grade?]} (credit-run run known)
             grade (when grade? (get grades name))]
         (assoc out name (assoc run
                                :start-model (:model run)
                                :model model
                                :grade-included? grade?
                                :grade grade))))
     (ordered/ordered-map)
     runs)))

;; ---------------------------------------------------------------------------
;; Model x kit table

(defn- tally
  "Count one [passed total] pair in `[passed runs]`; a run without the pair counts in neither."
  [counts pair]
  (let [[done total] (when (sequential? pair) pair)]
    (if (and (number? done) (number? total))
      (-> counts (update 0 + (if (== done total) 1 0)) (update 1 inc))
      counts)))

(defn- run-kit-result [run]
  (let [rep (:report run)
        result (when (map? rep) (get rep "kit_result"))]
    (when (map? result) result)))

(defn- telemetry-run? [run]
  (or (some? (run-kit-result run))
      (map? (run-work run))
      (pos? (count (:versions run)))))

(defn- empty-model-kit [model kit]
  {:model model :kit kit :runs 0 :reported 0 :accept [0 0] :kit-first [0 0] :kit-final [0 0]
   :grades (ordered/ordered-map)
   :seconds [] :tokens [] :bounces 0})

(defn- add-model-kit [row run]
  (let [rep (:report run)
        grade (:grade run)
        tokens (get-in run [:tokens 0])
        bounce (let [b (when (map? rep) (get rep "kit_bounces"))]
                 (if (integer? b) b 0))]
    (cond-> (-> row
                (update :runs inc)
                (update :bounces + bounce)
                (update :accept tally (get rep "checks"))
                (update :kit-first tally (get (run-kit-result run) "first"))
                (update :kit-final tally (get rep "kit_checks")))
      (map? rep) (update :reported inc)
      (and (:grade-included? run) (contains? #{"pass" "partial" "fail"} grade))
      (update-in [:grades grade] (fnil inc 0))
      (seq (:seconds run)) (update :seconds into (:seconds run))
      (map? tokens) (update :tokens conj tokens))))

(defn- model-kit-rows [runs prices]
  (let [telemetry (filter telemetry-run? (vals runs))
        all-runs (vals runs)
        kit-runs (filter #(seq (:kits %)) telemetry)
        roles-by-model (reduce (fn [m run]
                                 (update m (:model run) (fnil conj #{}) (:role run)))
                               {}
                               kit-runs)
        rows0 (reduce
               (fn [rows run]
                 (reduce (fn [rows kit]
                           (update rows [(:model run) kit]
                                   (fn [row] (add-model-kit (or row (empty-model-kit (:model run) kit)) run))))
                         rows
                         (:kits run)))
               {}
               kit-runs)
        rows0 (if (empty? kit-runs)
                rows0
                (reduce
                 (fn [rows run]
                   (let [model (:model run)]
                     (if (contains? (get roles-by-model model #{}) (:role run))
                       (update rows [model "none"]
                               (fn [row] (add-model-kit (or row (empty-model-kit model "none")) run)))
                       rows)))
                 rows0
                 (filter #(empty? (:kits %)) all-runs)))
        rows
        (for [[[model kit] row] rows0]
          (let [n (:runs row)
                grades (:grades row)
                graded (reduce + 0 (vals grades))
                tokens (:tokens row)
                n-tokens (count tokens)
                avg-tokens (when (seq tokens)
                             (update-vals (apply merge-with + tokens)
                                          #(value/round (/ (double %) n-tokens))))
                [agent model-part] (split-model model)
                costs (keep #(usage/cost % (prices agent model-part)) tokens)
                cost-per-run (when (seq costs)
                               (value/round (/ (value/sum costs) (count costs)) 4))]
            (state/omap
             "model" model
             "kit" kit
             "runs" n
             "reported" (:reported row)
             "accept" (:accept row)
             "kit_first" (:kit-first row)
             "kit_final" (:kit-final row)
             "grades" grades
             "pass_pct" (when (pos? graded)
                          (value/round (/ (* 100.0 (get grades "pass" 0)) graded) 1))
             "p50_s" (percentile (:seconds row) 0.5)
             "token_runs" n-tokens
             "avg_tokens" avg-tokens
             "cost_per_run" cost-per-run
             "bounces" (:bounces row)
             "bounces_per_run" (if (pos? n)
                                 (value/round (/ (double (:bounces row)) n) 2)
                                 0.0))))]
    (vec (sort-by (fn [row]
                    [(get row "model")
                     (if (= "none" (get row "kit")) [1 ""] [0 (get row "kit")])])
                  rows))))

;; ---------------------------------------------------------------------------
;; Kit checks by version

(defn- item-text [item]
  (cond
    (string? item) item
    (map? item) (let [v (or (get item "check") (get item :check)
                            (get item "id") (get item :id))]
                  (when (string? v) v))
    :else nil))

(defn- new-counts []
  (ordered/ordered-map "bounced" 0 "waived" 0 "open" 0 "not_run" 0))

(defn- add-items [checks kind items]
  (reduce (fn [checks item]
            (let [id (item-text item)]
              (if (value/present id)
                (update-in checks [(check-group id) kind] (fnil inc 0))
                checks)))
          checks
          (if (sequential? items) items [])))

(defn- kit-version-rows [runs]
  (let [selected (filter #(and (seq (:kits %)) (telemetry-run? %)) (vals runs))
        rows (reduce
              (fn [rows run]
                (let [result (run-kit-result run)
                      at (let [a (:at run)] (if (number? a) a -1))]
                  (reduce
                   (fn [rows kit]
                     (let [version (or (get (:versions run) kit) "unknown")
                           row (get rows [kit version]
                                    {:kit kit :version version :runs 0 :newest at
                                     :checks (ordered/ordered-map)})]
                       (assoc rows [kit version]
                              (-> row
                                  (update :runs inc)
                                  (update :newest max at)
                                  (update :checks
                                          (fn [checks]
                                            (-> checks
                                                (add-items "bounced" (get result "bounced"))
                                                (add-items "waived" (get result "waived"))
                                                (add-items "open" (get result "open"))
                                                (add-items "not_run" (get result "not_run")))))))))
                   rows
                   (:kits run))))
              {}
              selected)]
    (vec
     (for [[_ row] (sort-by (fn [[_ row]] [(- (double (:newest row))) (:kit row) (:version row)]) rows)]
       (state/omap
        "kit" (:kit row)
        "version" (:version row)
        "runs" (:runs row)
        "checks" (into (ordered/ordered-map)
                       (for [group (sort (keys (:checks row)))
                             :let [counts (get-in row [:checks group])]]
                         [group (reduce (fn [m kind]
                                          (assoc m kind (get counts kind 0)))
                                        (new-counts)
                                        ["bounced" "waived" "open" "not_run"])])))))))

;; ---------------------------------------------------------------------------
;; Model work table

(defn- work-number [work k]
  (let [v (get work k)]
    (when (number? v) v)))

(defn- median-field [values]
  (percentile (remove nil? values) 0.5))

(defn- work-rows [runs]
  (let [by-model
        (reduce
         (fn [m run]
           (let [work (run-work run)]
             (if (map? work)
               (let [requests (work-number work "requests")
                     calls (work-number work "calls")
                     failed (work-number work "failed")
                     repeated (work-number work "repeated")
                     chars (work-number work "result_chars")
                     waits (work-number work "permission_waits")
                     cpr (when (and requests (pos? requests) (number? calls))
                           (/ (double calls) requests))
                     fail-pct (when (and calls (pos? calls) (number? failed))
                                (* 100.0 (/ (double failed) calls)))
                     rep-pct (when (and calls (pos? calls) (number? repeated))
                               (* 100.0 (/ (double repeated) calls)))]
                 (update m (:model run)
                         (fn [r]
                           (let [r (or r {:runs 0 :requests [] :calls [] :cpr []
                                          :failed [] :repeated [] :chars [] :waits []})]
                             (cond-> (update r :runs inc)
                               (some? requests) (update :requests conj requests)
                               (some? calls) (update :calls conj calls)
                               (some? cpr) (update :cpr conj cpr)
                               (some? fail-pct) (update :failed conj fail-pct)
                               (some? rep-pct) (update :repeated conj rep-pct)
                               (some? chars) (update :chars conj chars)
                               (some? waits) (update :waits conj waits))))))
               m)))
         {}
         (vals runs))]
    (vec
     (for [model (sort (keys by-model))]
       (let [r (get by-model model)
             cpr (median-field (:cpr r))
             failed (median-field (:failed r))
             repeated (median-field (:repeated r))]
         (state/omap
          "model" model
          "runs" (:runs r)
          "requests" (median-field (:requests r))
          "calls" (median-field (:calls r))
          "calls_per_request" (when (some? cpr) (value/round cpr 2))
          "failed_pct" (when (some? failed) (value/round failed 1))
          "repeated_pct" (when (some? repeated) (value/round repeated 1))
          "result_chars" (median-field (:chars r))
          "permission_waits" (median-field (:waits r))))))))

;; ---------------------------------------------------------------------------
;; Suggestions

(defn- grade-counts [counts grade]
  (let [c (or counts {:pass 0 :graded 0})]
    (-> c
        (update :graded inc)
        (cond-> (= grade "pass") (update :pass inc)))))

(defn- kit-suggestions [runs roles]
  (let [graded (filter #(and (:grade-included? %) (:grade %)) (vals runs))
        overall (reduce (fn [m run]
                          (update m (:model run) #(grade-counts % (:grade run))))
                        {}
                        graded)
        by-role-kit (reduce
                     (fn [m run]
                       (reduce (fn [m kit]
                                 (update-in m [(:role run) kit (:model run)]
                                            #(grade-counts % (:grade run))))
                               m
                               (:kits run)))
                     {}
                     (filter #(seq (:kits %)) graded))
        baseline (fn [role]
                   (let [candidate (first (get-in roles [role "agents"]))
                         c (get overall candidate)]
                     (when (and candidate (pos? (:graded c 0)))
                       (/ (double (:pass c 0)) (:graded c 0)))))]
    (vec
     (mapcat
      (fn [[role kits]]
        (let [base (baseline role)]
          (for [[kit models] (sort-by first kits)
                :let [candidates (if (some? base)
                                   (->> models
                                        (filter (fn [[_ c]]
                                                  (and (>= (:graded c) 10)
                                                       (> (/ (double (:pass c)) (:graded c)) base))))
                                        (sort-by (fn [[model c]]
                                                   [(- (double (/ (:pass c) (:graded c)))) model]))
                                        (mapv first))
                                   [])]
                :when (seq candidates)]
            (str "Add to ai/agents/roles.json: "
                 (state/json-string
                  (ordered/ordered-map role (ordered/ordered-map "kits" (ordered/ordered-map kit candidates))))))))
      (sort-by first by-role-kit)))))
