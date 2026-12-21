(ns agent.value-test
  (:require [agent.value :as value]
            [clojure.test :refer [deftest is]]))

(deftest round-half-even
  (is (= [2 4 -2 -4] (mapv value/round [2.5 3.5 -2.5 -3.5])))
  (is (= [1.2 1.8] (mapv #(value/round % 1) [1.25 1.75])))
  (is (= [20 40] (mapv #(value/round % -1) [25 35])))
  (is (= 9007199254740993N (value/round 9007199254740993N 2))))

(deftest sum-numbers-only
  (is (= 4.5 (value/sum [nil 3 true "5" 1.5 false 0 []])))
  (is (= 0 (value/sum [nil false "0"])))
  (is (= 0 (value/sum nil))))

(deftest present-nonblank-text-only
  (is (= " 0 " (value/present " 0 ")))
  (is (every? nil? (map value/present [nil false true 0 [] {} "" " \t\n"]))))

(deftest div-floor-rounds-down
  (is (= [0 2 -1 -3] (mapv #(value/div-floor % 4) [3 8 -1 -9])))
  (is (= 0 (value/div-floor 1 -4))))
