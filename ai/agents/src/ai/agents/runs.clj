(ns ai.agents.runs
  "Historical and live run reconciliation for the agent board."
  (:require [ai.agents.state :as state]
            [ai.agents.value :as value]
            [clojure.string :as str]))

(declare group-entries start-event? finish-row copy-omap)

(defn epoch [value]
  (when (number? value)
    (let [v (long value)]
      (if (>= (Math/abs v) 100000000000)
        (value/div-floor v 1000)
        v))))

(defn run-id [entry]
  (let [value (get entry "run_id")]
    (when (some? value)
      (let [s (state/value-text value)]
        (when-not (empty? s) s)))))

(defn entry-name [entry]
  (value/present (get entry "name")))

(defn entry-at [entry]
  (epoch (get entry "at")))

(defn latest-event [entries kinds]
  (loop [xs entries order 0 found nil best-rank nil]
    (if-let [entry (first xs)]
      (if (some #(= (get entry "event") %) kinds)
        (let [at (entry-at entry)
              rank [(if (nil? at) -1 at) order]]
          (if (or (nil? best-rank) (pos? (compare rank best-rank)))
            (recur (rest xs) (inc order) entry rank)
            (recur (rest xs) (inc order) found best-rank)))
        (recur (rest xs) (inc order) found best-rank))
      found)))

(defn acceptance-summary [report]
  (let [structured (get report "acceptance")
        from-structured
        (when (map? structured)
          (let [passed (get structured "passed")
                total (get structured "total")]
            (when (and (integer? passed) (integer? total))
              (let [results (get structured "results")
                    normalized (if (sequential? results)
                                 (vec (keep (fn [res]
                                              (when (map? res)
                                                (state/omap
                                                 "index" (get res "index")
                                                 "status" (get res "status")
                                                 "command" (get res "command"))))
                                            results))
                                 [])]
                (state/omap "passed" passed "total" total "results" normalized)))))]
    (or from-structured
        (let [checks (get report "checks")
              [passed total]
              (cond
                (and (sequential? checks) (>= (count checks) 2))
                [(nth checks 0) (nth checks 1)]

                (map? checks)
                [(get checks "passed") (get checks "total")]

                :else
                (let [text (or (value/present (get report "text")) "")
                      m (re-find #"(?U)^CHECKS\s+([0-9]+)/([0-9]+)" text)]
                  (if m
                    [(Long/parseLong (nth m 1)) (Long/parseLong (nth m 2))]
                    [nil nil])))]
          (when (and (integer? passed) (integer? total))
            (state/omap "passed" passed "total" total "results" []))))))

(defn merge-canonical [row entry fields]
  (reduce (fn [row field]
            (let [v (get entry field)]
              (if (and (some? v) (nil? (get row field)))
                (assoc row field v)
                row)))
          row fields))

(defn new-run
  ([rid name]
   (let [id (if (value/present rid)
              rid
              (if (value/present name)
                (str "name-only:" (state/value-text name))
                "name-only:"))]
     (state/omap
      "id" id
      "name" name
      "task" nil
      "role" nil
      "model" nil
      "project" nil
      "project_id" nil
      "worktree" nil
      "cwd" nil
      "parent" nil
      "address" nil
      "state" "unknown"
      "started_at" nil
      "ended_at" nil
      "acceptance" nil
      "delivery" "unknown"
      "report" nil
      "_sort" -1))))

(defn apply-report [row report]
  (if (and (map? report) (seq report))
    (let [text (get report "text")
          delivered (get report "delivered")
          row (-> row
                  (assoc "report" (when (string? text) text))
                  (assoc "delivery" (cond
                                      (true? delivered) "sent"
                                      (false? delivered) "saved"
                                      :else "unknown"))
                  (assoc "acceptance" (acceptance-summary report)))]
      (if (string? (get report "report_path"))
        (assoc row "report_path" (get report "report_path"))
        row))
    row))

(defn modern-rows [entries]
  (reduce-kv
   (fn [rows rid grouped]
     (let [start (latest-event grouped ["start"])
           earliest (reduce (fn [best entry]
                              (if-let [at (when (start-event? entry) (entry-at entry))]
                                (if (nil? best) at (min best at))
                                best))
                            nil grouped)]
       (assoc rows rid (finish-row (new-run rid (some entry-name grouped)) grouped start earliest true))))
   (state/omap)
   (group-entries run-id entries)))

(defn name-match [entry start]
  (loop [evidence 0
         fields ["project_id" "worktree" "cwd" "parent" "project" "task"]]
    (if (empty? fields)
      (pos? evidence)
      (let [field (first fields)
            v (get entry field)]
        (if (nil? v)
          (recur evidence (rest fields))
          (if (= (get start field) v)
            (recur (inc evidence) (rest fields))
            false))))))

(defn name-only-rows [entries excluded-names]
  (let [names (group-entries (fn [entry]
                               (when-not (run-id entry)
                                 (let [name (entry-name entry)]
                                   (when (and name (not (contains? excluded-names name)))
                                     name))))
                             entries)]
    (reduce-kv
     (fn [rows name grouped]
       (let [starts (filterv start-event? grouped)
             [start relevant]
             (if (> (count starts) 1)
               [(reduce (fn [best entry]
                          (if (> (or (entry-at entry) -1)
                                 (or (entry-at best) -1))
                            entry
                            best))
                        starts)
                (filter (fn [entry]
                          (= 1 (count (filter #(name-match entry %) starts))))
                        grouped)]
               [(first starts) grouped])]
         (assoc rows name (finish-row (new-run nil name) relevant start (entry-at start) false))))
     (state/omap)
     names)))

(defn live-started-at [terminal]
  (loop [keys ["started_at" "created_at"]]
    (if (seq keys)
      (let [k (first keys)
            converted (epoch (get terminal k))]
        (if (some? converted)
          converted
          (recur (rest keys))))
      (let [value (get terminal "created_ms")]
        (when (number? value)
          (value/div-floor (long value) 1000))))))

(defn live-model [labels]
  (let [agent (value/present (get labels "agent"))
        model (value/present (get labels "model"))]
    (if (and agent model (not (str/includes? model ":")))
      (str agent ":" model)
      (or model agent ""))))

(defn runs [entries live]
  (let [grades (into {} (for [entry entries
                              :when (and (= (get entry "event") "grade")
                                         (string? (get entry "grade"))
                                         (nil? (run-id entry)))]
                          [(entry-name entry) (get entry "grade")]))
        ;; `ask --grade` knows only the child's name, not its run id.
        modern (reduce-kv (fn [rows rid row]
                            (assoc rows rid (if (nil? (get row "grade"))
                                              (assoc row "grade" (get grades (get row "name")))
                                              row)))
                          (state/omap) (modern-rows entries))
        live-ids (atom #{})
        live-names (atom #{})]
    (doseq [terminal live]
      (let [labels (get terminal "labels")
            rid (get labels "run_id")]
        (if (some? rid)
          (swap! live-ids conj (state/value-text rid))
          (let [name (or (value/present (get terminal "name")) (value/present (get terminal "address")))]
            (when name
              (swap! live-names conj name))))))
    (let [name-only (name-only-rows entries @live-names)
          live-result
          (mapv
           (fn [terminal]
             (let [labels (get terminal "labels")
                   rid-raw (get labels "run_id")
                   rid (when (some? rid-raw) (state/value-text rid-raw))
                   name (or (value/present (get terminal "name")) (value/present (get terminal "address")) "")
                   base (if (value/present rid)
                          (get modern rid)
                          (get name-only name))
                   row (if (some? base)
                         (-> (copy-omap base)
                             (dissoc "_sort")
                             (dissoc "_accept_n"))
                         (dissoc (new-run rid name) "_sort"))
                   row (-> row
                           (assoc "id" (if (value/present rid)
                                         rid
                                         (str "name-only:" (state/value-text name))))
                           (assoc "name" name)
                           (assoc "address" (value/present (get terminal "address")))
                           (assoc "state" (or (value/present (get-in terminal ["status" "state"]))
                                              (value/present (get terminal "state"))
                                              "unknown"))
                           (assoc "ended_at" nil))
                   row (if (nil? (get row "started_at"))
                         (assoc row "started_at" (live-started-at terminal))
                         row)
                   row (if (some? (get labels "task"))
                         (assoc row "task" (get labels "task"))
                         row)
                   row (if (some? (get labels "role"))
                         (assoc row "role" (get labels "role"))
                         row)
                   model (live-model labels)
                   row (if (seq model)
                         (assoc row "model" model)
                         row)
                   row (reduce (fn [r f]
                                 (let [v (get labels f)]
                                   (if (some? v) (assoc r f v) r)))
                               row
                               ["project_id" "project" "worktree" "cwd" "parent"])
                   row (if-let [kit (value/present (get labels "kit"))]
                         (assoc row "kit" kit)
                         row)
                   row (if (some? (get terminal "parent"))
                         (assoc row "parent" (get terminal "parent"))
                         row)]
               row))
           live)
          historical (into []
                           (concat
                            (for [[rid row] modern
                                  :when (not (contains? @live-ids rid))]
                              row)
                            ;; Gate and grade events alone are not a delegation.
                            (filter #(get % "task") (vals name-only))))
          sorted (sort-by #(get % "_sort" -1)
                          (fn [a b] (compare b a))
                          historical)
          hist-out (mapv #(dissoc % "_sort") (take 15 sorted))]
      (into (vec live-result) hist-out))))

(defn- group-entries [key-fn entries]
  (reduce (fn [groups entry]
            (if-let [key (key-fn entry)]
              (update groups key (fnil conj []) entry)
              groups))
          (state/omap) entries))

(defn- start-event? [entry]
  (= (get entry "event") "start"))

(def ^:private run-fields
  ["task" "role" "model" "project" "project_id" "worktree" "cwd" "parent"])

(defn- finish-row [row entries start started-at rename-from-report?]
  (let [report (latest-event entries ["report"])
        end (latest-event entries ["done" "exit"])
        grade (latest-event entries ["grade"])
        progress (latest-event entries ["progress"])
        row (if progress
              (assoc row "progress" (state/omap "text" (get progress "text") "done" (get progress "done")
                                                "total" (get progress "total") "at" (entry-at progress)))
              row)
        row (if start
              (let [kits (get start "kit")
                    row (merge-canonical (assoc row "started_at" started-at) start run-fields)
                    row (cond-> row
                          (seq kits) (assoc "kit" (if (string? kits) kits (str/join "," kits))))]
                (if (nil? (get row "task"))
                  (assoc row "task" (get start "text"))
                  row))
              row)
        row (if report
              (let [row (if rename-from-report?
                          (assoc row "name" (or (entry-name report) (get row "name")))
                          row)]
                (apply-report (merge-canonical row report run-fields) report))
              row)
        row (if (string? (get grade "grade"))
              (assoc row "grade" (get grade "grade"))
              row)
        row (cond
              end
              (let [exit? (= (get end "event") "exit")
                    row (assoc row "ended_at" (entry-at end) "state" (if exit? "exited" "closed"))
                    code (get end "exit_code" (get end "code"))]
                (cond-> row
                  (and exit? (number? code)) (assoc "exit_code" code)))

              report
              (assoc row "ended_at" (entry-at report) "state" "reported")

              :else row)
        accept-n (get start "accept_n")
        sort-at (reduce (fn [best entry]
                          (max best (or (entry-at entry) -1)))
                        (max -1 (or (entry-at start) -1))
                        entries)]
    (cond-> (assoc row "_sort" sort-at)
      (and (nil? report) (integer? accept-n)) (assoc "accept_n" accept-n))))

(defn- copy-omap [m]
  (reduce (fn [acc [k v]] (assoc acc k v)) (state/omap) m))
