(ns dot.system
  "What the installer asks of this machine: command output, the roots it works from and which copy
  of a module's file applies here."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.exec :as exec]))

(declare existing config-path)

(defn command-output
  "Stdout of `cmd`, trimmed by default, or nil when missing or unsuccessful."
  ([cmd] (command-output cmd str/trim))
  ([cmd normalize]
   (let [{:keys [exit out]} (exec/probe cmd :string)]
     (when (= 0 exit) (normalize out)))))

;; --- roots ---

(defn root
  "env's :engine-root, :config-root (hosts/ and overrides/) or :module-root; :repo, this checkout,
  when unset."
  [env kind]
  (or (kind env) (:repo env)))

(defn roots
  "The distinct roots of env."
  [env]
  (distinct (keep #(root env %) [:engine-root :config-root :module-root])))

;; --- module files ---

(defn override
  "rel from the config root's overrides/<module>/, else the module's own, else nil."
  [{:keys [module] :as ctx} module-dir rel]
  (existing (config-path ctx "overrides" module rel) (str (fs/path module-dir rel))))

(defn host-file
  "This host's rel: the config root's hosts/<host>/<module>/rel, else hosts/<host>/rel found like
  any other file of the module. nil when there is none."
  [{:keys [host module] :as ctx} module-dir rel]
  (when (seq host)
    (or (existing (config-path ctx "hosts" host module rel))
        (override ctx module-dir (str "hosts/" host "/" rel)))))

(defn resource
  "The copy of rel that applies on this host: its host file, else the override, else the module's."
  [ctx module-dir rel]
  (or (host-file ctx module-dir rel) (override ctx module-dir rel)))

(defn layers
  "Every existing copy of rel, the weakest first, for folders whose files are combined."
  [{:keys [module] :as ctx} module-dir rel]
  (filterv some? [(existing (str (fs/path module-dir rel)))
                  (existing (config-path ctx "overrides" module rel))
                  (host-file ctx module-dir rel)]))

(defn config-dirs
  "The config root's folders for the module that exist: its overrides and this host's files."
  [{:keys [host] :as env} module]
  (let [env (assoc env :module module)]
    (filterv some? [(existing (config-path env "overrides" module))
                    (when (seq host) (existing (config-path env "hosts" host module)))])))

(defn- existing
  "The first path that is there."
  [& paths]
  (first (filter #(and % (fs/exists? %)) paths)))

(defn- config-path
  "A path below the config root, or nil without one or outside a module."
  [{:keys [module] :as ctx} & parts]
  (when-let [config (and module (root ctx :config-root))]
    (str (apply fs/path config parts))))
