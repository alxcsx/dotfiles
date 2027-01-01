(ns ai.agents.why
  "`ask --why <child>`: one run's story from the journal - what came out, what it cost
  and, when it went badly, the likely cause. `report-lines` is pure; `run` prints it."
  (:require [ai.agents.analytics.kits :as kits]
            [ai.agents.analytics.render :as render]
            [ai.agents.models :as models]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [clojure.string :as str]))

(declare run-events facts lines went-wrong? likely-cause)

(def ^:private max-lines 45)
(def ^:private max-columns 120)
(def ^:private max-listed 8)
(def ^:private high-call-share "Failed or repeated calls, as a share of all, worth naming." 0.2)
(def ^:private min-bad-calls 5)

(defn matching-runs
  "Names of started runs that `ref` can mean: the exact one, else every one containing it."
  [events ref]
  (let [names (distinct (for [{:strs [event name]} events
                              :when (and (= "start" event) (value/present name))]
                          name))]
    (if (some #{ref} names)
      [ref]
      (vec (filter #(str/includes? % ref) names)))))

(defn report-lines
  "What `--why` prints for the newest run called `name`: at most 45 lines of 120 columns.
  `prices` is a fn of [agent model]."
  [events name prices]
  (let [found (facts (run-events events name) name prices)
        clip #(text/slice-code-points % 0 max-columns)]
    (cond-> (vec (take (dec max-lines) (map clip (lines found))))
      (went-wrong? found) (conj (clip (str "Likely cause: " (likely-cause found)))))))

(defn run
  "Print the story of the run `ref` names, or the names it could mean. Returns an exit code."
  [ctx ref]
  (let [events (state/read-journal (state/history-path (:env ctx)))
        found (matching-runs events ref)]
    (case (count found)
      0 (spec/die (str "no run matches '" ref "'"))
      1 (let [catalog (delay (models/catalog (:env ctx)))]
          (run! println (report-lines events (first found) #(models/prices @catalog %1 %2)))
          0)
      (do (println (str "several runs match '" ref "':"))
          (run! #(println (str "  " %)) (take-last max-lines found))
          1))))

;; ---------------------------------------------------------------------------
;; Facts

(defn- run-events
  "The newest start of `name` and what was journaled about that run afterwards."
  [events name]
  (let [events (vec events)
        start? #(and (= "start" (get % "event")) (= name (get % "name")))
        from (last (keep-indexed (fn [i e] (when (start? e) i)) events))
        rid (get (nth events from) "run_id")]
    (filterv (fn [e]
               (if (and rid (get e "run_id"))
                 (= rid (get e "run_id"))
                 (= name (get e "name"))))
             (subvec events from))))

(defn- phase-tokens
  "[phase tokens] in order: what was spent while each phase was the open one."
  [events total]
  (let [points (for [{:strs [event phase tokens]} events
                     :when (and (= "progress" event) (usage/normalize tokens))]
                 [phase (usage/token-count (usage/normalize tokens))])]
    (when (seq points)
      (let [[spent label previous]
            (reduce (fn [[spent label previous] [phase now]]
                      [(conj spent [label (max 0 (- now previous))]) (or phase label) (max previous now)])
                    [[] "before plan" 0]
                    points)
            spent (cond-> spent
                    (and total (> total previous)) (conj [label (- total previous)]))]
        (reduce (fn [found [label n]]
                  (if (pos? n) (update found label (fnil + 0) n) found))
                (state/omap)
                spent)))))

(defn- quota-drops [start report]
  (let [before (get start "quota")
        after (get report "quota")]
    (when (and (map? before) (map? after))
      (seq (for [[window left] before
                 :let [now (get after window)]
                 :when (and (number? left) (number? now))]
             [window (value/round (max 0.0 (* 100.0 (- left now))) 1)])))))

(defn- facts [events name prices]
  (let [of (fn [kind] (filter #(= kind (get % "event")) events))
        start (first events)
        report (last (of "report"))
        work (or (get (last (of "work")) "work") (get report "work"))
        served (when (map? (get work "models"))
                 (seq (sort-by (comp - val) (filter (comp pos-int? val) (get work "models")))))
        tokens (usage/normalize (get report "tokens"))
        total (when tokens (usage/token-count tokens))
        result (let [r (get report "kit_result")] (when (map? r) r))
        at-first (usage/normalize (get result "first_tokens"))
        after (when (and total at-first) (max 0 (- total (usage/token-count at-first))))
        [agent model] (str/split (kits/credited-model (str (get start "model")) work) #":" 2)]
    {:name name
     :start start
     :report report
     :death (when-not report (or (last (of "failure")) (last (of "exit"))))
     :work work
     :served served
     :shared? (and (< 1 (count served)) (kits/shared-model? (get start "model") work))
     :result result
     :grade (last (of "grade"))
     :fate (last (of "fate"))
     :followups (of "followup")
     :tokens total
     :after-first after
     :after-first-pct (when (and after (pos? total)) (long (Math/round (/ (* 100.0 after) total))))
     :phases (phase-tokens events total)
     :cost (when (and tokens model) (usage/cost tokens (prices agent model)))
     :quota (quota-drops start report)
     :skills (when (map? (get start "kit_skills"))
               (for [[id chars] (sort-by key (get start "kit_skills"))
                     :let [reads (get work "skills")]]
                 {:id id
                  :chars chars
                  :read (when (map? reads)
                          (or (get reads id) (get reads (last (str/split id #"/"))) 0))}))
     :accept (let [a (get report "acceptance")] (when (map? a) a))
     :failed-commands (let [results (get (get report "acceptance") "results")]
                        (when (sequential? results)
                          (vec (for [r results :when (not= "passed" (get r "status"))] (str (get r "command"))))))}))

;; ---------------------------------------------------------------------------
;; Lines

(defn- one-line [s]
  (str/join " " (text/split-whitespace (str s))))

(defn- short-count [n]
  (cond
    (>= n 1000000) (format "%.1fM" (/ n 1e6))
    (>= n 1000) (format "%.1fk" (/ n 1e3))
    :else (str n)))

(defn- listed
  "`a, b, c (+n more)`, or nil for none."
  [items]
  (when (seq items)
    (str (str/join ", " (take max-listed items))
         (when (> (count items) max-listed) (str " (+" (- (count items) max-listed) " more)")))))

(defn- joined
  "The parts that are there, as one ` · ` line, or nil."
  [label & parts]
  (when-let [there (seq (remove nil? parts))]
    (str label (str/join " · " there))))

(defn- pair [v]
  (when (sequential? v)
    (let [[done total] v]
      (when (and done total) (str done "/" total)))))

(defn- grade-lines [{:strs [grade quality cause part text by]}]
  (when grade
    [(joined "result: " (if quality (str quality " (" grade ")") grade)
             (some->> cause (str "cause "))
             (some->> part (str "part "))
             (some->> by (str "by ")))
     (some->> (value/present (one-line text)) (str "why: "))]))

(defn- kit-lines [{:keys [start report result skills]}]
  (let [versions (get start "kit_version")
        bounces (get report "kit_bounces")]
    (concat
     [(some->> (listed (for [kit (kits/event-kits start)]
                         (str kit (some->> (get versions kit) (str "@")))))
               (str "kits: "))]
     (for [{:keys [id chars read]} (take max-listed skills)]
       (str "skill " id ": " chars " chars, "
            (cond (nil? read) "reads unknown" (pos? read) (str "read " read) :else "unread")))
     [(when (> (count skills) max-listed) (str "skills: " (- (count skills) max-listed) " more"))
      (joined "checks: " (some->> (pair (get result "first")) (str "first stop "))
              (some->> (pair (get report "kit_checks")) (str "last ")))
      (when (pos-int? bounces)
        (str "bounces: " bounces (some->> (listed (get result "bounced")) (str " - "))))
      (some->> (listed (get result "waived")) (str "waived: "))
      (some->> (listed (get result "open")) (str "open: "))
      (some->> (listed (get result "not_run")) (str "not run: "))])))

(defn- work-lines [{:keys [report work tokens after-first after-first-pct phases cost quota start accept failed-commands]}]
  (let [out-of-scope (get report "scope_out")]
    (concat
     [(when-let [{:strs [passed total]} accept]
        (str "accept[]: " passed "/" total " passed"))]
     (map #(str "  failed: " (one-line %)) (take max-listed failed-commands))
     [(when (and (nil? accept) (pair (get report "checks")))
        (str "accept[]: " (pair (get report "checks")) " passed"))
      (when (pos-int? out-of-scope)
        (str "scope out: " out-of-scope
             (some->> (second (re-find #"(?m)^SCOPE: outside files\[\]: (.*)$" (str (get report "text")))) (str " - "))))
      (joined "calls: " (some->> (get work "calls") (str "total "))
              (some->> (get work "failed") (str "failed "))
              (some->> (get work "repeated") (str "repeated "))
              (some->> (get work "permission_waits") (str "permission waits ")))
      (joined "tokens: " (some-> tokens short-count (str " total"))
              (when after-first (str (short-count after-first) " after the first stop (" after-first-pct "%)")))
      (some->> (listed (for [[phase n] phases] (str phase " " (short-count n)))) (str "tokens by phase: "))
      (some->> cost double (format "cost: $%.2f"))
      (when quota
        (str "quota used (" (get start "pool") "): " (str/join " · " (for [[window pct] quota] (str window " " pct "%")))))])))

(defn- outcome-lines [{:keys [report fate followups]}]
  (let [{:strs [files lines test_lines]} (get report "change")
        {:strs [kept added]} fate]
    (concat
     [(when files (str "change: " files " files, " lines " lines added (" test_lines " in tests)"))
      (when (and added (pos? added))
        (str "kept: " kept " of " added " lines (" (long (Math/round (/ (* 100.0 kept) added))) "%)"))
      (when (seq followups) (str "follow-ups: " (count followups)))]
     (map #(str "  - " (one-line (get % "text"))) (take-last 3 followups))
     [(some->> (get report "report_path") (str "report: "))])))

(defn- lines [{:keys [name start report death served grade] :as found}]
  (let [seconds (when (and (number? (get report "at")) (number? (get start "at")))
                  (max 0 (- (get report "at") (get start "at"))))]
    (remove nil?
            (concat
             [name]
             (grade-lines grade)
             [(some->> (value/present (one-line (get start "task"))) (str "task: "))
              (joined "" (some->> (value/present (get start "role")) (str "role: "))
                      (some->> (value/present (get start "effort")) (str "effort "))
                      (cond report (some->> seconds render/fmt-dur (str "took "))
                            death "ended without a report"
                            :else "no report yet"))
              (joined "model: " (some->> (get start "model") (str "started "))
                      (some->> (listed (for [[model n] served] (str model " (" n ")"))) (str "served ")))]
             (kit-lines found)
             (work-lines found)
             (outcome-lines found)))))

;; ---------------------------------------------------------------------------
;; Cause

(defn- checks-failed?
  "Reports from before `acceptance` carry only `checks`, as [passed total]."
  [{:keys [accept report]}]
  (let [[passed total] (if accept [(get accept "passed") (get accept "total")] (get report "checks"))]
    (and (number? passed) (number? total) (< passed total))))

(defn- went-wrong?
  "By its grade; ungraded, by a death, failed checks or open kit problems."
  [{:keys [grade death result] :as found}]
  (if-let [verdict (get grade "grade")]
    (not= "pass" verdict)
    (boolean (or death (checks-failed? found) (seq (get result "open"))))))

(defn- likely-cause
  "The first rule that applies, most telling first."
  [{:keys [report death failed-commands result served shared? skills after-first-pct work] :as found}]
  (let [unread (first (filter #(= 0 (:read %)) skills))
        {:strs [calls failed repeated]} work
        bad? (fn [n] (and calls n (>= n min-bad-calls) (>= n (* high-call-share calls))))]
    (cond
      death (str (get death "event") (some->> (get death "kind") (str " ")) ": " (one-line (get death "text")))
      (checks-failed? found)
      (str "accept[] failed: " (or (some-> (first failed-commands) one-line)
                                   (str (pair (get report "checks")) " passed")))
      (seq (get result "open")) (str "kit checks still open: " (listed (get result "open")))
      shared? (str "the model changed mid-run (" (str/join ", " (map key served)) ")")
      unread (str "skill " (:id unread) " was never read")
      (and after-first-pct (>= after-first-pct kits/high-after-first-pct))
      (str after-first-pct "% of the tokens came after the first stop")
      (or (bad? failed) (bad? repeated))
      (str "many failed or repeated calls (" failed " failed, " repeated " repeated of " calls ")")
      :else "unclear")))
