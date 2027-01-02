(ns dot.tui.effects
  "What the screen asks for, done with the same functions as ./dotsh."
  (:require [babashka.fs :as fs]
            [dot.answers :as answers]
            [dot.catalog :as catalog]
            [dot.doctor :as doctor]
            [dot.drift :as drift]
            [dot.main :as main]
            [dot.resolve :as resolve]
            [dot.state :as state]
            [dot.system :as system]
            [dot.tui.markdown :as markdown]
            [dot.tui.state :as screen]
            [dot.tui.view.details :as details]))

(declare model-row load-error module-state captured readme-lines select-ticked)

(defn checkout-version
  "HEAD's short commit and commit date, or nil when the engine has no Git version."
  [env]
  (when-let [root (system/root env :engine-root)]
    ;; Don't inherit a parent checkout when the engine is a source export.
    (when (fs/exists? (fs/path root ".git"))
      (system/command-output ["git" "-C" (str root) "log" "-1" "--format=%h (%cs)" "HEAD"]))))

(defn with-readme
  "The screen with the README it is about to show, rendered once for each module and width."
  [env screen]
  (if-let [[name width :as wanted] (details/readme-request screen)]
    (assoc-in screen [:readmes wanted] (readme-lines env name width))
    screen))

(defn- readme-lines
  "The module's README.md at width."
  [env name width]
  (let [file (fs/path (system/root env :module-root) name "README.md")]
    (markdown/render (if (fs/regular-file? file)
                       (slurp (str file))
                       (str "No README.md in " name "."))
                     width)))

(defn load-model
  "Every module this host can install with its status, and the host's list."
  [env]
  (try
    (let [listed (vec (distinct (resolve/host-modules env)))
          rows (state/read-state env)
          needed (binding [*err* (java.io.StringWriter.)]
                   (main/dependencies env listed))
          names (map :id (catalog/discover (system/root env :module-root)))]
      {:listed listed
       :modules (into [] (keep #(model-row env rows (set listed) needed %)) names)})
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
    ;; Without modules, what ./dotsh doctor reports for this host.
    :doctor {:type :doctor :lines (captured #(if modules
                                               (doctor/run! env (resolve/plan env modules))
                                               (main/run-cli! ["doctor"] (constantly env))))}
    :drift {:type :drift :lines (captured #(drift/run! env))}))

(defn install
  "Keep the ticked modules as this host's selection, unless they are its tracked list, and install them with the ticked answers, as
   ./dotsh would. A dry run only previews. Returns the exit status."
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
      (let [selected (select-ticked env cli modules)]
        (if (zero? selected)
          (cli install-args)
          selected)))))

(defn- select-ticked
  "Drop the selection when the ticks are the tracked list, so that later changes to it still apply."
  [env cli modules]
  (if (= (set modules) (some-> (resolve/tracked-modules env) set))
    (if (fs/exists? (resolve/selection-file env))
      (cli ["select" "--reset"])
      0)
    (cli (cons "select" modules))))

(defn step-plan
  "The modules an install goes through, dependencies included, and its number of steps; nothing and 0
   when that cannot be told."
  [env modules]
  (try
    (binding [*out* (java.io.StringWriter.)
              *err* (java.io.StringWriter.)]
      (let [{:keys [modules definitions]} (resolve/plan env modules)]
        {:order (vec modules)
         :total (reduce + (for [module modules
                                :let [{:keys [module-dir requires install]} (definitions module)
                                      ctx (assoc env :module module :module-dir module-dir)]]
                            (+ (count (requires ctx)) (count (install ctx)))))}))
    (catch Exception _ {:order [] :total 0})))

(defn- model-row
  "The module's row, nil for one made for another OS. One that does not load is shown as broken."
  [env rows listed needed module]
  (if-let [e (load-error env module)]
    (when-not (:other-os (ex-data e))
      {:name module :state "broken" :error (ex-message e)})
    {:name module :state (module-state env rows listed needed module)}))

(defn- load-error [env module]
  (try
    (resolve/plan (assoc env :no-deps true) [module])
    nil
    (catch Exception e e)))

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
