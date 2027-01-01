(ns dot.resolve
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.module :as module]
            [dot.os :as os]
            [dot.state :as state]
            [malli.core :as m]))

(declare read-list discover topo-order)

(defn plan
  "Resolve selected modules using only the supplied platform and state rows. announce! gets dep and consumer."
  ([env modules rows] (plan env modules rows (constantly nil)))
  ([env modules rows announce!]
   (let [{:keys [discovered definitions blockers]} (discover env (distinct modules) rows announce!)]
     {:modules (topo-order discovered blockers) :definitions definitions})))

(defn host-file [{:keys [repo host]}]
  (str (fs/file repo "hosts" host "modules")))

(defn host-modules [env]
  (let [file (host-file env)]
    (when (fs/regular-file? file) (read-list file file))))

(defn- fail [message] (throw (ex-info message {})))

;; A module name is its folder path from the repo root, e.g. core/unix.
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

(defn- module-source [repo module consumer]
  (or (when (valid-name? module)
        (let [file (fs/file repo module "module.clj")]
          (when (fs/regular-file? file) file)))
      (fail (str "Unknown module: " module (when consumer (str " (required by " consumer ")"))))))

(defn- invalid-entry [module entry]
  (fail (str "Invalid dependency entry in " module "/module.clj: " entry)))

(defn- module-definition [env module source]
  (let [dir (str (fs/parent source))
        manifest (module/load-module dir)
        constraints (:os manifest)]
    (doseq [constraint constraints]
      (when-not (valid-name? constraint) (invalid-entry module (str "@" constraint))))
    (when (and (seq constraints) (not (apply os/is-os env constraints)))
      (fail (str "Module " module " only works on " (str/join " or " constraints))))
    (assoc manifest :module-dir dir)))

(defn- discover [{:keys [repo no-deps] :as env} modules rows announce!]
  (let [initial (into {} (map (fn [m] [m (module-definition env m (module-source repo m nil))])) modules)]
    (loop [pending (seq modules), defs initial, order [], blockers {}]
      (if-let [module (first pending)]
        (let [[defs added deps]
              (reduce
               (fn [[defs added deps :as acc] entry]
                 (let [{:keys [to kind os]} (if (m/validate edge-schema entry)
                                              entry
                                              (invalid-entry module entry))
                       known? (contains? defs to)
                       source (when-not known? (module-source repo to module))]
                   ;; Validate targets even for inactive OS edges and --no-deps.
                   (if (and os (not (os/is-os env os)))
                     acc
                     (let [deps (conj deps to)]
                       (if (or no-deps known? (= kind :order-only) (state/installed? rows to))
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
