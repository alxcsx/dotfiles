(ns dot.tui.install
  "An install running beside the screen. It reports through events, borrows the terminal or a
   password from whoever reads them, and can be stopped."
  (:require [babashka.process :as proc]
            [clojure.string :as str]
            [dot.tui.ansi :as ansi]
            [dot.tui.capture :as capture]
            [dot.tui.effects :as effects]
            [dot.tui.sudo :as sudo])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(declare frontend snapshot elapsed ask! borrow! record-failure!)

(def ^:private poll-ms 100)

(defn start
  "Start installing what the request says and return the running job."
  [env {:keys [modules] :as request}]
  (let [job {:events (LinkedBlockingQueue.)
             :sink (capture/sink)
             :progress (atom {:done 0 :total 0 :module nil :step nil :order []})
             :started (System/nanoTime)
             :stopped? (atom false)
             :waiting (atom nil)
             :processes (atom [])}]
    (assoc job :worker
           (future
             (let [exit (try
                          (swap! (:progress job) merge (effects/step-plan env modules))
                          (capture/capturing (:sink job) (:processes job)
                                             #(effects/install (assoc env :color? false :frontend (frontend job)) request))
                          (catch Throwable e
                            (record-failure! (:sink job) e)
                            1))]
               (.put ^LinkedBlockingQueue (:events job)
                     {:type :done :exit exit :modules modules
                      :run (assoc @(:progress job) :elapsed (elapsed job))
                      :log (capture/lines (:sink job)) :model (effects/load-model env)}))))))

(defn next-event
  "The job's next message, or its progress when there is none for a moment."
  [{:keys [events] :as job}]
  (or (.poll ^LinkedBlockingQueue events poll-ms TimeUnit/MILLISECONDS)
      (snapshot job)))

(defn reply!
  "Answer the job's password request; nil cancels the run."
  [{:keys [waiting stopped?]} secret]
  (when-not secret (reset! stopped? true))
  (some-> @waiting (deliver secret)))

(defn cancel!
  "Stop the job: no further step starts, and the commands it is running are ended."
  [{:keys [stopped? waiting processes worker]}]
  (reset! stopped? true)
  (some-> @waiting (deliver nil))
  (doseq [process @processes
          :when (proc/alive? process)]
    (proc/destroy-tree process))
  (deref worker 5000 nil))

(defn- record-failure!
  "Put what ended the run in its log."
  [{:keys [^java.io.OutputStream stream]} ^Throwable e]
  (.write stream (.getBytes (str "[!] " (.getName (class e)) ": " (ex-message e) "\n") "UTF-8")))

(defn- snapshot [{:keys [progress sink] :as job}]
  (let [log (capture/lines sink)]
    {:type :progress :log log :run (assoc @progress :line (first (remove str/blank? (map ansi/strip (rseq log)))) :elapsed (elapsed job))}))

(defn- elapsed
  "Whole seconds since the job started."
  [{:keys [started]}]
  (quot (- (System/nanoTime) started) 1000000000))

(defn- ask!
  "Send an event and wait for its answer, nil once the job is stopped. The job forgets the answer,
   which may hold the password."
  [{:keys [^LinkedBlockingQueue events waiting stopped?]} answer event]
  (reset! waiting answer)
  (try
    (when-not @stopped?
      (.put events event)
      @answer)
    (finally (reset! waiting nil))))

(defn- borrow!
  "Call f while this job has the terminal. Nested calls keep it."
  [{:keys [sink] :as job} f failed?]
  (if @(:live? sink)
    (f)
    (let [ready (promise)
          returned (promise)]
      (when-not (ask! job ready {:type :aside :ready ready :returned returned})
        (throw (ex-info "Stopped." {})))
      (reset! (:live? sink) true)
      (let [failed (atom true)]
        (try
          (let [result (f)]
            (reset! failed (failed? result))
            result)
          (finally
            (reset! (:live? sink) false)
            (deliver returned {:failed? @failed})))))))

(defn- frontend
  "What the engine calls to reach the screen."
  [{:keys [progress stopped? sink] :as job}]
  {:stopped? stopped?
   :on-module (fn [module] (swap! progress assoc :module module :step nil))
   :on-step (fn [{:keys [module desc counted?]}]
              (swap! progress #(cond-> (assoc % :module module :step desc)
                                 counted? (update :done inc))))
   :terminal! (fn [f failed?] (borrow! job f failed?))
   :sudo! (let [authenticate (sudo/authenticator (fn [retry?]
                                                   (ask! job (promise) {:type :password :retry? retry?})))]
            ;; While the terminal is lent there is no screen to ask on: sudo prompts there itself.
            #(if @(:live? sink) :terminal (authenticate)))})
