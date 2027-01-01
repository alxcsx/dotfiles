(ns ai.agents.cooldown-test
  (:require [ai.agents.cooldown :as cooldown]
            [clojure.test :refer [are deftest is]]))

(deftest kind-of-model-error
  (are [expected packet] (= expected (cooldown/kind packet))
    "quota" {"name" "retry" "message" "Free usage exceeded, add credits"}
    "quota" {"name" "rate_limit" "message" ""}
    "quota" {"status" 403 "message" "Insufficient balance"}
    "quota" {"status" 429}
    "login" {"name" "ProviderAuthError" "message" "x"}
    "login" {"name" "authentication_failed"}
    "login" {"name" "cloud_credential_error"}
    "login" {"status" "401" "message" "no"}
    "outage" {"status" 529 "message" "Overloaded"}
    "outage" {"status" 500}
    "outage" {"message" "Model foo-free is not supported"}
    "deadline" {"kind" "deadline" "message" "time"}
    "error" {"status" 400 "message" "prompt is too long"}
    "error" {}))

(deftest cooldown-ends-at-the-reset-or-in-half-an-hour
  (are [seconds packet] (= (+ 1000 seconds) (cooldown/until 1000 packet))
    1800 {}
    1800 {"reset" 900}
    5000 {"reset" 6000}
    90 {"retry_after" "90"}
    60 {"retry_after" 2}
    1800 {"retry_after" "Wed, 21 Oct"}
    12000 {"message" "Limit reached. Try again in 3h 20m."}
    12000 {"message" "resets in 3 hours, 20 minutes"}
    12000 {"message" "resets in 3h20m"}
    1800 {"message" "failed in 2 models"})
  (is (= (+ 1000 (* 31 86400)) (cooldown/until 1000 {"reset" 1e12}))))
