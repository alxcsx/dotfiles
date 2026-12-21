(ns dot.isolation-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [dot.main :as main]
            [dot.os :as os]))

(declare test-env run-dot! module-tree!)

(deftest state-recorded-only-for-successful-modules
  (fs/with-temp-dir [root {}]
    (let [tree (module-tree! root)]
      (testing "state.txt records only modules whose steps exit 0"
        (let [env (test-env root tree)
              {:keys [exit]} (run-dot! env "install" "a" "bad")
              state-file (:state-file env)]
          (is (pos? exit))
          (is (fs/regular-file? state-file))
          (is (= "a|installed\n" (slurp state-file)))))
      (testing "a step failure under --no-halt does not record the module"
        (fs/delete-tree (fs/path root "state"))
        (let [env (test-env root tree)
              {:keys [exit err]} (run-dot! env "--no-halt" "install" "stepfail" "a")
              state-file (:state-file env)]
          (is (pos? exit))
          (is (re-find #"Failed modules:.*stepfail" err))
          (is (= "a|installed\n" (slurp state-file)))))
      (testing "state.txt is not written when the only module fails"
        (fs/delete-tree (fs/path root "state"))
        (let [env (test-env root tree)
              {:keys [exit]} (run-dot! env "install" "stepfail")]
          (is (pos? exit))
          (is (not (fs/exists? (:state-file env)))))))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit file content))

(defn- test-env [root repo-dir]
  (let [base (os/platform {"HOME" (str (fs/path root "home"))
                           "XDG_STATE_HOME" (str (fs/path root "state"))
                           "DOT_OS" "linux"
                           "DOT_DISTRO" "arch"})]
    (assoc base :repo repo-dir :host "testhost")))

(defn- run-dot! [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :err (str err)}))

(defn- module-tree! [root]
  (let [tree (str (fs/path root "tree"))]
    (put! (fs/file tree "a" "module.clj")
          "{:requires (constantly []) :install (constantly [{:desc \"Install a\" :fn (constantly true)}])}")
    (put! (fs/file tree "bad" "module.clj")
          "{:requires (constantly []) :install (constantly [{:desc \"Fail bad\" :fn (constantly false)}])}")
    (put! (fs/file tree "stepfail" "module.clj")
          (str "{:requires (constantly []) :install (constantly [{:desc \"Failing step\" :fn (constantly false)}\n"
               "                                                     {:desc \"Later step\" :fn (constantly true)}])}"))
    tree))
