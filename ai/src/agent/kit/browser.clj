(ns agent.kit.browser
  "Screenshots and page measurements at exact viewport sizes, through Chromium's
  DevTools socket. `chromium --screenshot --window-size` cannot do phones: its
  layout is never narrower than 500px."
  (:require [agent.spec :as spec]
            [agent.state :as state]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as process]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def step-timeout-ms 20000)
(def load-timeout-ms
  "Some sites never fire the load event; a third-party page is captured as it is after this."
  15000)
(def settle-ms
  "Time after the load event for fonts, scripts and intro motion."
  800)

(declare chromium-bin start-page! connect! call! wait-for wait-for-load read-log-excerpt)

(defn browse!
  "Open `url` in headless Chromium, write one PNG per {:png :width :height :mobile?}
  in `shots`, and optionally run `measure-js` on the first loaded page.
  Uses Chromium's own sandbox unless `:sandbox? false` is passed explicitly.
  Returns {:status int-or-nil :measured value-or-nil}."
  ([ctx url shots] (browse! ctx url shots {}))
  ([ctx url shots {:keys [sandbox? check-status? declutter-js measure-js label settle]
                   :or {sandbox? true check-status? false label "design ref add" settle settle-ms}}]
   (let [bin (chromium-bin ctx label)
         profile (str (fs/create-temp-dir {:prefix "agent-kit-chromium-"}))
         log-file (fs/file profile "chromium.log")
         argv (into [bin "--headless=new"]
                    (concat (if (false? sandbox?)
                              ["--no-sandbox" "--disable-gpu"]
                              ["--use-angle=gl" "--ignore-gpu-blocklist"]) ; many sites draw with WebGL
                            ["--disable-dev-shm-usage" "--hide-scrollbars"
                             "--remote-debugging-port=0" (str "--user-data-dir=" profile) "about:blank"]))
         browser (process/process
                  argv
                  {:env (assoc (:env ctx)
                               "TMPDIR" profile
                               "XDG_CONFIG_HOME" profile
                               "XDG_CACHE_HOME" profile)
                   :out log-file :err :out})]
     (try
       (let [session (connect! (start-page! browser profile log-file sandbox? label))]
         (call! session label "Page.enable" {})
         (when check-status?
           (call! session label "Network.enable" {}))
         (let [frame-id (get-in (call! session label "Page.getFrameTree" {}) ["frameTree" "frame" "id"])]
           (reset! (:main-frame session) frame-id))
         (loop [idx 0
                remaining shots
                first-status nil
                measured nil]
           (if-let [{:keys [png width height mobile?]} (first remaining)]
             (do
               (call! session label "Emulation.setDeviceMetricsOverride"
                      {"width" width "height" height "deviceScaleFactor" 1 "mobile" (boolean mobile?)})
               (reset! (:loaded session) false)
               (reset! (:doc-status session) nil)
               (when-let [why (get (call! session label "Page.navigate" {"url" url}) "errorText")]
                 (spec/die (str label ": cannot open " url ": " why)))
               (wait-for-load session label check-status?)
               (let [status (or first-status @(:doc-status session))]
                 (if (and check-status? (integer? status) (>= status 400))
                   {:status status :measured nil}
                   (do
                     (Thread/sleep (long settle))
                     (when (string? declutter-js)
                       (let [res (call! session label "Runtime.evaluate"
                                        {"expression" declutter-js
                                         "returnByValue" true
                                         "awaitPromise" false
                                         "timeout" 5000})]
                         (when-let [ex (get res "exceptionDetails")]
                           (spec/die (str label ": page declutter failed: "
                                          (or (get-in ex ["exception" "description"])
                                              (get ex "text") "error"))))))
                     (let [m (if (and (zero? idx) (string? measure-js))
                               (let [res (call! session label "Runtime.evaluate"
                                                {"expression" measure-js
                                                 "returnByValue" true
                                                 "awaitPromise" false
                                                 "timeout" 5000})]
                                 (when-let [ex (get res "exceptionDetails")]
                                   (spec/die (str label ": page measurement failed: "
                                                  (or (get-in ex ["exception" "description"])
                                                      (get ex "text") "error"))))
                                 (get-in res ["result" "value"]))
                               measured)]
                       (if (and check-status? (map? m) (true? (get m "has_password")))
                         {:status status :measured m}
                         (do
                           (fs/write-bytes
                            png
                            (.decode (Base64/getDecoder)
                                     ^String (get (call! session label "Page.captureScreenshot" {"format" "png"})
                                                  "data")))
                           (recur (inc idx) (rest remaining) status m))))))))
             {:status first-status :measured measured})))
       (finally
         (process/destroy-tree browser)
         (deref browser 5000 nil)
         (try (fs/delete-tree profile) (catch Exception _ nil)))))))

(defn screenshots!
  "Write one PNG per {:png :width :height :mobile?} of `url` for `design shot`;
  dies when Chromium fails."
  [ctx url shots]
  (browse! ctx url shots {:sandbox? false :check-status? false :label "design shot"})
  nil)

(defn- start-page!
  "Wait for Chromium to publish its port; return the DevTools address of its page."
  [browser profile log-file sandbox? label]
  (let [port-file (fs/path profile "DevToolsActivePort")
        proc ^Process (:proc browser)
        check-alive (fn []
                      (when-not (.isAlive proc)
                        (Thread/sleep 50)
                        (let [excerpt (read-log-excerpt log-file)]
                          (if sandbox?
                            (spec/die (str label ": Chromium could not start with its sandbox enabled "
                                           "(likely inside a child sandbox); run `agent-kit design ref add` outside it"
                                           (when (seq excerpt) (str " (" excerpt ")"))))
                            (spec/die (str label ": Chromium exited before starting"
                                           (when (seq excerpt) (str ": " excerpt))))))))
        port (wait-for label "chromium to start"
                       #(do
                          (check-alive)
                          (when (fs/exists? port-file)
                            (not-empty (first (str/split-lines (slurp (str port-file))))))))]
    (wait-for label "chromium's page"
              #(do
                 (check-alive)
                 (->> (state/parse-json (:body (http/get (str "http://127.0.0.1:" port "/json/list"))))
                      (some (fn [target]
                              (when (= "page" (get target "type"))
                                (get target "webSocketDebuggerUrl")))))))))

(defn- connect! [address]
  (let [replies (atom {})
        loaded (atom false)
        doc-status (atom nil)
        main-frame (atom nil)
        buffer (StringBuilder.)
        receive (fn [text]
                  (let [{:strs [id method params] :as message} (state/parse-json text)]
                    (cond
                      id (swap! replies assoc id message)
                      (= method "Page.loadEventFired") (reset! loaded true)
                      (= method "Network.responseReceived")
                      (let [status (get-in params ["response" "status"])
                            frame (get params "frameId")]
                        (when (and (= "Document" (get params "type"))
                                   (integer? status)
                                   (or (nil? @main-frame) (= frame @main-frame)))
                          (reset! doc-status status))))))]
    {:replies replies
     :loaded loaded
     :doc-status doc-status
     :main-frame main-frame
     :ids (atom 0)
     :socket (ws/websocket {:uri address
                            :on-message (fn [_ data last?]
                                          (.append buffer ^CharSequence data)
                                          (when last?
                                            (let [text (str buffer)]
                                              (.setLength buffer 0)
                                              (receive text))))})}))

(defn- call!
  "Send one DevTools command and wait for its result."
  [{:keys [socket replies ids]} label method params]
  (let [id (swap! ids inc)]
    (ws/send! socket (state/json-string {"id" id "method" method "params" params}))
    (let [reply (wait-for label method #(get @replies id))]
      (when-let [problem (get reply "error")]
        (spec/die (str label ": " method ": " (get problem "message"))))
      (get reply "result"))))

(defn- wait-for [label what ready]
  (let [deadline (+ (System/currentTimeMillis) step-timeout-ms)]
    (loop []
      (or (ready)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 25) (recur))
            (spec/die (str label ": timed out waiting for " what)))))))

(defn- wait-for-load
  "Wait for the load event. With `lenient?`, go on without it once the server has answered."
  [{:keys [loaded doc-status]} label lenient?]
  (let [deadline (+ (System/currentTimeMillis) load-timeout-ms)]
    (wait-for label "the page to load"
              #(or @loaded
                   (and lenient? (some? @doc-status) (> (System/currentTimeMillis) deadline))))))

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

(defn- chromium-bin [ctx label]
  (or (some (:which-fn ctx) ["chromium" "chromium-browser" "google-chrome" "chrome"])
      (spec/die (str label " needs chromium"))))
