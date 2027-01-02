(ns dot.answers
  "The answers to the questions steps declare with :ask. In order: a command-line flag, this host's
   local answer, the tracked hosts/<host>/answers.edn, the console prompt, the default. Flags and
   console answers are kept locally; only save-host! writes the tracked file. The Git identity is
   never kept or read from a file, since the tracked ones are public."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [dot.system :as system]
            [dot.ui :as ui]))

(declare preset stored remember! read-answers write-answers! fits? steps-of applies?
         declared-types flag-problem answers-file satisfied?)

(def never-saved
  "Ids whose answers are personal: asked each time they are needed."
  #{"git-name" "git-email"})

(defn question
  "The step's question as {:id :type :text :default :hint :choices}, or nil when it asks nothing.
   :choices, optional, lists the only values a text question takes."
  [{:keys [ask desc]} ctx]
  (when-let [{:keys [id default hint choices] text :question :as declared} (when ask (ask ctx))]
    (when-not (and (string? id) (string? text) (or (boolean? default) (string? default)))
      (throw (ex-info (str "Invalid :ask in step " desc ": " (pr-str declared)) {})))
    (cond-> {:id id :type (if (boolean? default) :yes-no :text) :text text :default default :hint hint}
      choices (assoc :choices (vec choices)))))

(defn answer
  "true or false for a yes/no question, a string for a text one."
  [{:keys [dry-run] :as ctx} {:keys [id type text default] :as asked}]
  (let [given (preset ctx asked)
        ctx (cond-> ctx
              (not dry-run) (assoc :on-console-answer (fn [value] (when (fits? asked value) (remember! ctx {id value})))))]
    (cond
      (some? given) given
      (= type :yes-no) (ui/ask-yn ctx text (if default :y :n))
      :else (ui/ask-input ctx text default))))

(defn saved
  "This host's local answers, id to value."
  [{:keys [state-dir] :as env}]
  (if state-dir (apply dissoc (read-answers (answers-file env)) never-saved) {}))

(defn host-file
  "The tracked answers of this host."
  [{:keys [host] :as env}]
  (str (fs/file (system/root env :config-root) "hosts" host "answers.edn")))

(defn preset
  "The answer given ahead by a flag, the local answers or the host file, or nil."
  [{:keys [answer-flags] :as ctx} {:keys [id] :as asked}]
  (let [flag (get answer-flags id)]
    (if (fits? asked flag)
      flag
      (:value (stored ctx asked)))))

(defn save!
  "Keep the command line's answers for this host."
  [{:keys [answer-flags] :as env}]
  (when (seq answer-flags)
    (remember! env answer-flags)))

(defn save-host!
  "Merge the local answers into the tracked host file. Returns the local answers."
  [{:keys [dry-run] :as env}]
  (let [local (saved env)
        file (host-file env)]
    (when (and (seq local) (not dry-run))
      (write-answers! file (merge (read-answers file) local)))
    local))

(defn reset-local!
  "Delete the local answers, so their questions are asked again. Returns the file's path."
  [{:keys [dry-run] :as env}]
  (let [file (answers-file env)]
    (when-not dry-run
      (fs/delete-if-exists file))
    (str file)))

(defn questions
  "The questions that apply to a resolved plan, in step order. Builds the steps and checks their
   conditions, and runs none of them. With :done? true, also those of the steps whose :unless
   already holds, marked :done."
  ([env plan] (questions env plan {}))
  ([env plan {:keys [done?]}]
   (vec (for [[ctx step] (steps-of env plan)
              :when (:ask step)
              :let [done (boolean (and done? (satisfied? ctx step)))]
              :when (or done (applies? ctx step))
              :let [asked (question step ctx)]
              :when asked]
          (let [{:keys [value source]} (stored ctx asked)]
            (cond-> (-> (select-keys asked [:id :type :text :default])
                        (assoc :module (:module ctx) :saved value :source source))
              done (assoc :done true)))))))

(defn check-flags!
  "Reject flags that name no question of the plan's modules, or answer it with the wrong type."
  [{:keys [answer-flags] :as env} plan]
  (when (seq answer-flags)
    (let [declared (declared-types env plan)]
      (doseq [[id value] answer-flags]
        (when-let [problem (flag-problem declared id value)]
          (throw (ex-info problem {:id id})))))))

(defn- stored
  "{:value :source} from the local answers (:local) or else the host file (:host), or nil."
  [{:keys [host] :as ctx} {:keys [id] :as asked}]
  (let [sources [[:local (saved ctx)]
                 [:host (if (and (system/root ctx :config-root) host) (read-answers (host-file ctx)) {})]]]
    (first (for [[source answers] sources
                 :let [value (get answers id)]
                 :when (and (not (never-saved id)) (fits? asked value))]
             {:value value :source source}))))

(defn- remember!
  "Merge answers into this host's local ones."
  [{:keys [state-dir] :as env} answers]
  (let [kept (apply dissoc answers never-saved)]
    (when (and state-dir (seq kept))
      (write-answers! (answers-file env) (merge (saved env) kept)))))

(defn- read-answers [file]
  (if (fs/regular-file? file)
    (edn/read-string (slurp (fs/file file)))
    {}))

(defn- write-answers!
  "One answer per line, sorted, so the tracked file diffs cleanly."
  [file answers]
  (let [entries (for [[id value] (sort (apply dissoc answers never-saved))] (str (pr-str id) " " (pr-str value)))]
    (fs/create-dirs (fs/parent file))
    (spit (fs/file file) (str "{" (str/join "\n " entries) "}\n"))))

(defn- fits? [{:keys [type choices]} value]
  (if (= type :yes-no)
    (boolean? value)
    (and (string? value) (or (nil? choices) (boolean (some #{(str/trim value)} choices))))))

(defn- steps-of
  "[ctx step] for every step of the plan's modules."
  [env {:keys [modules definitions]}]
  (for [module modules
        :let [{:keys [module-dir requires install]} (definitions module)
              ctx (assoc env :module module :module-dir module-dir)]
        step (concat (requires ctx) (install ctx))]
    [ctx step]))

(defn- applies? [ctx {:keys [skip-if run-if]}]
  (and (not (and skip-if (skip-if ctx)))
       (or (not run-if) (boolean (run-if ctx)))))

(defn- satisfied?
  "Whether the step is skipped because what it does is already there."
  [ctx {:keys [skip-if run-if]}]
  (boolean (and skip-if (or (not run-if) (run-if ctx)) (skip-if ctx))))

(defn- declared-types
  "id to question for every question the plan's steps declare, whether or not it applies now."
  [env plan]
  (into (sorted-map)
        (keep (fn [[ctx step]]
                (when-let [{:keys [id] :as asked} (question step ctx)] [id asked])))
        (steps-of env plan)))

(defn- flag-problem [declared id value]
  (let [{:keys [type choices] :as asked} (declared id)]
    (cond
      (not type) (str "Unknown question id: " id
                      (if (seq declared)
                        (str " (known: " (str/join ", " (keys declared)) ")")
                        " (these modules ask nothing)"))
      (fits? asked value) nil
      (= type :yes-no) (str id " is a yes/no question; use --yes " id " or --no " id ".")
      (and choices (string? value)) (str id " takes one of: " (str/join ", " choices) ".")
      :else (str id " takes text; use --set " id "=VALUE."))))

(defn- answers-file [{:keys [state-dir host]}]
  (fs/file state-dir "answers" (str host ".edn")))
