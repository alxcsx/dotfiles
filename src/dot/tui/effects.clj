(ns dot.tui.effects
  "What the screen asks for, done with the same functions as ./dot."
  (:require [babashka.fs :as fs]
            [dot.answers :as answers]
            [dot.doctor :as doctor]
            [dot.drift :as drift]
            [dot.main :as main]
            [dot.resolve :as resolve]
            [dot.state :as state]
            [dot.tui.state :as screen]))

(declare installable? module-state captured)

(defn load-model
  "Every module this host can install with its status, and the host's list."
  [{:keys [repo] :as env}]
  (try
    (let [listed (vec (distinct (resolve/host-modules env)))
          rows (state/read-state env)
          needed (binding [*err* (java.io.StringWriter.)]
                   (main/dependencies env listed))
          names (->> (drift/module-dirs env)
                     (map #(str (fs/relativize repo %)))
                     (filter #(installable? env %)))]
      {:listed listed
       :modules (mapv (fn [name] {:name name :state (module-state env rows (set listed) needed name)}) names)})
    (catch Exception e
      {:listed [] :modules [] :error (ex-message e)})))

(defn perform
  "Run a read-only effect and return its result as a message. Failures become part of the result."
  [env {:keys [kind modules]}]
  (case kind
    :options (try
               {:type :options
                :modules modules
                :options (binding [*out* (java.io.StringWriter.)
                                   *err* (java.io.StringWriter.)]
                           (answers/questions env (resolve/plan env modules)))}
               (catch Exception e
                 {:type :options :modules modules :options [] :error (ex-message e)}))
    ;; Without modules, what ./dot doctor reports for this host.
    :doctor {:type :doctor :lines (captured #(if modules
                                               (doctor/run! env (resolve/plan env modules))
                                               (main/run-cli! ["doctor"] (constantly env))))}
    :drift {:type :drift :lines (captured #(drift/run! env))}))

(defn install
  "Keep the ticked modules as this host's selection and install them with the ticked answers, as
   ./dot would. A dry run only previews. Returns the exit status."
  [env {:keys [modules answers dry-run?]}]
  (let [cli (fn [args] (main/run-cli! (vec args) (constantly env)))
        flags (mapcat (fn [[id value]]
                        (if (string? value)
                          ["--set" (str id "=" value)]
                          [(if value "--yes" "--no") id]))
                      answers)
        install-args (concat ["install"] flags modules)]
    (if dry-run?
      (cli (cons "--dry-run" install-args))
      (let [selected (cli (cons "select" modules))]
        (if (zero? selected)
          (cli install-args)
          selected)))))

(defn step-total
  "How many steps installing the modules goes through, or 0 when that cannot be told."
  [env modules]
  (try
    (binding [*out* (java.io.StringWriter.)
              *err* (java.io.StringWriter.)]
      (let [{:keys [modules definitions]} (resolve/plan env modules)]
        (reduce + (for [module modules
                        :let [{:keys [module-dir requires install]} (definitions module)
                              ctx (assoc env :module module :module-dir module-dir)]]
                    (+ (count (requires ctx)) (count (install ctx)))))))
    (catch Exception _ 0)))

(defn- installable?
  "False for a module made for another OS."
  [env module]
  (try
    (resolve/plan (assoc env :no-deps true) [module])
    true
    (catch clojure.lang.ExceptionInfo _ false)))

(defn- module-state [env rows listed needed module]
  (cond
    (contains? listed module) (main/listed-state env rows module)
    (state/installed? rows module) (main/unlisted-state needed module)
    :else "not installed"))

(defn- captured
  "The lines f prints, with its failure as the last one."
  [f]
  (let [out (java.io.StringWriter.)]
    (binding [*out* out
              *err* out]
      (try
        (f)
        (catch Exception e
          (println "[!]" (ex-message e)))))
    (screen/clean-lines (str out))))
