(ns ai.agents.kit.browser
  "Screenshots and page measurements at exact viewport sizes, in headless Firefox
  (the default) or Chromium. A project picks its engines in `.agents/browsers`."
  (:require [ai.agents.kit.browser.chromium :as chromium]
            [ai.agents.kit.browser.firefox :as firefox]
            [ai.agents.spec :as spec]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def settle-ms
  "Time after the load event for fonts, scripts and intro motion."
  800)

(def default-engine "firefox")

(def ^:private engines
  {"firefox" firefox/with-page
   "chromium" chromium/with-page})

(declare capture!)

(defn project-engines
  "Engine names listed in `root`'s `.agents/browsers`; Firefox alone without the file."
  [root]
  (let [file (fs/path root ".agents" "browsers")]
    (if-not (fs/exists? file)
      [default-engine]
      (let [names (vec (distinct (remove str/blank? (str/split (slurp (str file)) #"\s+"))))
            unknown (first (remove engines names))]
        (when (or unknown (empty? names))
          (spec/die (str file ": " (if unknown (str "unknown browser '" unknown "'") "no browser listed")
                         " (expected " (str/join " or " (sort (keys engines))) ")")
                    2))
        names))))

(defn browse!
  "Open `url` in a headless browser, write one PNG per {:png :width :height :mobile?}
  in `shots`, and optionally run `measure-js` on the first loaded page.
  `:engine` is \"firefox\" or \"chromium\". Chromium uses its own sandbox unless
  `:sandbox? false` is passed explicitly; Firefox never gives its sandbox up.
  Returns {:status int-or-nil :measured value-or-nil}."
  ([ctx url shots] (browse! ctx url shots {}))
  ([ctx url shots {:keys [engine] :or {engine default-engine} :as opts}]
   (let [opts (merge {:sandbox? true :check-status? false :label "design ref add" :settle settle-ms} opts)
         with-page (get engines engine)]
     (with-page ctx opts #(capture! % url shots opts)))))

(defn screenshots!
  "Write one PNG per {:png :width :height :mobile?} of `url` for `design shot`, after
  running `setup-js` (may be nil; may await) on each load; dies when the browser fails."
  [ctx engine url shots setup-js]
  (browse! ctx url shots {:engine engine :sandbox? false :label "design shot" :setup-js setup-js})
  nil)

(defn- capture! [page url shots {:keys [check-status? declutter-js measure-js settle setup-js]}]
  (loop [idx 0
         remaining shots
         first-status nil
         measured nil]
    (if-let [{:keys [png] :as shot} (first remaining)]
      (let [loaded-status ((:open! page) url shot)
            status (or first-status loaded-status)]
        (if (and check-status? (integer? status) (>= status 400))
          {:status status :measured nil}
          (do
            (Thread/sleep (long settle))
            (when setup-js
              ((:eval! page) (str "(async () => {\n" setup-js "\n})().then(() => true)") "setup")
              (Thread/sleep (long settle)))
            (when (string? declutter-js)
              ((:eval! page) declutter-js "declutter"))
            (let [m (if (and (zero? idx) (string? measure-js))
                      ((:eval! page) measure-js "measurement")
                      measured)]
              (if (and check-status? (map? m) (true? (get m "has_password")))
                {:status status :measured m}
                (do
                  (fs/write-bytes png (.decode (Base64/getDecoder) ^String ((:screenshot! page))))
                  (recur (inc idx) (rest remaining) status m)))))))
      {:status first-status :measured measured})))
