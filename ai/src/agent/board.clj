(ns agent.board
  "One snapshot of the agent system, for the Herdr board or a shell."
  (:require [agent.gate-io :as gate-io]
            [agent.proc :as proc]
            [agent.runs :as runs]
            [agent.state :as state]
            [agent.text :as text]
            [agent.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare context snapshot output)

(def ^:private board-doc
  (str "One snapshot of the agent system, for the Herdr board or a shell.\n"
       "\n"
       "agent-board [--json]\n"
       "\n"
       "usage        quota per pool (agent-quota)\n"
       "tasks        delegated children and what they were asked (hc labels)\n"
       "waiting      agents blocked on a person: questions and dialogs (hc status)\n"
       "permissions  agent-gate requests awaiting a decision\n"
       "history      recent delegations and reports (written by ask)\n"
       "runs         live and recent historical runs"))

(defn render-text [data]
  (println (str "economy: " (state/value-text (get (get data "usage") "economy"))))
  (doseq [row (get (get data "usage") "rows")]
    (println (str "  " (text/pad-right (get row "name") 8)
                  " " (text/pad-right (get row "state") 7)
                  " " (state/value-text (get row "note")))))
  (doseq [[title key line-fn]
          [["tasks" "tasks"
            (fn [t] (str (state/value-text (get t "name")) "  " (state/value-text (get t "model"))
                         "  " (state/value-text (get t "state")) "  " (state/value-text (get t "task"))))]
           ["runs" "runs"
            (fn [r] (str (state/value-text (get r "id")) "  " (state/value-text (get r "name"))
                         "  " (state/value-text (get r "state")) "  "
                         (text/first-n (value/present (get r "task")) 100)))]
           ["waiting on you" "waiting"
            (fn [w] (str (state/value-text (get w "name")) "  [" (state/value-text (get w "kind"))
                         "]  " (text/first-n (get w "message") 120)))]
           ["permissions" "permissions"
            (fn [p] (str (state/value-text (get p "id")) "  [" (state/value-text (get p "tag"))
                         "]  " (text/first-n (get p "detail") 120)))]
           ["recent" "history"
            (fn [h] (str (text/pad-right (state/value-text (get h "event")) 6)
                         " " (state/value-text (get h "name"))
                         "  " (text/first-n (text/norm-space (get h "text")) 100)))]]]
    (let [items (get data key)]
      (println (str title ":" (if (seq items) "" " none")))
      (doseq [item items]
        (println (str "  " (line-fn item)))))))

(defn run-cli [argv ctx]
  (if-not (or (empty? argv) (= ["--json"] (vec argv)))
    (do (binding [*out* *err*]
          (println board-doc))
        1)
    (let [data (snapshot ctx)]
      (if (seq argv)
        (do (println (state/json-string data)) 0)
        (do (render-text data) 0)))))

(defn -main [& args]
  (let [env (into {} (System/getenv))
        code (run-cli (vec args) (context env))]
    (when-not (zero? code)
      (System/exit code))))

(defn context
  ([env] (context env nil))
  ([env bin-dir]
   {:env env
    :bin-dir (or bin-dir (not-empty (get env "AGENT_BB_BIN_DIR")) (state/tool-bin-dir))
    :history-path (state/history-path env)
    :gate-dir (state/gate-dir env)
    :hc (or (value/present (get env "AGENT_GATE_HC")) "hc")}))

(defn usage [ctx]
  (state/parse-json (output ctx [(str (fs/path (:bin-dir ctx) "agent-quota")) "--json"])
                    (state/omap "rows" [] "economy" "unknown")))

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
             "project" (get request "project" "")))
          (gate-io/pending-requests req-dir))))

(defn journal [ctx]
  (state/read-journal (:history-path ctx)))

(defn history
  ([ctx entries] (history ctx entries 15))
  ([ctx entries limit]
   (let [entries (if (nil? entries) (journal ctx) entries)]
     (if (nil? limit)
       (vec (reverse entries))
       (vec (reverse (if (zero? limit) entries (take-last limit entries))))))))

(defn snapshot [ctx]
  (let [usage-f (future (usage ctx))
        live-f (future (terminals ctx))
        journal-f (future (journal ctx))
        live (deref live-f)
        entries (deref journal-f)
        usage-data (deref usage-f)]
    (state/omap
     "usage" usage-data
     "tasks" (vec (for [t live
                        :when (= (get-in t ["labels" "ask"]) "1")]
                    (task t)))
     "waiting" (into [] (keep waiting) live)
     "permissions" (permissions ctx)
     "history" (history ctx entries)
     "runs" (runs/runs entries live))))

(defn- output [ctx argv]
  (try
    (let [res (proc/run-capture {:cmd (mapv str argv)
                                 :in :inherit
                                 :env (:env ctx)}
                                60000)]
      (if (zero? (:exit res)) (:out res) ""))
    (catch Exception _ "")))
