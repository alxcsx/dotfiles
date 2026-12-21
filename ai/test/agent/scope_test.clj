(ns agent.scope-test
  (:require [agent.scope :as scope]
            [clojure.test :refer [deftest is]]))

(deftest out-of-scope-detection
  (let [workspace "/w/project"
        base "/w/project/subdir"]
    (is (scope/in-spec-scope "/w/project/src/a.clj" ["src/**"] workspace base))
    (is (scope/in-spec-scope "/w/project/subdir/src/a.clj" ["src/**"] workspace base))
    (is (scope/out-of-scope? "/w/project/other/a.clj" ["src/**"] workspace base))
    (is (not (scope/out-of-scope? "/w/project/src/a.clj" ["src/**"] workspace base)))))
