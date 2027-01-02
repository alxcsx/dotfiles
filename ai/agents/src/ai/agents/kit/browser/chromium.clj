(ns ai.agents.kit.browser.chromium
  "Chromium through its DevTools socket. `chromium --screenshot --window-size` cannot
  do phones: its layout is never narrower than 500px."
  (:require [ai.agents.kit.browser.session :as session]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.string :as str]))

(declare chromium-bin page-address page)

(defn with-page
  "Call `f` with a page of a new headless Chromium (see `ai.agents.kit.browser/browse!`)."
  [ctx {:keys [sandbox? check-status? label]} f]
  (let [bin (chromium-bin ctx label)]
    (session/with-browser
      {:prefix "agent-kit-chromium-"
       :argv (fn [profile]
               (into [bin "--headless=new"]
                     (concat (if (false? sandbox?)
                               ["--no-sandbox" "--disable-gpu"]
                               ["--use-angle=gl" "--ignore-gpu-blocklist"]) ; many sites draw with WebGL
                             ["--disable-dev-shm-usage" "--hide-scrollbars"
                              "--remote-debugging-port=0"
                              ;; On macOS a new profile can block the first navigation on the Keychain.
                              "--use-mock-keychain" (str "--user-data-dir=" profile) "about:blank"])))
       :env (fn [profile]
              (assoc (:env ctx) "TMPDIR" profile "XDG_CONFIG_HOME" profile "XDG_CACHE_HOME" profile))}
      (fn [browser profile log-file]
        (f (page (page-address browser profile log-file sandbox? label) check-status? label))))))

(defn- page-address
  "Wait for Chromium to publish its port; return the DevTools address of its page."
  [browser profile log-file sandbox? label]
  (let [port-file (fs/path profile "DevToolsActivePort")
        die (fn [excerpt]
              (if sandbox?
                (spec/die (str label ": Chromium could not start with its sandbox enabled "
                               "(likely inside a child sandbox); run `agent-kit " label "` outside it"
                               (when (seq excerpt) (str " (" excerpt ")"))))
                (spec/die (str label ": Chromium exited before starting"
                               (when (seq excerpt) (str ": " excerpt))))))
        port (session/wait-for label "chromium to start"
                               #(do
                                  (session/check-alive browser log-file die)
                                  (when (fs/exists? port-file)
                                    (not-empty (first (str/split-lines (slurp (str port-file))))))))]
    (session/wait-for label "chromium's page"
                      #(do
                         (session/check-alive browser log-file die)
                         (->> (state/parse-json (:body (http/get (str "http://127.0.0.1:" port "/json/list"))))
                              (some (fn [target]
                                      (when (= "page" (get target "type"))
                                        (get target "webSocketDebuggerUrl")))))))))

(defn- page [address check-status? label]
  (let [loaded (atom false)
        doc-status (atom nil)
        main-frame (atom nil)
        socket (session/connect!
                address
                (fn [method params]
                  (case method
                    "Page.loadEventFired" (reset! loaded true)
                    "Network.responseReceived"
                    (let [status (get-in params ["response" "status"])]
                      (when (and (= "Document" (get params "type"))
                                 (integer? status)
                                 (or (nil? @main-frame) (= (get params "frameId") @main-frame)))
                        (reset! doc-status status)))
                    nil)))
        call! (fn [method params] (session/call! socket label method params))]
    (call! "Page.enable" {})
    (when check-status?
      (call! "Network.enable" {}))
    (reset! main-frame (get-in (call! "Page.getFrameTree" {}) ["frameTree" "frame" "id"]))
    {:open! (fn [url {:keys [width height mobile?]}]
              (call! "Emulation.setDeviceMetricsOverride"
                     {"width" width "height" height "deviceScaleFactor" 1 "mobile" (boolean mobile?)})
              (reset! loaded false)
              (reset! doc-status nil)
              (when-let [why (get (call! "Page.navigate" {"url" url}) "errorText")]
                (spec/die (str label ": cannot open " url ": " why)))
              (let [deadline (+ (System/currentTimeMillis) session/load-timeout-ms)]
                (session/wait-for label "the page to load"
                                  #(or @loaded
                                       (and check-status? (some? @doc-status) (> (System/currentTimeMillis) deadline)))))
              @doc-status)
     :eval! (fn [js what]
              (let [res (call! "Runtime.evaluate"
                               {"expression" js "returnByValue" true "awaitPromise" true "timeout" 5000})]
                (when-let [ex (get res "exceptionDetails")]
                  (spec/die (str label ": page " what " failed: "
                                 (or (get-in ex ["exception" "description"]) (get ex "text") "error"))))
                (get-in res ["result" "value"])))
     :screenshot! (fn [] (get (call! "Page.captureScreenshot" {"format" "png"}) "data"))}))

(defn- chromium-bin [ctx label]
  (or (some (:which-fn ctx) ["chromium" "chromium-browser" "google-chrome" "chrome"])
      (spec/die (str label " needs chromium"))))
