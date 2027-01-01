(ns ai.agents.kit.browser.firefox
  "Stock Firefox through WebDriver BiDi (https://w3c.github.io/webdriver-bidi/).
  Its content sandbox always stays on. BiDi has no mobile emulation, so a phone is
  the exact phone viewport with a desktop user agent."
  (:require [ai.agents.kit.browser.session :as session]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]))

(def ^:private prefs
  "Overlay scrollbars take no layout width, so the page gets the whole viewport."
  "user_pref(\"ui.useOverlayScrollbars\", 1);\n")

(declare firefox-bin browser-env server-address page remote->clj)

(defn with-page
  "Call `f` with a page of a new headless Firefox (see `ai.agents.kit.browser/browse!`)."
  [ctx {:keys [check-status? label]} f]
  (let [bin (firefox-bin ctx label)]
    (session/with-browser
      {:prefix "agent-kit-firefox-"
       :argv (fn [profile]
               (spit (str (fs/path profile "user.js")) prefs)
               [bin "--headless" "--no-remote" "--profile" profile "--remote-debugging-port=0" "about:blank"])
       :env (fn [profile] (browser-env (:env ctx) profile))}
      (fn [browser _ log-file]
        (f (page (server-address browser log-file label) check-status? label))))))

(defn- browser-env
  "Nothing from the caller may switch a sandbox off; HOME keeps Firefox away from
  the user's own profiles, XDG_DATA_HOME keeps their fonts."
  [env profile]
  (-> (into {} (remove (fn [[k _]] (re-matches #"MOZ_DISABLE_\w*SANDBOX\w*" k))) env)
      (assoc "HOME" profile
             "TMPDIR" profile
             "XDG_CONFIG_HOME" profile
             "XDG_CACHE_HOME" profile
             "XDG_DATA_HOME" (state/data-home env))))

(defn- server-address
  "Wait for the line Firefox logs once its BiDi server listens."
  [browser log-file label]
  (let [die (fn [excerpt]
              (spec/die (str label ": Firefox exited before starting" (when (seq excerpt) (str ": " excerpt)))))
        listening #"WebDriver BiDi listening on (ws://\S+)\s"]
    (session/wait-for label "firefox to start"
                      #(do
                         (session/check-alive browser log-file die)
                         (when (fs/exists? log-file)
                           (when-let [[_ address] (re-find listening (slurp (str log-file)))]
                             (str address "/session")))))))

(defn- page [address check-status? label]
  (let [doc-status (atom nil)
        context (atom nil)
        socket (session/connect!
                address
                (fn [method params]
                  (when (and (= method "network.responseCompleted")
                             (= (get params "context") @context)
                             (some? (get params "navigation")))
                    (reset! doc-status (get-in params ["response" "status"])))))
        call! (fn [method params] (session/call! socket label method params))]
    (call! "session.new" {"capabilities" {}})
    (reset! context (get-in (call! "browsingContext.getTree" {}) ["contexts" 0 "context"]))
    (when check-status?
      (call! "session.subscribe" {"events" ["network.responseCompleted"]}))
    {:open! (fn [url {:keys [width height]}]
              (call! "browsingContext.setViewport"
                     {"context" @context "viewport" {"width" width "height" height} "devicePixelRatio" 1})
              ;; A URL that differs only in its #fragment would not reload the page.
              (call! "browsingContext.navigate" {"context" @context "url" "about:blank" "wait" "complete"})
              (reset! doc-status nil)
              ;; The reply comes with the load event, so it is awaited here and not through call!.
              (let [id (session/send! socket "browsingContext.navigate"
                                      {"context" @context "url" url "wait" "complete"})
                    deadline (+ (System/currentTimeMillis) session/load-timeout-ms)
                    reply (session/wait-for label "the page to load"
                                            #(or (get @(:replies socket) id)
                                                 (when (and check-status? (some? @doc-status)
                                                            (> (System/currentTimeMillis) deadline))
                                                   {})))]
                ;; An error status with an empty body also fails the navigation; the status says more.
                (when (and (get reply "error") (not (some-> @doc-status (>= 400))))
                  (spec/die (str label ": cannot open " url ": " (get reply "message")))))
              @doc-status)
     :eval! (fn [js what]
              (let [res (call! "script.evaluate"
                               {"expression" js "target" {"context" @context} "awaitPromise" true})]
                (when (= "exception" (get res "type"))
                  (spec/die (str label ": page " what " failed: " (get-in res ["exceptionDetails" "text"] "error"))))
                (remote->clj (get res "result"))))
     :screenshot! (fn [] (get (call! "browsingContext.captureScreenshot" {"context" @context}) "data"))}))

(defn- remote->clj
  "Plain data from a BiDi RemoteValue; anything JSON cannot hold becomes nil."
  [{:strs [type value]}]
  (case type
    ("string" "boolean") value
    "number" (if (string? value) (parse-double value) value)
    "array" (mapv remote->clj value)
    "object" (into {} (map (fn [[k v]] [k (remote->clj v)])) value)
    nil))

(defn- firefox-bin [ctx label]
  (or ((:which-fn ctx) "firefox")
      (spec/die (str label " needs firefox"))))
