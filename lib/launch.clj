(ns lib.launch
  "What every bb script in a module's bin folder does: set the classpath, load malli, require one
  namespace and call its -main. The sandbox and the gate's config version protect this file."
  (:require [babashka.classpath :as cp]
            [babashka.deps :as deps]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- ensure-malli!
  "Load the malli version bb.edn pins, unless bb already has it. Only the version is read from there."
  [repo]
  (when-not (try (require 'malli.core) true (catch Exception _ false))
    (let [pinned (get-in (edn/read-string (slurp (str (fs/path repo "bb.edn")))) [:deps 'metosin/malli :mvn/version])]
      (deps/add-deps {:deps {'metosin/malli {:mvn/version (str pinned)}}}))))

(defn main!
  "Apply the -main of `main-ns` to the command line. `script` is the launcher's *file*, in
  <group>/<module>/bin; the module's src and lib/src join the classpath. :dot adds the installer's src,
  :malli loads malli."
  [script main-ns & {:keys [dot malli]}]
  (let [module (fs/parent (fs/parent (fs/real-path script)))
        repo (fs/parent (fs/parent module))
        roots (cond-> [(fs/path module "src") (fs/path repo "lib" "src")]
                dot (conj (fs/path repo "src")))]
    (cp/add-classpath (str/join java.io.File/pathSeparator (map str roots)))
    (when malli (ensure-malli! repo))
    (require main-ns)
    (apply (resolve (symbol (str main-ns) "-main")) *command-line-args*)))
