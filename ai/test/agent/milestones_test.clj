(ns agent.milestones-test
  (:require [agent.analytics.milestones :as milestones]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- start [name at files]
  {"event" "start" "name" name "at" at "model" "omp:m" "parent" "t1" "project" "p" "files" files})

(defn- todo [name at done phase text & {:as more}]
  (merge {"event" "progress" "name" name "at" at "done" done "total" 2 "phase" phase "text" text "source" "todo"}
         more))

(def ^:private events
  [(start "a" 0 ["x.clj" "y.clj"])
   (todo "a" 10 0 "Implement" "Fix-free title" "calls" 2 "errors" 0)
   (start "b" 20 ["x.clj"])
   (todo "a" 110 1 "Verify" "Run tests" "calls" 6 "errors" 3)
   {"event" "subagent" "name" "a" "at" 120 "agent" "task" "model" "s" "seconds" 8 "calls" 4 "errors" 1}
   {"event" "report" "name" "a" "at" 170 "checks" [1 2]}
   {"event" "grade" "name" "a" "at" 180 "grade" "partial" "cause" "regression"}
   {"event" "exit" "name" "b" "at" 190}])

(deftest kinds-come-from-the-phase-then-the-title
  (is (= ["verify" "implement" "fix" "explore" "other"]
         [(milestones/kind "Verificação" "x") (milestones/kind "Apply" "Finding 1")
          (milestones/kind "Phase 1" "Fix the parser") (milestones/kind nil "Read sources")
          (milestones/kind nil "Finding 1")])))

(deftest report-times-steps-and-names-pains
  (let [{:strs [tracked runs kinds pains split subagents] :as report} (milestones/analyze events)]
    (is (= [1 2] [tracked runs]))
    (is (= [["implement" 100 6 3] ["plan" 10 2 0] ["verify" 60 0 0]]
           (map (juxt #(get % "kind") #(get % "total_s") #(get % "calls") #(get % "errors")) kinds)))
    (is (= {"regression" 1 "checks-failed" 1 "tool-errors" 1 "no-report" 1} (get (first pains) "signals")))
    (is (= {"verify" 1} (get (first pains) "stopped")))
    (is (= [2 ["x.clj"]] ((juxt #(get % "children") #(get % "overlap")) (first split))))
    (is (= ["omp:m" "s" 4 1] (map (first subagents) ["parent_model" "model" "calls" "errors"])))
    (is (str/includes? (with-out-str (milestones/render report)) "Pains per model"))))

(defn- note [name at text]
  {"event" "progress" "name" name "at" at "text" text "source" "manual"})

(defn- seconds-by-kind [events]
  (into {} (map (juxt #(get % "kind") #(get % "total_s"))) (get (milestones/analyze events) "kinds")))

(deftest a-stopped-step-shows-without-another-signal
  (let [run (fn [& more]
              (concat [(start "a" 0 []) (todo "a" 10 1 "Verify" "Run tests")]
                      more
                      [{"event" "report" "name" "a" "at" 50 "checks" [2 2]}
                       {"event" "grade" "name" "a" "at" 60 "grade" "partial"}]))
        stopped #(get (first (get (milestones/analyze %) "pains")) "stopped")]
    (is (= {"verify" 1} (stopped (run))))
    (is (= {"verify" 1} (stopped (run (note "a" 40 "Wrote the docs")))) "a note closes no todo")))

(deftest a-manual-note-labels-only-what-it-closed
  (let [report {"event" "report" "name" "a" "at" 30}]
    (is (= {"verify" 10 "other" 20} (seconds-by-kind [(start "a" 0 []) (note "a" 10 "Run tests") report])))
    (is (= {"plan" 5 "verify" 5 "implement" 20}
           (seconds-by-kind [(start "a" 0 []) (todo "a" 5 0 "Implement" "x") (note "a" 10 "Run tests") report]))
        "the open todo goes on after the note")))

(deftest open-children-overlap
  (is (= ["x.clj"] (get (first (get (milestones/analyze [(start "a" 0 ["x.clj" "y.clj"]) (start "b" 20 ["x.clj"])])
                                    "split"))
                        "overlap"))))
