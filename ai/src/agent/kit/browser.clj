(ns agent.kit.browser
  "Screenshots of a page at exact viewport sizes, through Chromium's DevTools socket.
  `chromium --screenshot --window-size` cannot do phones: its layout is never narrower than 500px."
  (:require [agent.spec :as spec]
            [agent.state :as state]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as process]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def step-timeout-ms 20000)
(def settle-ms
  "Time after the load event for fonts, scripts and intro motion."
  800)

(declare chromium-bin start-page! connect! call! wait-for)

(defn screenshots!
  "Write one PNG per {:png :width :height :mobile?} of `url`; dies when Chromium fails."
  [ctx url shots]
  (let [bin (chromium-bin ctx)
        profile (str (fs/create-temp-dir {:prefix "agent-kit-chromium-"}))
        browser (process/process
                 [bin "--headless=new" "--no-sandbox" "--disable-gpu" "--disable-dev-shm-usage"
                  "--hide-scrollbars" "--remote-debugging-port=0"
                  (str "--user-data-dir=" profile) "about:blank"]
                 {:env (assoc (:env ctx) "TMPDIR" profile)
                  :out (fs/file profile "chromium.log") :err :out})]
    (try
      (let [session (connect! (start-page! profile))]
        (call! session "Page.enable" {})
        (doseq [{:keys [png width height mobile?]} shots]
          (call! session "Emulation.setDeviceMetricsOverride"
                 {"width" width "height" height "deviceScaleFactor" 1 "mobile" (boolean mobile?)})
          (reset! (:loaded session) false)
          (when-let [why (get (call! session "Page.navigate" {"url" url}) "errorText")]
            (spec/die (str "design shot: cannot open " url ": " why)))
          (wait-for "the page to load" #(deref (:loaded session)))
          (Thread/sleep (long settle-ms))
          (fs/write-bytes png (.decode (Base64/getDecoder)
                                       ^String (get (call! session "Page.captureScreenshot" {"format" "png"}) "data")))))
      (finally
        (process/destroy-tree browser)
        (deref browser 5000 nil)
        (try (fs/delete-tree profile) (catch Exception _ nil))))))

(defn- start-page!
  "Wait for Chromium to publish its port; return the DevTools address of its page."
  [profile]
  (let [port-file (fs/path profile "DevToolsActivePort")
        port (wait-for "chromium to start"
                       #(when (fs/exists? port-file)
                          (not-empty (first (str/split-lines (slurp (str port-file)))))))]
    (wait-for "chromium's page"
              #(->> (state/parse-json (:body (http/get (str "http://127.0.0.1:" port "/json/list"))))
                    (some (fn [target]
                            (when (= "page" (get target "type"))
                              (get target "webSocketDebuggerUrl"))))))))

(defn- connect! [address]
  (let [replies (atom {})
        loaded (atom false)
        buffer (StringBuilder.)
        receive (fn [text]
                  (let [{:strs [id method] :as message} (state/parse-json text)]
                    (cond
                      id (swap! replies assoc id message)
                      (= method "Page.loadEventFired") (reset! loaded true))))]
    {:replies replies
     :loaded loaded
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
  [{:keys [socket replies ids]} method params]
  (let [id (swap! ids inc)]
    (ws/send! socket (state/json-string {"id" id "method" method "params" params}))
    (let [reply (wait-for method #(get @replies id))]
      (when-let [problem (get reply "error")]
        (spec/die (str "design shot: " method ": " (get problem "message"))))
      (get reply "result"))))

(defn- wait-for [what ready]
  (let [deadline (+ (System/currentTimeMillis) step-timeout-ms)]
    (loop []
      (or (ready)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 25) (recur))
            (spec/die (str "design shot: timed out waiting for " what)))))))

(defn- chromium-bin [ctx]
  (or (some (:which-fn ctx) ["chromium" "chromium-browser" "google-chrome" "chrome"])
      (spec/die "design shot needs chromium")))
