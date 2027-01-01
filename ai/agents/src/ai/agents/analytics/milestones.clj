(ns ai.agents.analytics.milestones
  "How delegated work splits into milestones, where it hurts, and who shares it.
  Kinds are derived here, from the native todo titles in the journal, so changing
  the rules below re-reads old runs too."
  (:require [ai.agents.analytics.render :as render]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [clojure.set :as set]
            [clojure.string :as str]))

(declare collect-runs segments manual? pains split subagents percentile-50 rank table)

(def ^:private kinds
  "First match wins; English and Portuguese."
  [["fix" #"(?iu)\b(fix|corr[ie]|repair|bug)"]
   ["verify" #"(?iu)\b(verif|valid|test|check|accept|lint|format|compile)"]
   ["review" #"(?iu)\b(review|audit|revis)"]
   ["explore" #"(?iu)\b(inspect|investig|read|explor|understand|map|trace|research|pesquis|prep)"]
   ["design" #"(?iu)\b(plan|design|spec|scope)"]
   ["implement" (re-pattern (str "(?iu)\\b(implement|build|appl[iy]|chang|writ|rewrit|port|add|refactor|clean"
                                 "|creat|updat|remov|reescr|render|deploy|public)"))]
   ["report" #"(?iu)\b(report|deliver|relat)"]])

(defn kind
  "Milestone kind from its phase name, else from its title."
  [phase title]
  (or (some (fn [text]
              (when (value/present text)
                (some (fn [[k re]] (when (re-find re text) k)) kinds)))
            [phase title])
      "other"))

(defn analyze [events]
  (let [runs (collect-runs events)
        segs (mapcat segments runs)]
    (state/omap
     "tracked" (count (filter (comp seq :progress) runs))
     "runs" (count runs)
     "kinds" (vec (for [[[k model] group] (sort-by key (group-by (juxt :kind :model) segs))]
                    (state/omap "kind" k "model" model "n" (count group)
                                "p50_s" (percentile-50 (map :seconds group))
                                "total_s" (value/sum (map :seconds group))
                                "calls" (value/sum (keep :calls group))
                                "errors" (value/sum (keep :errors group)))))
     "pains" (pains runs)
     "split" (split runs)
     "subagents" (subagents events runs))))

(defn render [{:strs [tracked runs kinds pains split subagents]}]
  (println (str "Milestones tracked in " tracked "/" runs " runs"))
  (when (seq kinds)
    (println "\nTime and tool errors per milestone kind (errors: omp only):")
    (table ["kind" "model" "n" "p50" "total" "errors"]
           (for [{:strs [kind model n p50_s total_s calls errors]} kinds]
             [kind model n (render/fmt-dur p50_s) (render/fmt-dur total_s)
              (if (pos? calls) (str errors "/" calls) "-")])))
  (when (seq pains)
    (println "\nPains per model (runs with each signal; stopped: milestone open when a run went wrong):")
    (table ["model" "runs" "signals" "stopped"]
           (for [{:strs [model runs signals stopped]} pains]
             [model runs (rank signals) (rank stopped)])))
  (when (seq split)
    (println "\nSplit per orchestrator (last 10; overlap: files given to two children at once):")
    (table ["parent" "project" "children" "models" "overlap"]
           (for [{:strs [parent project children models overlap]} (take-last 10 split)]
             [parent project children (rank models) (if (seq overlap) (str/join ", " (take 3 overlap)) "-")])))
  (when (seq subagents)
    (println "\nSubagents that omp children started themselves:")
    (table ["child model" "subagent" "model" "n" "p50" "errors"]
           (for [{:strs [parent_model agent model n p50_s calls errors]} subagents]
             [parent_model agent model n (render/fmt-dur p50_s) (str errors "/" calls)]))))

;; ---------------------------------------------------------------------------
;; Per-run facts

(defn- collect-runs
  "One map per started run, in start order. Child names are unique."
  [events]
  (let [by-name (group-by #(get % "name") events)]
    (for [start events
          :when (and (= "start" (get start "event")) (get start "model") (number? (get start "at")))
          :let [own (group-by #(get % "event") (get by-name (get start "name")))
                times (keep #(get % "at") (mapcat own ["report" "exit" "done"]))]]
      {:start start
       :model (get start "model")
       :begin (get start "at")
       :end (when (seq times) (apply min times))
       :progress (vec (sort-by #(get % "at") (get own "progress")))
       :report (last (get own "report"))
       :exited (seq (get own "exit"))
       :blocked (some #(= "blocked" (get % "action")) (get own "write_gate"))
       :grade (last (get own "grade"))
       :causes (distinct (keep #(get % "cause") (get own "grade")))})))

(defn- segments
  "Timed stretches between progress events. A todo event names the step that is
  now open, so it labels what follows; a manual note labels only what it just closed."
  [{:keys [model begin end progress]}]
  (let [closing {"at" end "closing" true}
        points (cond-> progress (and end (seq progress) (> end (get (peek progress) "at"))) (conj closing))
        todos (reductions (fn [open point] (if (manual? point) open point)) nil points)]
    (for [[from to todo] (map vector (cons nil points) points todos)
          :let [label (if (manual? to) to todo)
                finished? (and (get to "closing") (get todo "total") (= (get todo "done") (get todo "total")))]]
      {:model model
       :kind (cond finished? "report"
                   (nil? label) (if from "other" "plan")
                   :else (kind (get label "phase") (get label "text")))
       :seconds (max 0 (- (get to "at") (if from (get from "at") begin)))
       :calls (get to "calls")
       :errors (get to "errors")})))

(defn- signals
  "What went wrong, from the journal alone, plus causes given with a grade."
  [{:keys [report exited blocked causes progress]}]
  (let [[passed total] (get report "checks")]
    (cond-> (vec causes)
      (and (number? passed) (number? total) (< passed total)) (conj "checks-failed")
      (and (number? (get report "scope_out")) (pos? (get report "scope_out"))) (conj "out-of-scope")
      (and exited (nil? report)) (conj "no-report")
      blocked (conj "write-blocked")
      (some #(and (pos? (get % "calls" 0)) (>= (/ (get % "errors" 0) (get % "calls")) 1/3)) progress)
      (conj "tool-errors"))))

(defn- stopped-at [{:keys [grade report exited progress]}]
  (let [{:strs [done total phase text]} (last (remove manual? progress))]
    (when (and total (< done total)
               (or (#{"partial" "fail"} (get grade "grade")) (and exited (nil? report))))
      (kind phase text))))

;; ---------------------------------------------------------------------------
;; Summaries

(defn- pains [runs]
  (vec (for [[model group] (sort-by key (group-by :model runs))
             :let [found (frequencies (mapcat signals group))
                   stopped (frequencies (keep stopped-at group))]
             :when (or (seq found) (seq stopped))]
         (state/omap "model" model "runs" (count group) "signals" found "stopped" stopped))))

(defn- overlap
  "Files two children had at the same time; one without an end is still at work."
  [group]
  (let [spans (for [{:keys [start begin end]} group] [(set (get start "files")) begin (or end ##Inf)])]
    (sort (reduce set/union #{}
                  (for [[i [files-a a0 a1]] (map-indexed vector spans)
                        [files-b b0 b1] (drop (inc i) spans)
                        :when (and (< a0 b1) (< b0 a1))]
                    (set/intersection files-a files-b))))))

(defn- split [runs]
  (vec (for [[[parent project] group] (sort-by #(apply max (map :begin (val %)))
                                               (group-by (fn [{:keys [start]}] [(get start "parent") (get start "project")]) runs))
             :when (value/present parent)]
         (state/omap "parent" parent "project" project "children" (count group)
                     "models" (frequencies (map :model group)) "overlap" (vec (overlap group))))))

(defn- subagents [events runs]
  (let [owner (into {} (map (fn [{:keys [start model]}] [(get start "name") model])) runs)]
    (vec (for [[[parent agent model] group]
               (sort-by (comp pr-str key)
                        (group-by (juxt #(get owner (get % "name") "?") #(get % "agent") #(get % "model"))
                                  (filter #(= "subagent" (get % "event")) events)))]
           (state/omap "parent_model" parent "agent" agent "model" model "n" (count group)
                       "p50_s" (percentile-50 (keep #(get % "seconds") group))
                       "calls" (value/sum (keep #(get % "calls") group))
                       "errors" (value/sum (keep #(get % "errors") group)))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- manual? [point]
  (and (not (get point "closing")) (= "manual" (get point "source" "manual"))))

(defn- percentile-50 [values]
  (when (seq values) (nth (sort values) (quot (dec (count values)) 2))))

(defn- rank [counts]
  (if (seq counts)
    (str/join ", " (for [[k n] (sort-by (juxt (comp - val) key) counts)] (str k " " n)))
    "-"))

(defn- table [header rows]
  (let [rows (map #(map state/value-text %) (cons header rows))
        widths (apply map (fn [& column] (apply max (map count column))) rows)]
    (doseq [row rows]
      (println (str "  " (str/trimr (str/join "  " (map (fn [w cell] (format (str "%-" (max 1 w) "s") cell)) widths row))))))))
