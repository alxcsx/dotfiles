(ns ai.agents.grade
  "Judgements of a child's work: grade words, causes, review verdicts and follow-ups."
  (:require [ai.agents.private :as private]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [clojure.string :as str]))

(declare parse-flags kits-of)

(def causes
  ["regression" "incomplete" "scope" "stalled" "wrong-assumption" "false-report" "environment"])

(def quality-words
  "How good a result is, best first. great: nothing to change; good: only nits;
  ok: usable after fixes or a follow-up; poor: redone or thrown away."
  ["great" "good" "ok" "poor"])

(def buckets
  "The grades routing and ranking read; `pass|partial|fail` given by hand is one of them."
  ["pass" "partial" "fail"])

(def ^:private bucket-of {"great" "pass" "good" "pass" "ok" "partial" "poor" "fail"})

(def ^:private words (str/join "|" quality-words))

(def ^:private verdict-pattern
  (re-pattern (str "(?mi)^VERDICT (" (str/join "|" (concat buckets quality-words)) ")\\b(.*)$")))

(def ^:private part-pattern #"(?:skill|check)(?::\S{1,200})?|model|spec")

(def ^:private followup-chars 300)

(def help
  (str "  ask --grade <child> " words " [--cause <cause>] [--part skill[:id]|check[:id]|model|spec] [why...]\n"
       "                                   judge a child's work: great (nothing to change), good (nits), ok (needed\n"
       "                                   fixes or a follow-up), poor (redone or thrown away); ok and poor need\n"
       "                                   --cause, and --part when the run had a kit; pass|partial|fail still work\n"
       "      causes: " (str/join ", " causes) "\n"))

(def review-format
  "What a review child is told to start its report with."
  (str "`VERDICT " words " <reason>` (great: meets the goal, nothing to change; good: only nits; "
       "ok: usable but needs fixes; poor: wrong or unusable)."))

(def hint
  (str "`ask --grade <name> " words "`"))

(defn judgement
  "{:grade bucket, :quality word} of a grade word, or nil when it is neither."
  [word]
  (cond
    (bucket-of word) {:grade (bucket-of word) :quality word}
    (some #{word} buckets) {:grade word}))

(defn record!
  "`ask --grade <child> <word> [flags] [why...]`; flags come before the text. Returns 0."
  [ctx child [word & more]]
  (let [{:keys [grade quality]} (judgement word)
        {:strs [cause part why]} (parse-flags more)]
    (when-not grade
      (spec/die (str "grade must be " words " (or " (str/join ", " buckets) ")")))
    (when (and cause (not (some #{cause} causes)))
      (spec/die (str "cause must be one of " (str/join ", " causes))))
    (when (and part (not (re-matches part-pattern part)))
      (spec/die "part must be skill[:id], check[:id], model or spec"))
    (when (and (#{"ok" "poor"} quality) (not cause))
      (spec/die (str "'" word "' needs --cause (" (str/join ", " causes) ")")))
    (when-let [kits (and (#{"ok" "poor"} quality) (not part) (kits-of ctx child))]
      (spec/die (str "'" word "' on a run with a kit (" (str/join ", " kits) ") needs --part skill[:id]|check[:id]|model|spec"
                     " (what is most to blame; `model` when the kit is not)")))
    (apply spec/log ctx "grade" child (str/join " " why)
           "grade" grade "by" "orchestrator"
           (concat (when quality ["quality" quality])
                   (when cause ["cause" cause])
                   (when part ["part" part])))
    0))

(defn record-verdict!
  "Journal the VERDICT line of a review child's report as its grade of `reviewed`."
  [ctx report reviewed reviewer]
  (when-let [[_ word why] (re-find verdict-pattern report)]
    (let [{:keys [grade quality]} (judgement (str/lower-case word))]
      (apply spec/log ctx "grade" reviewed (text/trim-whitespace why)
             "grade" grade "by" reviewer
             (when quality ["quality" quality])))))

(defn log-follow-up!
  "Journal a follow-up that was sent to `child`, an hc terminal; not its words if local-only."
  [ctx {:strs [name address labels]} message]
  (let [rid (get labels "run_id")
        kept (if (private/child? (:env ctx) labels) "" (text/slice-code-points message 0 followup-chars))]
    (apply spec/log ctx "followup" (or name address) kept
           (when (state/valid-run-id? rid) ["run_id" rid]))))

(defn- kits-of
  "Kits of the latest run named `child`, or nil."
  [ctx child]
  (let [start (last (filter #(and (= "start" (get % "event")) (= child (get % "name")))
                            (state/read-journal (state/history-path (:env ctx)))))]
    (not-empty (get start "kit"))))

(defn- parse-flags [args]
  (loop [found {} [flag value & more :as args] args]
    (if (#{"--cause" "--part"} flag)
      (do (when-not value (spec/die (str flag " needs a value")))
          (recur (assoc found (subs flag 2) value) more))
      (assoc found "why" args))))
