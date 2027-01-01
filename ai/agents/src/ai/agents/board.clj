(ns ai.agents.board
  "One snapshot of the agent system, for the Herdr board or a shell."
  (:require [ai.agents.gate-io :as gate-io]
            [ai.agents.proc :as proc]
            [ai.agents.project :as project]
            [ai.agents.runs :as runs]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare context snapshot output delegated? render-project)

(def ^:private board-doc
  (str "One snapshot of the agent system, for the Herdr board or a shell.\n"
       "\n"
       "agent-board [--json]\n"
       "agent-board --project DIR [--json]   pending handoffs and runnable commands there\n"
       "\n"
       "tasks        delegated children and what they were asked (hc labels)\n"
       "waiting      agents blocked on a person: questions and dialogs (hc status)\n"
       "permissions  agent-gate requests awaiting a decision\n"
       "runs         delegations, live and recent, with their outcome"))

(defn render-text [data]
  (doseq [[title key line-fn]
          [["tasks" "tasks"
            (fn [t] (str (state/value-text (get t "name")) "  " (state/value-text (get t "model"))
                         "  " (state/value-text (get t "state")) "  " (state/value-text (get t "task"))))]
           ["runs" "runs"
            (fn [r] (str (state/value-text (get r "name"))
                         "  " (state/value-text (or (get r "grade") (get r "state"))) "  "
                         (text/first-n (value/present (get r "task")) 100)
                         (when-let [{:strs [text done total]} (get r "progress")]
                           (str "  [" (when total (str done "/" total " ")) (text/first-n text 80) "]"))))]
           ["waiting on you" "waiting"
            (fn [w] (str (state/value-text (get w "name")) "  [" (state/value-text (get w "kind"))
                         "]  " (text/first-n (get w "message") 120)))]
           ["permissions" "permissions"
            (fn [p] (str (state/value-text (get p "id")) "  [" (state/value-text (get p "tag"))
                         "]  " (text/first-n (get p "detail") 120)))]]]
    (let [items (get data key)]
      (println (str title ":" (if (seq items) "" " none")))
      (doseq [item items]
        (println (str "  " (line-fn item)))))))

(defn run-cli [argv ctx]
  (let [json? (= "--json" (last argv))
        [flag dir & extra] (if json? (butlast argv) argv)
        project? (and (= "--project" flag) dir (empty? extra) (fs/directory? dir))]
    (if (and flag (not project?))
      (do (binding [*out* *err*]
            (println board-doc))
          1)
      (let [data (if project? (project/snapshot (:env ctx) dir) (snapshot ctx))]
        (cond
          json? (println (state/json-string data))
          project? (render-project data)
          :else (render-text data))
        0))))

(defn -main [& args]
  (let [env (into {} (System/getenv))
        code (run-cli (vec args) (context env))]
    (when-not (zero? code)
      (System/exit code))))

(defn context
  [env]
  {:env env
   :history-path (state/history-path env)
   :gate-dir (state/gate-dir env)
   :hc (or (value/present (get env "AGENT_GATE_HC")) "hc")})

(defn terminals [ctx]
  (let [result (state/parse-json (output ctx [(:hc ctx) "ls" "--json"]) {})
        listed (if (map? result) (get result "terminals" []) [])
        local (vec (keep (fn [t]
                           (let [address (get t "address")]
                             (when (and (map? t)
                                        (string? address)
                                        (not (str/includes? address "/")))
                               address)))
                         listed))]
    (into [] (filter map?)
          (pmap (fn [address]
                  (state/parse-json (output ctx [(:hc ctx) "get" address "--json"]) nil))
                local))))

(defn task [t]
  (let [labels (get t "labels")
        status (get t "status")]
    (state/omap
     "address" (get t "address" "")
     "name" (or (value/present (get t "name")) (get t "address" ""))
     "parent" (get t "parent")
     "role" (get labels "role" "")
     "model" (runs/live-model labels)
     "where" (get labels "where" "")
     "task" (get labels "task" "")
     "state" (or (value/present (get status "state")) (value/present (get t "state")) "")
     "since_ms" (let [ms (get t "created_ms")] (when (number? ms) ms)))))

(defn waiting [t]
  (let [status (get t "status")]
    (when (= (get status "state") "blocked")
      (let [labels (get t "labels")]
        (state/omap
         "address" (get t "address")
         "name" (or (value/present (get t "name")) (value/present (get labels "where")) (get t "address"))
         "kind" (or (value/present (get status "kind")) "blocked")
         "message" (or (value/present (get status "msg")) ""))))))

(defn permissions [ctx]
  (let [req-dir (fs/path (:gate-dir ctx) "requests")]
    (mapv (fn [request]
            (state/omap
             "id" (get request "id" "")
             "tag" (get request "tag" "")
             "worker" (get request "worker" "")
             "detail" (or (value/present (get request "command")) (value/present (get request "path")) "")
             "project" (get request "project" "")
             "file" (str (fs/path req-dir (str (get request "id") ".req.json")))))
          (gate-io/pending-requests req-dir))))

(defn snapshot [ctx]
  (let [live-f (future (terminals ctx))
        journal-f (future (state/read-journal (:history-path ctx)))
        live (deref live-f)
        entries (deref journal-f)]
    (state/omap
     "tasks" (vec (for [t live
                        :when (delegated? t)]
                    (task t)))
     "waiting" (into [] (keep waiting) live)
     "permissions" (permissions ctx)
     "runs" (runs/runs entries (filterv delegated? live)))))

(defn- delegated? [terminal]
  (= (get-in terminal ["labels" "ask"]) "1"))

(defn- render-project [data]
  (println (get data "root"))
  (println "handoffs:")
  (doseq [note (get data "handoffs")]
    (println (str "  " (get note "title") "  " (get note "path"))))
  (println "commands:")
  (doseq [item (get data "commands")]
    (println (str "  " (str/join " " (get item "argv")) "  " (text/first-n (get item "about") 100)))))

(defn- output [ctx argv]
  (try
    (let [res (proc/run-capture {:cmd (mapv str argv)
                                 :in :inherit
                                 :env (:env ctx)}
                                60000)]
      (if (zero? (:exit res)) (:out res) ""))
    (catch Exception _ "")))
