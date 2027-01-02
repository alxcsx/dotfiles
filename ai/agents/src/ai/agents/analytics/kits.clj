(ns ai.agents.analytics.kits
  "Model, kit and work telemetry summaries for agent analytics. A kit is judged on
  its own runs: how good the results are, what they cost, and what made one expensive."
  (:require [ai.agents.grade :as grade]
            [ai.agents.state :as state]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered]))

(declare enrich-runs expense-suggestions kit-suggestions kit-version-rows model-kit-rows split-model work-rows
         kit-row run-at run-quota run-after-first run-skill-reads run-pool skill-rows expensive largest-cause credited)

(def min-measured-runs "Runs with a quota reading before a kit can be called expensive." 5)
(def max-median-5h-pct "Median share of the 5h window per run that is too much." 25.0)
(def max-pool-share-pct "Share of a pool's attributed burn that is too much for one kit." 40.0)
(def high-after-first-pct "Share of tokens after the first stop that points at rework." 30.0)
(def large-skill-chars "A SKILL.md this long is worth trimming." 20000)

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
  "One row per kit, each with its rows per version, from credited run records.
  `prices` is a fn of [agent model]; `kit-config` the kits.json map, which says whose
  each skill is. A value nothing was recorded for is nil."
  [runs prices kit-config]
  (let [by-kit (reduce (fn [m run]
                         (reduce (fn [m kit] (update m kit (fnil conj []) run)) m (:kits run)))
                       {}
                       (vals runs))]
    (vec
     (for [[kit kit-runs] (sort-by first by-kit)
           :let [skill-ids (get-in kit-config [kit "skills"])
                 row (fn [version selected] (kit-row kit version selected prices skill-ids))
                 versions (group-by #(get (:versions %) kit "unknown") kit-runs)
                 newest (fn [[version selected]] [(- (double (reduce max -1 (map run-at selected)))) version])]]
       (assoc (row nil kit-runs)
              "versions" (mapv (fn [[version selected]] (row version selected)) (sort-by newest versions)))))))

(defn credited-model
  "The model a run is credited to: the one that served 80% of its requests, else the one it started with."
  [start-model work]
  (:model (credited start-model work)))

(defn shared-model?
  "Whether no single model served 80% of the run's requests, so none gets the credit."
  [start-model work]
  (not (:grade-included? (credited start-model work))))

(defn analyze
  "Kit and work summaries. `runs` are raw run records by name, `grades` grade by run name,
  `prices` a fn of [agent model], `roles` the roles.json map, `kit-config` kits.json.
  Returns the enriched credited runs and the new stats tables."
  [runs grades prices roles kit-config]
  (let [enriched (enrich-runs runs grades)
        uncredited (count (for [[name _run] runs
                                :when (and (contains? grades name)
                                           (not (get-in enriched [name :grade-included?])))]
                            name))]
    {:kits (summarize-kits enriched prices kit-config)
     :runs enriched
     :model-kits (model-kit-rows enriched prices)
     :kit-versions (kit-version-rows enriched)
     :work (work-rows enriched)
     :uncredited-grades uncredited
     :suggestions (concat (expense-suggestions enriched kit-config) (kit-suggestions enriched roles))}))

;; ---------------------------------------------------------------------------
;; Crediting

(defn- credited [start-model work]
  (get (enrich-runs {"run" {:model start-model :work work}} {}) "run"))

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
  (let [kit-runs (filter #(and (seq (:kits %)) (telemetry-run? %)) (vals runs))
        rows (reduce
              (fn [rows run]
                (reduce (fn [rows kit]
                          (update rows [(:model run) kit]
                                  (fn [row] (add-model-kit (or row (empty-model-kit (:model run) kit)) run))))
                        rows
                        (:kits run)))
              {}
              kit-runs)
        rows
        (for [[[model kit] row] rows]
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
    (vec (sort-by (juxt #(get % "model") #(get % "kit")) rows))))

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
                      at (run-at run)]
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
             ;; claude and agy send only skill reads: nothing to show here.
             (if (and (map? work) (some #(work-number work %) ["requests" "calls" "result_chars"]))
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
            (str "Add to overrides/ai/agents/config/roles.json: "
                 (state/json-string
                  (ordered/ordered-map role (ordered/ordered-map "kits" (ordered/ordered-map kit candidates))))))))
      (sort-by first by-role-kit)))))

;; ---------------------------------------------------------------------------
;; Per-kit rows

(defn- run-at
  "When a run started; -1 for a journal that does not say."
  [run]
  (let [at (:at run)]
    (if (number? at) at -1)))

(defn- median [values]
  (percentile values 0.5))

(defn- rounded
  ([x] (rounded x 1))
  ([x places] (when x (value/round (double x) places))))

(defn- percent [part whole]
  (when (and whole (pos? whole))
    (rounded (/ (* 100.0 part) whole))))

(defn- mean [values places]
  (when (seq values)
    (rounded (/ (value/sum values) (count values)) places)))

(defn- counts-of
  "{word n} over `words`, or nil when none of `values` is one of them."
  [words values]
  (let [found (frequencies (filter (set words) values))]
    (when (seq found)
      (into (ordered/ordered-map) (for [word words] [word (get found word 0)])))))

(defn- run-quota
  "{window drop-pct} of a run that shared its pool with no other."
  [run]
  (into {} (for [[window drops] (:quota-drops run) :when (seq drops)] [window (first drops)])))

(defn- run-pool [run]
  (value/present (:pool run)))

(defn- run-after-first
  "[tokens after the first stop, all tokens], when both are known."
  [run]
  (let [tokens (get-in run [:tokens 0])
        at-first (usage/normalize (get (run-kit-result run) "first_tokens"))]
    (when (and tokens at-first)
      (let [total (usage/token-count tokens)]
        [(max 0 (- total (usage/token-count at-first))) total]))))

(defn- after-first-pct [runs]
  (let [pairs (keep run-after-first runs)]
    (percent (value/sum (map first pairs)) (value/sum (map second pairs)))))

(defn- run-skill-reads
  "{skill chars} of the reads seen in a run; nil when they could not be seen."
  [run]
  (let [skills (or (get (:work-correction run) "skills") (get (:work run) "skills"))]
    (when (map? skills) skills)))

(defn- skill-rows
  "Per skill the runs started with: how many of those whose reads are known read it, and its size."
  [runs skill-ids]
  (let [offered (for [run (sort-by run-at runs)
                      [id chars] (:kit-skills run)
                      :when (or (nil? skill-ids) (some #{id} skill-ids))]
                  [id chars run])]
    (vec
     (for [[id seen] (sort-by first (group-by first offered))
           :let [folder (last (str/split id #"/"))
                 known (keep (fn [[_ _ run]] (run-skill-reads run)) seen)]]
       (state/omap
        "skill" id
        "chars" (second (last seen))
        "read" (count (filter #(pos? (or (get % id) (get % folder) 0)) known))
        "measured" (count known))))))

(defn- run-cost [run prices]
  (when-let [tokens (get-in run [:tokens 0])]
    (let [[agent model] (split-model (:model run))]
      (usage/cost tokens (prices agent model)))))

(defn- run-lines [run]
  (let [lines (get (get (:report run) "change") "lines")]
    (when (nat-int? lines) lines)))

(defn- cost-per-100-lines [runs prices]
  (let [pairs (keep (fn [run]
                      (let [cost (run-cost run prices)
                            lines (run-lines run)]
                        (when (and cost lines) [cost lines])))
                    runs)
        lines (reduce + 0 (map second pairs))]
    (when (pos? lines)
      (rounded (/ (* 100.0 (value/sum (map first pairs))) lines) 4))))

(defn- kit-row [kit version runs prices skill-ids]
  (let [reports (keep #(let [rep (:report %)] (when (map? rep) rep)) runs)
        checks (keep (fn [rep]
                       (let [[done total] (let [c (get rep "kit_checks")] (when (sequential? c) c))]
                         (when (and (number? done) (number? total)) (== done total))))
                     reports)
        graded (filter #(and (:grade-included? %) (:grade %)) runs)
        grades (into (ordered/ordered-map) (frequencies (map :grade graded)))
        ;; Runs from before follow-ups were journaled cannot say they had none.
        followed (filter #(or (:kit-skills %) (:followups %)) runs)
        tokens (keep #(get-in % [:tokens 0]) runs)
        fates (filter (fn [[_ added]] (pos? added)) (keep :fate runs))
        quotas (map run-quota runs)]
    (state/omap
     "kit" kit
     "version" version
     "runs" (count runs)
     "grades" grades
     "pass_pct" (percent (get grades "pass" 0) (count graded))
     "quality" (counts-of grade/quality-words (map :quality graded))
     "old_grades" (counts-of grade/buckets (map :grade (remove :quality graded)))
     "passed" (count (filter true? checks))
     "checked" (count checks)
     "bounces" (reduce + 0 (keep #(let [b (get % "kit_bounces")] (when (integer? b) b)) reports))
     "followups_per_run" (when (seq followed)
                           (rounded (/ (reduce + 0.0 (keep :followups followed)) (count followed)) 2))
     "median_tokens" (median (map usage/token-count tokens))
     "cost_per_run" (mean (keep #(run-cost % prices) runs) 4)
     "cost_per_100_lines" (cost-per-100-lines runs prices)
     "quota_pct" (into (ordered/ordered-map)
                       (for [window (sort (distinct (mapcat keys quotas)))]
                         [window (rounded (median (keep #(get % window) quotas)))]))
     "after_first_pct" (after-first-pct runs)
     "kept_pct" (percent (reduce + 0 (map first fates)) (reduce + 0 (map second fates)))
     "skills" (skill-rows runs skill-ids))))

;; ---------------------------------------------------------------------------
;; Expensive kits

(defn- largest-cause
  "What most plausibly made these runs expensive."
  [runs skill-ids]
  (let [late (after-first-pct runs)
        skills (skill-rows runs skill-ids)
        unread (first (sort-by #(- (get % "chars")) (filter #(and (pos? (get % "measured")) (zero? (get % "read"))) skills)))
        large (first (sort-by #(- (get % "chars")) (filter #(>= (get % "chars") large-skill-chars) skills)))]
    (cond
      (and late (>= late high-after-first-pct)) (str late "% of its tokens come after the first stop")
      unread (str "skill " (get unread "skill") " (" (get unread "chars") " chars) is never read")
      large (str "skill " (get large "skill") " is large (" (get large "chars") " chars)")
      :else (str "the model (" (key (apply max-key val (frequencies (map :model runs)))) ")"))))

(defn- expensive
  "[rank amount text] for each way `runs`, of one kit on one pool, cost too much."
  [pool runs totals]
  (let [measured (filter #(seq (run-quota %)) runs)
        session (keep #(get (run-quota %) "5h") measured)]
    (concat
     (when (>= (count session) min-measured-runs)
       (let [typical (rounded (median session))]
         (when (>= typical max-median-5h-pct)
           [[1 typical (str "median " typical "% of the 5h window per run over " (count session) " runs")]])))
     (for [window (sort (distinct (mapcat (comp keys run-quota) measured)))
           :let [drops (keep #(get (run-quota %) window) measured)
                 share (percent (value/sum drops) (get totals [pool window] 0))]
           :when (and share (>= (count drops) min-measured-runs) (>= share max-pool-share-pct))]
       [0 share (str share "% of the pool's attributed " window " burn over " (count drops) " runs")]))))

(defn- expense-suggestions
  "One line per kit that costs too much, naming its worst pool."
  [runs kit-config]
  (let [totals (reduce (fn [m run]
                         (reduce-kv (fn [m window drop] (update m [(run-pool run) window] (fnil + 0.0) drop))
                                    m
                                    (run-quota run)))
                       {}
                       (vals runs))
        by-kit (reduce (fn [m run]
                         (reduce (fn [m kit] (update-in m [kit (run-pool run)] (fnil conj []) run)) m (:kits run)))
                       {}
                       (filter run-pool (vals runs)))]
    (vec
     (for [[kit pools] (sort-by first by-kit)
           :let [found (for [[pool selected] (sort-by first pools)
                             [rank amount text] (expensive pool selected totals)]
                         {:rank [rank amount] :pool pool :text text :runs selected})]
           :when (seq found)
           :let [{:keys [pool text] :as worst} (last (sort-by :rank found))]]
       (str "Kit " kit " is expensive on " pool ": " text "; largest cause: "
            (largest-cause (:runs worst) (get-in kit-config [kit "skills"])))))))
