(ns ai.agents.analytics
  "Analyze agent delegation history, gate friction, quota burn, and choke points."
  (:require [ai.agents.analytics.kits :as kits]
            [ai.agents.analytics.milestones :as milestones]
            [ai.agents.analytics.ranking :as ranking]
            [ai.agents.analytics.render :as render]
            [ai.agents.disabled :as disabled]
            [ai.agents.grade :as grade]
            [ai.agents.models :as models]
            [ai.agents.proc :as proc]
            [ai.agents.quota :as quota]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered]))

(declare analyze rank load-events in-time-order sync-remote append-missing! cli-error record-event most-common model-pool
         aggregate-runs summarize-models summarize-gates summarize-verifies attributed-burn build-suggestions)

(def ^:private default-days "Older runs say little about today's models; --days 0 reads everything." 30.0)
;; Models that launch tests ask for because they do not exist.
(def ^:private fake-model-re #"smoke-missing|does-not-exist")

;; ---------------------------------------------------------------------------
;; CLI

(defn- parse-args
  "Options from argv, as `--flag value` or `--flag=value`, or {:error message}."
  [argv]
  (loop [[arg & more] argv, opts {}]
    (if-not arg
      opts
      (let [[_ flag value] (re-matches #"(--[a-z]+)(?:=(.*))?" arg)]
        (case flag
          ("--json" "--summary" "--milestones" "--ranking")
          (if value
            {:error (str flag " takes no value")}
            (recur more (assoc opts (keyword (subs flag 2)) true)))
          ("--sync" "--days")
          (let [value (or value (first more))
                more (if (= arg flag) (rest more) more)]
            (cond
              (str/blank? value) {:error (str flag " requires " (if (= "--sync" flag) "user@host" "a number"))}
              (str/starts-with? value "--") {:error (str flag " requires " (if (= "--sync" flag) "user@host" "a number"))}
              (= "--sync" flag) (recur more (assoc opts :sync value))
              ;; The upper bound also refuses NaN and Infinity.
              (<= 0 (or (parse-double value) -1) Double/MAX_VALUE) (recur more (assoc opts :days (parse-double value)))
              :else {:error (str "--days requires a number from 0 up, got " value)}))
          {:error (str "unknown argument " arg)})))))

(defn run-cli [argv env]
  (let [{:keys [error sync days] :or {days default-days} :as opts} (parse-args argv)
        rc (cond
             error (cli-error error)
             sync (sync-remote env sync)
             :else 0)]
    (if-not (zero? rc)
      rc
      (let [events (load-events env days)
            report (cond
                     (:milestones opts) (milestones/analyze events)
                     (:ranking opts) (rank env events days)
                     :else (analyze env events days))]
        (cond
          (or (:json opts) (:ranking opts)) (println (state/json-pretty report))
          (:milestones opts) (milestones/render report)
          (:summary opts) (render/render-summary report)
          :else (render/render-text report))
        0))))

(defn -main [& args]
  (let [code (run-cli (vec args) (into {} (System/getenv)))]
    (when-not (zero? code)
      (System/exit code))))

;; ---------------------------------------------------------------------------
;; Paths and log loading

(defn history-path [env]
  (state/analytics-history-path env))

(defn load-events
  "Read history.jsonl lines in time order, skipping malformed JSON lines, old events and launches of fake models."
  ([env] (load-events env nil))
  ([env days]
   (let [path (history-path env)
         lines (try (text/split-lines-or-empty (slurp path))
                    (catch Exception _ []))
         cutoff (when (and (number? days) (not (zero? days)))
                  (- (proc/now-seconds) (* (double days) 86400.0)))]
     (in-time-order
      (reduce
       (fn [events line]
        ;; read-journal would also discard valid non-object JSON values.
         (let [e (state/parse-json line ::invalid)
               at (get e "at")]
           (if (or (= e ::invalid)
                   (and (= "start" (get e "event")) (re-find fake-model-re (str (get e "model"))))
                   (and (some? cutoff) (or (not (number? at)) (< at cutoff))))
             events
             (conj events e))))
       []
       lines)))))

(defn- in-time-order
  "Sort `records` by \"at\": sync appends older lines after newer ones. One without a time
  stays behind the record it follows."
  [records]
  (->> records
       (reductions (fn [[at] record]
                     (let [own (get record "at")] [(if (number? own) own at) record]))
                   [##-Inf nil])
       rest
       (sort-by first)
       (mapv second)))

(defn quota-history
  "Quota burn per pool and window from agent-quota's time series
  (rises are resets and ignored). Accounts (codex:<account>) add up in their pool's row;
  the plain row, a copy of the account with most left, counts only in samples without accounts."
  ([env] (quota-history env nil))
  ([env days]
   (let [path (fs/path (fs/parent (history-path env)) "quota-history.jsonl")
         cutoff (when (and (number? days) (not (zero? days)))
                  (- (proc/now-seconds) (* (double days) 86400.0)))
         ;; Unlike read-journal, one malformed line invalidates the series.
         samples (try
                   (in-time-order (into [] (comp (remove str/blank?) (map state/parse-json!))
                                        (text/split-lines-or-empty (slurp (str path)))))
                   (catch Exception _ ::invalid))]
     (if (= samples ::invalid)
       (ordered/ordered-map)
       (let [last-seen (atom {})
             burn (atom {})]
         (doseq [sample samples
                 :let [at (get sample "at")
                       pools (get sample "windows")]
                 :when (and (map? pools)
                            (if (some? cutoff)
                              (and (number? at) (>= at cutoff))
                              (not (and (number? at) (neg? at)))))
                 :let [with-accounts (set (keep #(second (re-matches #"([^:]+):.+" (str %))) (keys pools)))]
                 [pool windows] pools
                 :when (and (sequential? windows) (not (contains? with-accounts pool)))
                 w windows
                 :when (sequential? w)
                 :let [left (nth w 1 nil)]
                 :when (number? left)]
           (let [key [pool (nth w 0)]
                 previous (get @last-seen key)]
             (when (and (some? previous) (< left previous))
               (swap! burn update [(first (str/split (str pool) #":")) (nth w 0)] (fnil + 0.0) (* (- previous left) 100.0)))
             (swap! last-seen assoc key left)))
         (reduce
          (fn [out [[pool win] v]]
            (let [wins (get out pool (ordered/ordered-map))]
              (assoc out pool (assoc wins win (value/round v 1)))))
          (ordered/ordered-map)
          (sort-by first @burn)))))))

;; ---------------------------------------------------------------------------
;; Analysis

(defn percentile [values pct]
  (kits/percentile values pct))

(defn analyze
  ([env events] (analyze env events nil))
  ([env events days]
   (let [{:keys [runs grades qualities gates verifies]}
         (reduce record-event {:started {} :runs (ordered/ordered-map)
                               :grades (ordered/ordered-map) :qualities {}
                               :gates [] :verifies []}
                 events)
         config (fn [file]
                  (try
                    (state/parse-json! (slurp (state/join-path (state/module-dir) "config" file)))
                    (catch Exception _ {})))
         runs (reduce-kv (fn [runs name quality]
                           (if (contains? runs name) (assoc-in runs [name :quality] quality) runs))
                         runs
                         qualities)
         kit-analysis (kits/analyze runs grades
                                    (partial models/prices (models/catalog env))
                                    (config "roles.json")
                                    (config "kits.json"))
         credited (:runs kit-analysis)
         owner (into {} (map (fn [[name run]] [name [(:role run) (:model run)]])) credited)
         grades-credited (into {} (keep (fn [[name run]]
                                          (when (and (:grade-included? run) (some? (:grade run)))
                                            [name (:grade run)])))
                               credited)
         runs-agg (aggregate-runs credited)
         models (summarize-models owner runs-agg grades-credited)
         gate-summary (summarize-gates gates)
         verify-summary (summarize-verifies verifies)]
     (state/omap
      "attributed_burn_pct" (attributed-burn runs-agg)
      "pool_burn_pct" (quota-history env days)
      "models" models
      "kits" (:kits kit-analysis)
      "kit_by" (into (sorted-map) (frequencies (keep :kit-by (vals runs))))
      "uncredited_grades" (:uncredited-grades kit-analysis)
      "model_kits" (:model-kits kit-analysis)
      "kit_versions" (:kit-versions kit-analysis)
      "model_work" (:work kit-analysis)
      "gate" gate-summary
      "verify" verify-summary
      "suggestions" (vec (concat (build-suggestions models gate-summary)
                                 (:suggestions kit-analysis)))))))

(defn rank
  "Roles, scored models and kits for the Herdr Models panel (`--ranking`, always JSON)."
  [env events days]
  (let [bin-dir (state/tool-bin-dir)
        config #(state/parse-json! (slurp (state/join-path (state/module-dir) "config" %)))
        report (analyze env (ranking/across-roles events) days)]
    (assoc (ranking/build (config "roles.json") (disabled/entries bin-dir)
                          (partial models/prices (models/catalog env))
                          (get report "models"))
           "kits" (ranking/kits (config "kits.json") (get report "kits")))))

;; ---------------------------------------------------------------------------
;; Sync over SSH

(defn sync-remote [env remote]
  (let [state-dir (fs/parent (history-path env))
        _ (fs/create-dirs state-dir)]
    (loop [fnames ["history.jsonl" "quota-history.jsonl"]]
      (if (empty? fnames)
        0
        (let [fname (first fnames)
              local (fs/path state-dir fname)
              result (proc/run-process
                      {:cmd ["ssh" (str remote)
                             (str "cat .local/state/agents/" fname " 2>/dev/null || true")]
                       :in :inherit
                       :out :string
                       :err :string}
                      30000)
              rc (:exit result)]
          (if-not (zero? rc)
            (do
              (binding [*out* *err*]
                (println (str "agent-analytics: sync failed for " remote ":" fname ": "
                              (str/trim (:err result)))))
              rc)
            (let [added (append-missing! (str local) (text/split-lines-or-empty (:out result)))]
              (println (str "synced " fname ": " added " new lines"))
              (recur (rest fnames)))))))))

(defn- append-missing!
  "Append the lines of `remote` that the journal at `path` lacks and return how many.
  Appending, never replacing the file, keeps what running agents add meanwhile."
  [path remote]
  (let [text (if (fs/exists? path) (slurp path) "")
        missing (into [] (comp (remove (set (text/split-lines-or-empty text)))
                               (remove str/blank?)
                               (distinct))
                      remote)]
    (when (seq missing)
      (spit path (str (when-not (or (empty? text) (str/ends-with? text "\n")) "\n")
                      (str/join "\n" missing) "\n")
            :append true :encoding "UTF-8"))
    (count missing)))

;; ---------------------------------------------------------------------------
;; Enrichment summaries

(defn- summarize-models [owner runs grades]
  (let [graded (reduce (fn [graded [name grade]]
                         (if-let [k (get owner name)]
                           (update graded k (fn [counts]
                                              (update (or counts (ordered/ordered-map))
                                                      grade (fnil inc 0))))
                           graded))
                       {} grades)]
    (vec
     (for [[role model :as k] (sort (keys runs))]
       (let [r (get runs k)
             started-n (:started r)
             reported (:reported r)
             done (:done r)
             exited (:exited r)
             comp (if (pos? started-n)
                    (value/round (/ (* 100.0 reported) started-n) 1)
                    0.0)
             turns (:turns r)
             avg-turns (when (seq turns)
                         (let [total (value/sum turns)]
                           (value/round (/ (double total) (count turns)) 1)))
             tokens (:tokens r)
             accept (:accept-s r)
             avg-accept (when (seq accept)
                          (let [total (value/sum accept)]
                            (value/round (/ (double total) (count accept)) 1)))
             quota-drops (:quota-drops r)
             q-summary (reduce
                        (fn [m [win vals]]
                          (if (seq vals)
                            (let [total (value/sum vals)]
                              (assoc m win (value/round (/ total (count vals)) 2)))
                            m))
                        (ordered/ordered-map)
                        quota-drops)
             counter (get graded k)
             grades-out (or counter (ordered/ordered-map))
             graded-total (reduce + 0 (vals grades-out))
             quality (when (seq grades-out)
                       (value/round (/ (* 100.0 (get grades-out "pass" 0))
                                       graded-total)
                                    1))
             abandoned (- started-n reported done exited)]
         (state/omap
          "role" role
          "model" model
          "started" started-n
          "reported" reported
          "done" done
          "exited" exited
          "grades" grades-out
          "quality_pct" quality
          "abandoned" abandoned
          "scope_violations" (:scope-out r)
          "scope_checked" (:scoped r)
          "stale_quota_reports" (:stale r)
          "shared_quota_reports" (:quota-shared r)
          "routed" (:routed r)
          "completion_pct" comp
          "p50_s" (percentile (:seconds r) 0.50)
          "p95_s" (percentile (:seconds r) 0.95)
          "passed" (:passed r)
          "checked" (:checked r)
          "avg_turns" avg-turns
          "token_runs" (count tokens)
          "avg_tokens" (when (seq tokens)
                         (update-vals (apply merge-with + tokens) #(value/round (/ (double %) (count tokens)))))
          "avg_accept_s" avg-accept
          "avg_quota_drop_pct" q-summary
          "write_auto" (:write-auto r)
          "write_prompted" (:write-prompted r)
          "write_blocked" (:write-blocked r)))))))

(defn- attributed-burn [runs]
  (let [pools
        (reduce
         (fn [pools [[_role model] r]]
           (reduce
            (fn [pools [win vals]]
              (let [wins (get pools model (ordered/ordered-map))
                    total (value/sum vals)]
                (assoc pools model (assoc wins win (+ (get wins win 0.0) total)))))
            pools
            (:quota-drops r)))
         (ordered/ordered-map)
         runs)]
    (reduce
     (fn [out [model wins]]
       (assoc out model
              (reduce (fn [m [w v]]
                        (assoc m w (value/round v 1)))
                      (ordered/ordered-map)
                      wins)))
     (ordered/ordered-map)
     pools)))

(defn- summarize-gates [gates]
  (let [gate-hotspots (reduce (fn [m g]
                                (update m [(get g "client" "") (get g "tool" "")
                                           (get g "decision" "") (get g "reason" "")]
                                        (fnil inc 0)))
                              (ordered/ordered-map)
                              gates)
        worker-calls (reduce (fn [m g]
                               (update m [(get g "name" "") (get g "tool" "")]
                                       (fnil inc 0)))
                             (ordered/ordered-map)
                             gates)
        waits (into [] (comp (map #(get % "wait_s")) (filter number?)) gates)
        wait-total (value/sum waits)
        avg-wait (if (seq waits)
                   (value/round (/ (double wait-total) (count waits)) 1)
                   0.0)
        max-wait (if (seq waits) (reduce #(if (> %2 %1) %2 %1) waits) 0)
        bursty (vec
                (for [[[name tool] cnt] (most-common worker-calls 5)
                      :when (and (value/present name)
                                 (value/present tool)
                                 (>= cnt 8))]
                  (state/omap "name" name "tool" tool "count" cnt)))
        trusted? (fn [[[_client _tool decision reason] _cnt]]
                   (and (= decision "allow") (= reason "Trusted internal tool.")))
        top (vec
             (for [[[client tool decision reason] cnt]
                   (most-common (remove trusted? gate-hotspots) 10)]
               (state/omap "client" client
                           "tool" tool
                           "decision" decision
                           "reason" reason
                           "count" cnt)))]
    (state/omap
     "total" (count gates)
     "reviews" (vec (for [[[tag decision] cnt]
                          (most-common (frequencies (keep #(when (value/present (get % "tag"))
                                                             [(get % "tag") (get % "decision")]) gates)) 10)]
                      (state/omap "tag" tag "decision" decision "count" cnt)))
     "trusted" (transduce (comp (filter trusted?) (map second)) + 0 gate-hotspots)
     "denied" (count (filter #(= (get % "decision") "deny") gates))
     "allowed" (count (filter #(= (get % "decision") "allow") gates))
     "total_wait_s" wait-total
     "avg_wait_s" avg-wait
     "max_wait_s" max-wait
     "bursty" bursty
     "top" top)))

(defn- summarize-verifies [verifies]
  (let [durations (into [] (comp (map #(get % "duration_s")) (filter number?)) verifies)]
    (state/omap
     "total" (count verifies)
     "passed" (count (filter (fn [{:strs [passed total]}]
                               (and (number? passed) (number? total) (== passed total)))
                             verifies))
     "avg_s" (when (seq durations)
               (value/round (/ (double (value/sum durations)) (count durations)) 1)))))

(defn- build-suggestions [models gate-summary]
  (let [top (get gate-summary "top")
        bursty (get gate-summary "bursty")
        model-suggestions
        (vec
         (mapcat
          (fn [m]
            (let [avg (get m "avg_accept_s")]
              (cond-> []
                (and (>= (get m "started") 3)
                     (< (get m "completion_pct") 60.0))
                (conj (str "Low completion for " (state/value-text (get m "role"))
                           " / " (state/value-text (get m "model")) ": "
                           (state/value-text (get m "reported")) "/" (state/value-text (get m "started"))
                           " (" (state/value-text (get m "completion_pct")) "%)"))

                (and (>= (get m "checked") 3)
                     (< (/ (double (get m "passed")) (get m "checked")) 0.6))
                (conj (str "Low accept[] pass rate for " (state/value-text (get m "role"))
                           " / " (state/value-text (get m "model")) ": "
                           (state/value-text (get m "passed")) "/" (state/value-text (get m "checked"))))

                (and (some? avg) (>= avg 30.0))
                (conj (str "Slow accept[] checks for " (state/value-text (get m "role"))
                           " / " (state/value-text (get m "model")) ": avg "
                           (state/value-text avg) "s")))))
          models))
        top-suggestions
        (for [item top
              :when (and (= (get item "decision") "deny")
                         (>= (get item "count") 3))]
          (str "Recurring gate denial (" (state/value-text (get item "count"))
               "x) on " (state/value-text (get item "client")) " "
               (state/value-text (get item "tool")) ": "
               (text/first-n (get item "reason") 80)))
        bursty-suggestions
        (for [item bursty]
          (str "High call volume (" (state/value-text (get item "count")) "x "
               (state/value-text (get item "tool")) ") by " (state/value-text (get item "name"))
               ": prefer batching into one script/command"))
        scope-suggestions
        (when (some #(pos? (get % "scope_violations")) models)
          [(str "Children edited files outside files[]: "
                (str/join ", "
                          (for [m models
                                :when (pos? (get m "scope_violations"))]
                            (str (state/value-text (get m "role")) "/"
                                 (state/value-text (get m "model")) " ("
                                 (state/value-text (get m "scope_violations")) "/"
                                 (state/value-text (get m "scope_checked")) ")"))))])
        model-suggestions-2
        (mapcat
         (fn [m]
           (cond-> []
             (>= (get m "abandoned") 3)
             (conj (str (state/value-text (get m "abandoned")) " runs of "
                        (state/value-text (get m "role")) "/" (state/value-text (get m "model"))
                        " never reported nor closed (kill them with ask --done)"))

             (pos? (get m "stale_quota_reports"))
             (conj (str (state/value-text (get m "stale_quota_reports")) " reports of "
                        (state/value-text (get m "model"))
                        " used a quota snapshot older than 150s"))

             (>= (get m "write_blocked") 3)
             (conj (str "Out-of-scope writes blocked ("
                        (state/value-text (get m "write_blocked")) "x) for "
                        (state/value-text (get m "role")) "/" (state/value-text (get m "model"))
                        ": tighten or widen spec files[]"))))
         models)]
    (vec (concat model-suggestions top-suggestions bursty-suggestions
                 scope-suggestions model-suggestions-2))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- new-agg []
  {:started 0 :reported 0 :done 0 :seconds [] :checked 0 :passed 0
   :turns [] :tokens [] :accept-s [] :quota-drops (ordered/ordered-map)
   :exited 0 :scope-out 0 :scoped 0 :routed (ordered/ordered-map)
   :stale 0 :quota-shared 0 :write-auto 0 :write-prompted 0 :write-blocked 0})

(def ^:private overlap-window
  "A run never closed stops counting as a quota sharer after this many seconds."
  (* 2 3600))

(defn- model-pool [model]
  (let [[agent id] (str/split (str model) #":" 2)]
    (quota/quota-row agent id)))

(defn- mark-shared
  "Flag a starting run and the live runs on its pool: their quota drops overlap."
  [{:keys [started] :as acc} e]
  (let [pool #(or (value/present (get % "pool"))
                  (model-pool (get % "model")))
        at (get e "at")
        sharers (for [[name start] started
                      :let [since (get start "at")]
                      :when (and (not= name (get e "name"))
                                 (= (pool start) (pool e))
                                 (number? at) (number? since)
                                 (<= 0 (- at since)) (< (- at since) overlap-window))]
                  name)]
    (reduce #(assoc-in %1 [:started %2 :shared] true)
            (assoc-in acc [:started (get e "name" "")] (cond-> e (seq sharers) (assoc :shared true)))
            sharers)))

(defn- record-report [r start e]
  (let [at (get e "at")
        started-at (get start "at")
        r (assoc r :reported 1 :report e)
        r (if (and (number? at) (number? started-at))
            (let [diff (- at started-at)]
              (assoc r :seconds [(if (pos? diff) diff 0)]))
            r)
        checks (get e "checks")
        [done total] (when (sequential? checks) checks)
        r (if (and (number? done) (number? total))
            (assoc r :checked 1 :passed (if (== done total) 1 0))
            r)
        turns (get e "turns")
        tokens (usage/normalize (get e "tokens"))
        scope-out (get e "scope_out")
        age (get e "quota_age_s")
        accept (get e "accept_s")
        r (cond-> r
            (number? turns) (assoc :turns [turns])
            tokens (assoc :tokens [tokens])
            (integer? scope-out) (assoc :scoped 1)
            (and (integer? scope-out) (pos? scope-out)) (assoc :scope-out 1)
            (and (number? age) (> age 150)) (assoc :stale 1)
            (number? accept) (assoc :accept-s [accept])
            (contains? e "work") (assoc :work (get e "work")))
        q0 (get start "quota")
        q1 (get e "quota")]
    (cond
      (not (and (map? q0) (map? q1))) r
      (:shared start) (assoc r :quota-shared 1)
      :else
      (reduce-kv (fn [r win v0]
                   (let [v1 (get q1 win)]
                     (if (and (number? v0) (number? v1))
                       (let [x (* (- v0 v1) 100.0)]
                         (assoc-in r [:quota-drops win] [(max 0.0 x)]))
                       r)))
                 r q0))))

(defn- record-event [acc e]
  (let [ev (get e "event")
        name (get e "name" "")
        started (get acc :started)]
    (case ev
      "start"
      (if (contains? e "model")
        (-> acc
            (mark-shared e)
            (assoc-in [:runs name]
                      {:role (get e "role" "")
                       :model (get e "model")
                       :at (get e "at")
                       :kits (kits/event-kits e)
                       :versions (kits/kit-versions e)
                       :kit-skills (when (map? (get e "kit_skills"))
                                     (usage/normalize-skills (get e "kit_skills")))
                       :pool (or (value/present (get e "pool")) (model-pool (get e "model")))
                       :routed (get e "routed")
                       :kit-by (value/present (get e "kit_by"))}))
        acc)

      ("report" "exit" "done")
      (if-let [start (get started name)]
        (let [closed (update acc :started dissoc name)]
          (case ev
            "report" (assoc-in closed [:runs name]
                               (record-report (get-in closed [:runs name]) start e))
            "exit" (update-in closed [:runs name :exited] (fnil inc 0))
            "done" (update-in closed [:runs name :done] (fnil inc 0))))
        acc)

      "grade"
      (let [grade (get e "grade")
            quality (get e "quality")]
        (if (some #{grade} grade/buckets)
          (cond-> (assoc-in acc [:grades name] grade)
            (some #{quality} grade/quality-words) (assoc-in [:qualities name] quality)
            (not (some #{quality} grade/quality-words)) (update :qualities dissoc name))
          acc))

      "followup"
      (if (contains? (:runs acc) name)
        (update-in acc [:runs name :followups] (fnil inc 0))
        acc)

      "fate"
      (let [{:strs [kept added]} e]
        (if (and (contains? (:runs acc) name) (nat-int? kept) (nat-int? added) (<= kept added))
          (assoc-in acc [:runs name :fate] [kept added])
          acc))

      "work"
      (let [work (get e "work")]
        (if (and (map? work) (contains? (:runs acc) name))
          (assoc-in acc [:runs name :work-correction] work)
          acc))

      "write_gate"
      (if (contains? (:runs acc) name)
        (if-let [metric (case (get e "action")
                          "auto" :write-auto
                          "prompted" :write-prompted
                          "blocked" :write-blocked
                          nil)]
          (update-in acc [:runs name metric] (fnil inc 0))
          acc)
        acc)

      "gate" (update acc :gates conj e)
      "verify" (update acc :verifies conj e)
      acc)))

(defn- aggregate-runs [runs]
  (reduce
   (fn [out run]
     (update out [(:role run) (:model run)]
             (fn [r]
               (let [r (or r (new-agg))
                     r (-> r (update :started inc))
                     r (cond-> r
                         (value/present (:routed run))
                         (update-in [:routed (:routed run)] (fnil inc 0))
                         (pos? (or (:reported run) 0))
                         (-> (update :reported + (:reported run))
                             (update :seconds into (:seconds run))
                             (update :checked + (or (:checked run) 0))
                             (update :passed + (or (:passed run) 0))
                             (update :turns into (:turns run))
                             (update :tokens into (:tokens run))
                             (update :accept-s into (:accept-s run))
                             (update :scoped + (or (:scoped run) 0))
                             (update :scope-out + (or (:scope-out run) 0))
                             (update :stale + (or (:stale run) 0))
                             (update :quota-shared + (or (:quota-shared run) 0))
                             (update :quota-drops #(merge-with into %
                                                               (or (:quota-drops run) {}))))
                         (pos? (or (:exited run) 0)) (update :exited + (:exited run))
                         (pos? (or (:done run) 0)) (update :done + (:done run))
                         (pos? (or (:write-auto run) 0)) (update :write-auto + (:write-auto run))
                         (pos? (or (:write-prompted run) 0)) (update :write-prompted + (:write-prompted run))
                         (pos? (or (:write-blocked run) 0)) (update :write-blocked + (:write-blocked run)))]
                 r))))
   (ordered/ordered-map)
   (vals runs)))

(defn- most-common [counter n]
  (->> (map-indexed vector counter)
       (sort-by (fn [[idx [_ cnt]]] [(- (long cnt)) idx]))
       (take n)
       (mapv (fn [[_ [k cnt]]] [k cnt]))))

(defn- cli-error [message]
  (binding [*out* *err*]
    (println (str "agent-analytics: " message)))
  2)
