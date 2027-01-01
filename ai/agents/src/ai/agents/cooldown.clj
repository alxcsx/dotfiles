(ns ai.agents.cooldown
  "Models to skip for a while after a model error, and what kind of error it was."
  (:require [ai.agents.quota :as quota]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare entry-path wait-seconds number)

(def ^:private default-seconds (* 30 60))
(def ^:private max-seconds (* 31 86400))

(def ^:private kind-patterns
  ;; First match wins: a 403 that speaks of credits is quota, not login.
  [["quota" (re-pattern (str "(?i)quota|usage.?limit|limit.?reached|rate.?limit|too many requests|free usage"
                             "|insufficient.{0,20}(balance|credit|fund)|billing|payment required"))]
   ["login" (re-pattern (str "(?i)providerautherror|unauthori[sz]ed|authenticat|invalid.{0,10}api.?key"
                             "|api.?key.{0,20}(missing|invalid)|token.{0,20}(expired|revoked)"
                             "|log.?in again|not logged in|credential|on_hold|not_allowed"))]
   ["outage" (re-pattern (str "(?i)overloaded|unavailable|server.?error|bad gateway|timed? ?out|econn|enotfound"
                              "|fetch failed|network|socket|connection"
                              "|model.{0,60}(not.?found|not supported|does not exist)"))]])

(def ^:private status-kinds
  {401 "login" 403 "login" 402 "quota" 429 "quota" 404 "outage" 408 "outage"})

(defn kind
  "quota, login, outage, deadline, stalled, exited or error (the last four say nothing
  about the model's availability)."
  [{:strs [name status message] :as packet}]
  (let [said (str name " " message)
        status (number status)]
    (or (#{"deadline" "stalled" "exited"} (get packet "kind"))
        (some (fn [[kind pattern]] (when (re-find pattern said) kind)) kind-patterns)
        (get status-kinds (some-> status long))
        (when (and status (>= status 500)) "outage")
        "error")))

(defn until
  "Epoch second the model may be used again: `reset`, `retry_after`, a wait named
  in the message, or 30 minutes."
  [now {:strs [reset retry_after message]}]
  (let [wait (or (some-> (number reset) (- now))
                 (number retry_after)
                 (wait-seconds message)
                 default-seconds)
        wait (if (pos? wait) wait default-seconds)]
    (long (+ now (-> wait (max 60) (min max-seconds))))))

(defn record!
  "Skip agent:model until the given time. One file per model, so writers never race."
  [ctx id kind until message]
  (state/write-json! (entry-path ctx id)
                     (state/omap "id" id "kind" kind "until" until "text" message)))

(defn active
  "id -> entry of the models to skip now."
  [ctx]
  (let [dir (state/cooldown-dir (:env ctx))
        now ((:now-fn ctx))]
    (into {} (for [path (when (fs/directory? dir) (fs/glob dir "*.json"))
                   :let [{:strs [id until] :as entry} (state/read-json path)]
                   :when (and (string? id) (number? until) (> until now))]
               [id entry]))))

(defn entry-for
  "The entry of `cooling` (see `active`) that rules out agent:model: its own, or the
  quota error of another model of its pool."
  [cooling agent model]
  (let [pool (quota/quota-row agent model)]
    (or (get cooling (str agent ":" model))
        ;; opencode's free models have no measured pool in common.
        (when-not (= "opencode" pool)
          (some (fn [{:strs [id kind] :as entry}]
                  (when (and (= "quota" kind)
                             (= pool (apply quota/quota-row (str/split id #":" 2))))
                    entry))
                (vals cooling))))))

(defn clear! [ctx id]
  (fs/delete-if-exists (entry-path ctx id)))

(defn describe [{:strs [id kind until]}]
  (str id " until "
       (.format (java.time.format.DateTimeFormatter/ofPattern "MMM d HH:mm" java.util.Locale/ENGLISH)
                (.atZone (java.time.Instant/ofEpochSecond (long until)) (java.time.ZoneId/systemDefault)))
       " (" kind ")"))

(defn- entry-path [ctx id]
  (state/join-path (state/cooldown-dir (:env ctx)) (str (state/sha1-hex id) ".json")))

(defn- wait-seconds
  "Seconds in `try again in 3h 20m` or `resets in 45 seconds`, or nil."
  [message]
  (when-let [[_ span] (re-find #"(?ix)\b(?:in|after)\s+
                                 ((?:\d+(?:\.\d+)?\s*(?:days?|hours?|hrs?|minutes?|mins?|seconds?|secs?|[dhms])(?![a-z])[\s,]*)+)"
                               (text/slice-code-points (str message) 0 2000))]
    (reduce + (for [[_ n unit] (re-seq #"(?i)(\d+(?:\.\d+)?)\s*([dhms])" span)]
                (* (parse-double n) (get {"d" 86400 "h" 3600 "m" 60 "s" 1} (str/lower-case unit)))))))

(defn- number [v]
  (cond (number? v) (double v)
        (value/present v) (parse-double (str v))))
