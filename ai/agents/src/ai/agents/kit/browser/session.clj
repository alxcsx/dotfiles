(ns ai.agents.kit.browser.session
  "What both browser engines share: a browser process in a throwaway profile and a
  JSON command socket to it."
  (:require [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as process]
            [clojure.string :as str]))

(def step-timeout-ms 20000)
(def load-timeout-ms
  "Some sites never fire the load event; a third-party page is captured as it is after this."
  15000)

(declare read-log-excerpt)

(defn with-browser
  "Start `(argv profile)` with environment `(env profile)` in a new temporary profile
  and call `(f process profile log-file)`; the browser and profile never outlive it."
  [{:keys [prefix argv env]} f]
  (let [profile (str (fs/create-temp-dir {:prefix prefix}))
        log-file (fs/file profile "browser.log")]
    (try
      (let [browser (process/process (argv profile) {:env (env profile) :out log-file :err :out})]
        (try
          (f browser profile log-file)
          (finally
            (process/destroy-tree browser)
            (deref browser 5000 nil))))
      (finally
        (try (fs/delete-tree profile) (catch Exception _ nil))))))

(defn wait-for [label what ready]
  (let [deadline (+ (System/currentTimeMillis) step-timeout-ms)]
    (loop []
      (or (ready)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 25) (recur))
            (spec/die (str label ": timed out waiting for " what)))))))

(defn check-alive
  "Call `(die excerpt)` with the end of the log when the browser has exited."
  [browser log-file die]
  (when-not (.isAlive ^Process (:proc browser))
    (Thread/sleep 50)
    (die (read-log-excerpt log-file))))

(defn connect!
  "Open the command socket; `on-event` gets the method and params of every event."
  [address on-event]
  (let [replies (atom {})
        buffer (StringBuilder.)
        receive (fn [text]
                  (let [{:strs [id method params] :as message} (state/parse-json text)]
                    (if id
                      (swap! replies assoc id message)
                      (on-event method params))))]
    {:replies replies
     :ids (atom 0)
     :socket (ws/websocket {:uri address
                            :on-message (fn [_ data last?]
                                          (.append buffer ^CharSequence data)
                                          (when last?
                                            (let [text (str buffer)]
                                              (.setLength buffer 0)
                                              (receive text))))})}))

(defn send!
  "Send one command without waiting; returns its id."
  [{:keys [socket ids]} method params]
  (let [id (swap! ids inc)]
    (ws/send! socket (state/json-string {"id" id "method" method "params" params}))
    id))

(defn call!
  "Send one command and wait for its result; dies on an error reply (DevTools and
  BiDi shapes)."
  [{:keys [replies] :as session} label method params]
  (let [id (send! session method params)
        reply (wait-for label method #(get @replies id))]
    (when-let [problem (get reply "error")]
      (spec/die (str label ": " method ": " (or (get reply "message") (get problem "message")))))
    (get reply "result")))

(defn- read-log-excerpt [log-file]
  (try
    (when (fs/regular-file? log-file)
      (let [s (str/trim (slurp (str log-file)))]
        (when-not (str/blank? s)
          (let [line (first (remove str/blank? (reverse (str/split-lines s))))]
            (if (and line (> (count line) 200))
              (subs line 0 200)
              (or line ""))))))
    (catch Exception _ "")))
