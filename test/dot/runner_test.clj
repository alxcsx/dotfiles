(ns dot.runner-test
  "The runner decides which suites run, so a mistake here hides every other failure."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare with-repo run-in write-suite! git!)

(deftest changed-covers-committed-edited-and-untracked-files
  (with-repo
    (fn [root]
      (testing "a clean tree says that nothing ran"
        (is (str/includes? (:out (run-in root "--changed")) "no suite covers")))
      (write-suite! root "a" "(is (= 2 (+ 1 1)))")
      (testing "an uncommitted edit runs its own suite only"
        (let [{:keys [exit out]} (run-in root "--changed")]
          (is (zero? exit))
          (is (str/includes? out "Testing a-test"))
          (is (not (str/includes? out "Testing b-test")))))
      (write-suite! root "c" "(is true)")
      (is (str/includes? (:out (run-in root "--changed")) "ok   c-test") "untracked suites count as changed")
      (git! root "add" "-A")
      (git! root "commit" "-qm" "change")
      (is (str/includes? (:out (run-in root "--changed")) "ok   a-test") "committed changes still count"))))

(deftest named-suites-and-exit-codes
  (with-repo
    (fn [root]
      (let [{:keys [exit out]} (run-in root "a-test")]
        (is (zero? exit))
        (is (not (str/includes? out "Testing b-test"))))
      (is (= 2 (:exit (run-in root "missing-test"))) "a misspelled suite is an error, not a pass")
      (write-suite! root "b" "(is (= 1 2))")
      (testing "several suites report combined totals and the output of the failing ones only"
        (let [{:keys [exit out]} (run-in root "--all")]
          (is (= 1 exit))
          (is (str/includes? out "FAIL in (works)"))
          (is (not (str/includes? out "Testing a-test")))
          (is (str/includes? out "Ran 2 tests containing 2 assertions in 2 suites.\n1 failures, 0 errors."))
          (is (str/includes? out "run: failed: b-test"))))
      (write-suite! root "b" "(is (no-such-function))")
      (is (= 1 (:exit (run-in root "--all"))) "a suite that cannot load fails the run"))))

(def ^:private source (str (fs/absolutize "test") java.io.File/pathSeparator (fs/absolutize "src")))

(defn- with-repo [f]
  (fs/with-temp-dir [dir {}]
    (let [root (str dir)]
      (git! root "init" "-q")
      (doseq [suite ["a" "b"]] (write-suite! root suite "(is true)"))
      (doseq [message ["first" "second"]]
        (git! root "add" "-A")
        (git! root "commit" "-q" "--allow-empty" "-m" message))
      (f root))))

(defn- write-suite! [root suite body]
  (fs/create-dirs (fs/path root "test"))
  (spit (str (fs/path root "test" (str suite "_test.clj")))
        (str "(ns " suite "-test (:require [clojure.test :refer [deftest is]]))\n(deftest works " body ")\n")))

(defn- run-in [root & args]
  @(proc/process {:cmd (into ["bb" "--classpath" source "-m" "dot.runner"] args) :dir root :out :string :err :string}))

(defn- git! [root & args]
  (proc/check (proc/process {:cmd (into ["git" "-c" "user.name=test" "-c" "user.email=test@example.invalid"
                                         "-c" "commit.gpgsign=false" "-c" "core.hooksPath=/dev/null"] args)
                             :dir root :out :string :err :string})))
