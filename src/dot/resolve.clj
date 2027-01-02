(ns dot.resolve
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.catalog :as catalog]
            [dot.module :as module]
            [dot.os :as os]
            [dot.system :as system]
            [malli.core :as m]))

(declare read-list walk topo-order selection-file)

(defn plan
  "Resolve selected modules and their hard dependencies for the platform. announce! gets dep and consumer."
  ([env modules] (plan env modules (constantly nil)))
  ([env modules announce!]
   (let [{:keys [discovered definitions blockers]} (walk env (distinct modules) announce!)]
     {:modules (topo-order discovered blockers) :definitions definitions})))

(defn host-file [{:keys [host] :as env}]
  (str (fs/file (system/root env :config-root) "hosts" host "modules")))

(defn host-modules
  "This host's local selection, else its tracked list, or nil when it has neither."
  [env]
  (when-let [file (first (filter fs/regular-file? [(selection-file env) (host-file env)]))]
    (read-list file file)))

(defn tracked-modules
  "This host's tracked list, or nil when it has none."
  [env]
  (let [file (host-file env)]
    (when (fs/regular-file? file)
      (read-list file file))))

(defn select!
  "Keep a module list in the state directory that replaces the tracked one. Returns its path."
  [env modules]
  (let [file (selection-file env)]
    (fs/create-dirs (fs/parent file))
    (spit file (str (str/join "\n" modules) "\n"))
    file))

(defn reset-selection! [env]
  (fs/delete-if-exists (selection-file env)))

(defn selection-file [{:keys [state-dir host]}]
  (str (fs/file state-dir "selection" host)))

(defn- fail [message] (throw (ex-info message {})))

;; A module name is its folder path from the module root, e.g. core/unix.
(def ^:private name-schema [:re #"(?U)\A[\p{Alnum}_][\p{Alnum}_.-]*(/[\p{Alnum}_][\p{Alnum}_.-]*)*\z"])

(def ^:private edge-schema
  [:map
   [:to name-schema]
   [:kind [:enum :hard :order-only]]
   [:os {:optional true} [:maybe name-schema]]])

(defn- valid-name? [s]
  (boolean (m/validate name-schema s)))

(defn- read-list [file label]
  (try
    (into [] (comp (map #(str/trim (first (str/split % #"#" 2)))) (remove empty?))
          (str/split-lines (slurp file)))
    (catch java.io.IOException _ (fail (str "Cannot read " label)))))

(defn- module-source
  "The module's folder, from sources, a map of catalog ids."
  [sources module consumer]
  (or (when (valid-name? module)
        (sources module))
      (fail (str "Unknown module: " module (when consumer (str " (required by " consumer ")"))))))

(defn- invalid-entry [module entry]
  (fail (str "Invalid dependency entry in " module "/module.clj: " entry)))

(defn- module-definition [env module dir]
  (let [manifest (module/load-module dir)
        constraints (:os manifest)]
    (doseq [constraint constraints]
      (when-not (valid-name? constraint) (invalid-entry module (str "@" constraint))))
    (when (and (seq constraints) (not (apply os/is-os env constraints)))
      (throw (ex-info (str "Module " module " only works on " (str/join " or " constraints))
                      {:other-os true})))
    (assoc manifest :module-dir dir)))

(defn- walk [{:keys [no-deps] :as env} modules announce!]
  (let [sources (into {} (map (juxt :id :dir)) (catalog/discover (system/root env :module-root)))
        initial (into {} (map (fn [m] [m (module-definition env m (module-source sources m nil))])) modules)]
    (loop [pending (seq modules), defs initial, order [], blockers {}]
      (if-let [module (first pending)]
        (let [[defs added deps]
              (reduce
               (fn [[defs added deps :as acc] entry]
                 (let [{:keys [to kind os]} (if (m/validate edge-schema entry)
                                              entry
                                              (invalid-entry module entry))
                       known? (contains? defs to)
                       source (when-not known? (module-source sources to module))]
                   ;; Validate targets even for inactive OS edges and --no-deps.
                   (if (and os (not (os/is-os env os)))
                     acc
                     (let [deps (conj deps to)]
                       (if (or no-deps known? (= kind :order-only))
                         [defs added deps]
                         (let [definition (module-definition env to source)]
                           (announce! to module)
                           [(assoc defs to definition) (conj added to) deps]))))))
               [defs [] #{}] (:depends (defs module)))]
          (recur (concat added (rest pending)) defs (conj order module) (assoc blockers module deps)))
        {:discovered order :definitions defs :blockers blockers}))))

(defn- topo-order [modules blockers]
  (loop [pending modules, selected (set modules), order []]
    (if-let [i (first (keep-indexed (fn [i m] (when-not (some selected (blockers m)) i)) pending))]
      (let [m (pending i)]
        (recur (into (subvec pending 0 i) (subvec pending (inc i)))
               (disj selected m) (conj order m)))
      (if (empty? pending) order
          (fail (str "Dependency cycle prevents ordering: " (str/join " " pending)))))))
