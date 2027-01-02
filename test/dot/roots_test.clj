(ns dot.roots-test
  "A run whose config tree and module tree are apart from each other and from the engine."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.main :as main]
            [dot.os :as os]
            [dot.state :as state]
            [dot.system :as system]))

(declare put! make-env run!*)

(def ^:private module-source
  "(dot.module/defmodule app {})
(install (step \"Record\" (spit (str (home \"out\")) (slurp (dot.module/resource \"settings\")))))")

(deftest roots-default-to-the-checkout
  (is (= ["repo"] (system/roots {:repo "repo"})))
  (is (= "cfg" (system/root {:repo "repo" :config-root "cfg"} :config-root)))
  (is (= ["repo" "cfg"] (system/roots {:repo "repo" :config-root "cfg"}))))

(deftest config-tree-outside-the-engine-tree
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          modules (fs/path root "modules")
          config (fs/path root "config-tree")
          out (fs/path root "home" "out")]
      (put! (fs/path modules "app" "module.clj") module-source)
      (put! (fs/path modules "app" "settings") "default")
      (put! (fs/path config "hosts" "testhost" "modules") "app\n")
      (fs/create-dirs (fs/path root "home"))
      (is (= {:exit 0 :out "app\n"} (run!* env "--plan" "install")) "the host list is in the config tree")
      (is (zero? (:exit (run!* env "install"))))
      (is (= "default" (slurp (str out))))
      (is (not (state/changed? env (state/read-state env) "app")))
      (put! (fs/path config "overrides" "app" "settings") "mine")
      (is (state/changed? env (state/read-state env) "app") "an override changes the module")
      (is (zero? (:exit (run!* env "install"))))
      (is (= "mine" (slurp (str out))))
      (put! (fs/path config "hosts" "testhost" "app" "settings") "this host")
      (is (zero? (:exit (run!* env "install"))))
      (is (= "this host" (slurp (str out))))
      (is (not (fs/exists? (fs/path root "engine" "hosts")))))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))

(defn- make-env [root]
  (assoc (os/platform {"HOME" (str (fs/path root "home"))
                       "XDG_STATE_HOME" (str (fs/path root "state"))
                       "DOT_OS" "linux" "DOT_DISTRO" "arch"})
         :repo (str (fs/create-dirs (fs/path root "engine")))
         :config-root (str (fs/path root "config-tree"))
         :module-root (str (fs/path root "modules"))
         :host "testhost" :env {} :color? false))

(defn- run!* [env & args]
  (let [out (java.io.StringWriter.)
        exit (binding [*out* out
                       *err* (java.io.StringWriter.)]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str/replace (str out) #"\u001b\[[0-9;]*m" "")}))
