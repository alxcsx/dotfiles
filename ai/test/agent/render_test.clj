(ns agent.render-test
  (:require [agent.analytics.render :as render]
            [clojure.test :refer [deftest is testing]]))

(deftest helper-behavior
  (testing "duration formatting"
    (is (= "-" (render/fmt-dur nil)))
    (is (= "0s" (render/fmt-dur 0.4)))
    (is (= "60s" (render/fmt-dur 59.6)))
    (is (= "1m" (render/fmt-dur 60)))
    (is (= "2m" (render/fmt-dur 125.5)))))
