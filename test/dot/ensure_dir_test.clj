(ns dot.ensure-dir-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.link :as link]
            [dot.step :as step]))

(declare run-steps)

(deftest ensure-dir-creates-then-skips
  (fs/with-temp-dir [root {}]
    (let [ctx {:module "test" :repo (str root) :os "linux" :halt? true}
          dir-a (str (fs/path root "one" "a"))
          dir-b (str (fs/path root "two" "b"))
          create (link/ensure-dir dir-a dir-b)]
      (is (map? create))
      (let [first-run (run-steps ctx [create])]
        (is (zero? (:exit first-run)))
        (is (fs/directory? dir-a))
        (is (fs/directory? dir-b))
        (is (not (str/includes? (:out first-run) "[SKIP]"))))
      (let [second-run (run-steps ctx [create])]
        (is (zero? (:exit second-run)))
        (is (fs/directory? dir-a))
        (is (fs/directory? dir-b))
        (is (str/includes? (:out second-run) "[SKIP]"))))))

(deftest ensure-dir-empty-is-noop
  (is (nil? (link/ensure-dir))))

(defn- run-steps [ctx steps]
  (let [out (java.io.StringWriter.)
        result (binding [*out* out *err* out]
                 (step/run-steps! :run ctx steps))]
    (assoc result :out (str out))))
