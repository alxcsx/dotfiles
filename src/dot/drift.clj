(ns dot.drift
  "Read-only list of explicitly installed packages that no module declares for this OS."
  (:refer-clojure :exclude [run!])
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.exec :as exec]
            [dot.module :as module]
            [dot.os :as os]
            [dot.pkg :as pkg]))

(declare manager installed declared module-packages load-packages module-dirs query package-key declared?)

(defn run!
  "Print the undeclared packages, one per line. Returns 0; throws when they cannot be listed."
  [env]
  (let [packages (installed (manager env))
        wanted (declared env)
        extra (sort (remove #(declared? wanted %) packages))]
    (if (seq extra)
      (doseq [package extra] (println package))
      (println "[OK] Every explicitly installed package is declared."))
    0))

;; Installed by a module's own command rather than `packages`.
(def ^:private undeclared-installs
  {"arch" ["mise" "starship"] ; dev/base installs mise itself; core/zsh accepts the distro package
   "macos" ["d12frosted/emacs-plus/emacs-plus"]}) ; dev/emacs

(defn- manager [{:keys [distro] :as env}]
  (cond
    (os/is-os env "macos") "macos"
    (= distro "arch") "arch"
    :else (throw (ex-info (str "drift supports arch and macos, not " distro) {:distro distro}))))

(defn- installed
  "Installed package names, casks with the cask: prefix."
  [manager]
  (if (= manager "arch")
    (query ["pacman" "-Qqe"])
    (let [brew (pkg/brew)]
      (concat (query [brew "leaves"])
              (map #(str "cask:" %) (query [brew "list" "--cask" "-1"]))))))

(defn- query [cmd]
  (let [{:keys [exit out]} (exec/probe cmd :string)]
    (when-not (= 0 exit)
      (throw (ex-info (str "Package query failed: " (str/join " " cmd)) {:cmd cmd})))
    (remove str/blank? (map str/trim (str/split-lines out)))))

(defn- declared [env]
  (let [steps (concat (compat/compat-ensure-deps env)
                      (mapcat #(module-packages env %) (module-dirs env)))
        names (concat (mapcat :pkgs steps) (undeclared-installs (manager env)))]
    (into #{} (map package-key) names)))

(defn module-dirs [{:keys [repo]}]
  (->> (fs/glob repo "**/module.clj")
       (remove #(#{"src" "test"} (str (first (fs/components (fs/relativize repo %))))))
       (map (comp str fs/parent))
       sort))

(defn- module-packages
  "The steps of one module, or none when it does not support this OS or cannot be loaded."
  [env dir]
  (let [name (str (fs/relativize (:repo env) dir))]
    (try
      (load-packages env name dir)
      (catch Exception e
        (binding [*out* *err*]
          (println (str "[WARNING] " name ": skipped: " (ex-message e))))))))

(defn- load-packages [env name dir]
  (let [{:keys [requires install] constraints :os} (module/load-module dir)
        ctx (assoc env :module name :module-dir dir)]
    (when (or (empty? constraints) (apply os/is-os env constraints))
      (concat (requires ctx)
              ;; Building links can refuse this host's files, which says nothing about packages.
              (try
                (install ctx)
                (catch Exception e
                  (binding [*out* *err*]
                    (println (str "[WARNING] " name ": install steps not read: " (ex-message e))))))))))

(defn- package-key
  "Compare brew names without their tap; aur: packages are listed like any other."
  [package]
  (let [cask? (str/starts-with? package "cask:")
        name (str/replace package #"^(cask|aur):" "")]
    [cask? (str/lower-case (last (str/split name #"/")))]))

(defn- declared?
  "A versioned formula such as openssl@3 also counts as its unversioned name."
  [wanted package]
  (let [[cask? name] (package-key package)]
    (or (contains? wanted [cask? name])
        (contains? wanted [cask? (str/replace name #"@[\d.]+$" "")]))))
