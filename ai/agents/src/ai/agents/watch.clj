(ns ai.agents.watch
  "Watch one child from outside until it reports, so none can stall silently.
  Reads only the state hc already keeps: no model is called and no token spent.
  `ask` starts one detached watcher per child (`ask --watch`). It ends when the child
  has reported or is gone, when the parent is gone, or after a day."
  (:require [ai.agents.private :as private]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare step observe closed-by-ask? screen-tail child-text told-at)

(def poll-seconds 15)
(def ^:private error-seconds 30)
(def ^:private told-slack 10)
(def ^:private gone-polls 3)
(def ^:private max-seconds 86400)

(defn told-path
  "Touched whenever the parent is told that this child failed."
  [env name]
  (state/join-path (state/reported-dir env)
                   (str (str/replace (str name) #"[^A-Za-z0-9._-]+" "_") ".failed")))

(defn run
  "Watch child `name`. `idle-s`: how long it may sit idle without a report;
  `checkin-m`: minutes of work between check-ins, 0 for never.
  Calls (fail! child packet) and (checkin! child packet)."
  [ctx {:keys [name idle-s checkin-m marker fail! checkin!]}]
  (let [now #((:now-fn ctx))
        started (now)
        limits {:idle-s idle-s :checkin-s (* 60 checkin-m)}]
    (try
      (loop [seen {:active started :busy nil :sent 0 :misses 0}
             child nil]
        (let [terminal (try (spawn/terminal ctx name) (catch Exception _ nil))
              child (or terminal child)
              [seen action] (step seen (observe ctx marker name terminal (now)) limits)
              local? (private/child? (:env ctx) (get child "labels"))
              quiet (long (- (now) (:active seen)))]
          (try
            (case action
              ;; The failure keeps its own words: they tell a quota error from an outage.
              :error (fail! child {"message" (child-text ctx child name local?)})
              :stalled (fail! child {"kind" "stalled"
                                     "message" (str "no report after " quiet "s idle"
                                                    (when-not local? (str ". Screen: " (screen-tail ctx name))))})
              :checkin (checkin! child {"minutes" (* checkin-m (:sent seen))
                                        "note" (if local? "" (str (get-in child ["status" "msg"])))})
              :gone (when (and child (not (closed-by-ask? ctx name)))
                      (fail! child {"kind" "exited" "message" "its program ended without a report"}))
              nil)
            (catch Exception _ nil))
          (when-not (or (#{:stop :gone} action) (> (- (now) started) max-seconds))
            ((:sleep-fn ctx) poll-seconds)
            (recur seen child))))
      (finally
        (fs/delete-if-exists (told-path (:env ctx) name))))
    0))

(defn step
  "Next [seen action] for one look at the child. `seen` keeps when it was last
  :active, since when it is :busy, the check-ins :sent, its :turn and the :misses in a row."
  [{:keys [active busy sent misses] :as seen}
   {:keys [now state turn reported? orphan? told]}
   {:keys [idle-s checkin-s]}]
  (let [misses (if (= :missing state) (inc misses) 0)
        moved? (and turn (:turn seen) (not= turn (:turn seen)))
        working? (contains? #{"working" "blocked"} state)
        active (if (or working? moved?) now active)
        busy (when working? (or busy now))
        sent (if busy sent 0)
        seen (assoc seen :misses misses :active active :busy busy :sent sent :turn (or turn (:turn seen)))
        quiet (- now active)
        ;; The agent's own failure hook may run a little before hc shows the end of the turn.
        told? (and told (>= told (- active told-slack)))]
    (cond
      (or reported? orphan?) [seen :stop]
      (or (= :finished state) (>= misses gone-polls)) [seen (if told? :stop :gone)]
      (= :missing state) [seen nil]
      (and (= "working" state) (pos? checkin-s) (>= (- now busy) (* checkin-s (inc sent))))
      [(update seen :sent inc) :checkin]
      (or working? told?) [seen nil]
      (and (= "error" state) (>= quiet error-seconds)) [seen :error]
      (and (not= "error" state) (>= quiet idle-s)) [seen :stalled]
      :else [seen nil])))

(defn- observe [ctx marker name terminal now]
  (let [parent (get terminal "parent")]
    {:now now
     :state (cond
              (nil? terminal) :missing
              (not= "live" (get terminal "state")) :finished
              :else (get-in terminal ["status" "state"]))
     :turn (get terminal "turn")
     :reported? (fs/exists? marker)
     :orphan? (and (value/present parent)
                   (let [{:strs [state]} (spawn/terminal ctx parent)]
                     (and state (not= "live" state))))
     :told (told-at ctx name)}))

(defn- told-at [ctx name]
  (let [path (told-path (:env ctx) name)]
    (when (fs/exists? path)
      (/ (fs/file-time->millis (fs/last-modified-time path)) 1000.0))))

(defn- closed-by-ask? [ctx name]
  (some #(and (= name (get % "name")) (= "done" (get % "event")))
        (state/read-journal (state/history-path (:env ctx)))))

(defn- child-text
  "The child's own error message, else its screen; a local-only child's screen is not read."
  [ctx child name local?]
  (or (value/present (get-in child ["status" "msg"]))
      (if local? "" (screen-tail ctx name))))

(defn- screen-tail
  "The last lines of the child's screen that say something."
  [ctx name]
  (let [lines (->> (text/split-lines-or-empty (:out (spec/run ctx [(:hc ctx) "read" name] {:timeout 10})))
                   (map #(str/trim (str/replace % #"[\u2500-\u259f]+" " ")))
                   (filter #(re-find #"\p{L}{2}" %)))
        tail (str/join " | " (take-last 6 lines))]
    (text/slice-code-points tail (max 0 (- (text/code-point-count tail) 220)) (text/code-point-count tail))))
