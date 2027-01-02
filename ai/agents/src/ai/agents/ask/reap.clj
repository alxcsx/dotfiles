(ns ai.agents.ask.reap
  "Close children, and reap the runs and terminals that finished without saying so."
  (:require [ai.agents.ask.report :refer [trusted-run-id]]
            [ai.agents.quota :as quota]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [flatland.ordered.map :as ordered]))

(declare close-child! active-run reap-terminals unique-terminal record-gone! reap-idle! is-active-task)

(defn close-tasks
  "Close terminals, log done events, and print closed names."
  [ctx targets]
  (if (empty? targets)
    (println "no matching children")
    (doseq [t targets]
      (close-child! ctx t "closed")))
  0)

(defn reap-stale-runs
  "Close/log orphaned runs in history.jsonl whose hc terminal exited or went idle."
  [ctx]
  (let [events (try (spawn/read-history ctx) (catch Exception _ nil))
        active (reduce active-run (ordered/ordered-map) events)]
    (when-let [terminals (and (seq active) (reap-terminals ctx))]
      (let [now ((:now-fn ctx))]
        (doseq [[[name rid] entry] active
                :let [age (- now (get entry "at" now))
                      t (unique-terminal ctx (get terminals name) rid)]]
          (cond
            (nil? t) (when (>= age 300) (record-gone! ctx name rid entry))
            (not (is-active-task t)) (reap-idle! ctx name rid now (get t "address"))))))))

(defn prune-tasks
  "Close done/idle children and remove finished terminals."
  [ctx]
  (reap-stale-runs ctx)
  (let [own (get (:env ctx) "HC_TERMINAL_ID")
        live (spawn/delegated-tasks ctx (value/present own) false)
        done-live (filterv #(not (is-active-task %)) live)
        closed (atom 0)]
    (doseq [t done-live]
      (close-child! ctx t "pruned")
      (swap! closed inc))
    (let [live-addrs (set (map #(get % "address") live))]
      (doseq [t (spawn/delegated-tasks ctx (value/present own) true)]
        (when (and (not (contains? live-addrs (get t "address")))
                   (not (is-active-task t)))
          (when (zero? (:exit (spec/run ctx [(:hc ctx) "rm" (get t "address")])))
            (println (str "removed " (get t "name")))
            (swap! closed inc)))))
    (when (zero? @closed)
      (println "no done children"))
    0))

(defn close-child!
  "Log the child done as `how`, kill its terminal and say so."
  [ctx t how]
  (let [rid (trusted-run-id ctx (or (get t "labels") {}) false)
        turn (get t "turn")
        kvs (concat (when (some? turn) ["turns" turn])
                    (when rid ["run_id" rid]))]
    (apply spec/log ctx "done" (get t "name") how kvs)
    (spawn/hc ctx "kill" (get t "address"))
    (println (str "closed " (get t "name")))))

(defn- task-state [t]
  (or (value/present (get-in t ["status" "state"]))
      (value/present (get t "state"))
      ""))

(defn- is-active-task [t]
  (contains? #{"working" "blocked" "running"} (task-state t)))

(defn- active-run [active {event "event" name "name" rid "run_id" :as entry}]
  (if (value/present name)
    (let [key [name (when (and (string? rid) (not-empty rid)) rid)]]
      (case event
        "start" (assoc active key entry)
        ("report" "done" "exit") (dissoc active key)
        active))
    active))

(defn- reap-terminals [ctx]
  (try
    (let [{:keys [exit out]} (spec/run ctx [(:hc ctx) "ls" "--all" "--json" "--label" "ask=1"] {:timeout 2})
          data (when (zero? exit) (state/parse-json! out))]
      (when (map? data)
        (group-by #(get % "name")
                  (filter #(and (map? %) (value/present (get % "name")))
                          (get data "terminals" [])))))
    (catch Exception _ nil)))

(defn- unique-terminal [ctx candidates rid]
  (let [matches? #(= rid (get-in % ["labels" "run_id"]))
        candidates (if rid
                     (or (seq (filterv matches? candidates))
                         (filterv #(matches? (spawn/terminal ctx (get % "address"))) candidates))
                     candidates)]
    (when (= 1 (count candidates)) (first candidates))))

(defn- record-gone! [ctx name rid entry]
  (let [pool (value/present (get entry "pool"))
        snap (when pool (quota/quota-snapshot ctx pool))]
    (apply spec/log ctx "exit" name "reaped (terminal gone)"
           (concat ["reason" "terminal_gone"]
                   (when pool ["pool" pool])
                   (when (seq snap) ["quota" snap])
                   (when rid ["run_id" rid])))))

(defn- reap-idle! [ctx name rid now address]
  (let [detail (spawn/terminal ctx address)
        since-ms (get detail "status_ms")]
    (when (and (map? detail)
               (not (true? (get detail "keep")))
               (not= "1" (get-in detail ["labels" "keep"]))
               (#{"idle" "done" "error"} (task-state detail))
               (number? since-ms)
               (>= (- now (/ (double since-ms) 1000.0)) 1800)
               (zero? (:exit (spec/run ctx [(:hc ctx) "kill" address]))))
      (let [turn (get detail "turn")]
        (apply spec/log ctx "done" name "auto-reaped"
               (concat ["reason" "auto_reaped"]
                       (when (some? turn) ["turns" turn])
                       (when rid ["run_id" rid])))))))
