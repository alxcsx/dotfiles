(ns ai.agents.doctor-test
  (:require [ai.agents.doctor :as doctor]
            [ai.agents.models :as models]
            [ai.agents.spec :as spec]
            [ai.agents.disabled :as disabled]
            [clojure.test :refer [deftest is]]))

(deftest roles-with-dropped-models
  (with-redefs [disabled/entries (constantly ["agy:off"])
                models/unknown? (fn [_ _ model] (contains? #{"old" "off" "llamacpp/local-code"} model))
                spec/roles-data (constantly {"implement" {"agents" ["agy:old" "agy:new" "agy:off"]}
                                             "local" {"agents" ["omp:llamacpp/local-code" "omp:llamacpp/local-fast"]}
                                             "code" {"agents" ["omp:llamacpp/local-code"]}})]
    (is (= [["bad" "code has no model on this machine"]
            ["warn" "implement lists agy:old, which its agent does not offer"]]
           (sort (map (juxt #(get % "level") #(get % "text")) (doctor/check-roles {}))))
        "one missing alias is fine while another is there; disabled models are ignored")))

(deftest local-models-that-fail-or-are-crowded
  (let [status [{"id" "local-code" "status" {"failed" true}}
                {"id" "local-read" "status" {"args" ["--ctx-size" "32768"]}}
                {"id" "local-fast" "status" {"args" ["--ctx-size" "32768"]}}]
        run (fn [model n] {"event" "report" "work" {"context_first" n "models" {(str "llamacpp/" model) 1}}})]
    (is (= ["local-code cannot load"] (map #(get % "text") (doctor/check-local status))))
    (is (= ["local-read starts with 18000 of its 32768 tokens used"]
           (map #(get % "text") (doctor/check-context [(run "local-read" 18000) (run "local-fast" 9000)] status))))))

(deftest habits-need-enough-runs
  (let [runs (fn [n role] (mapcat #(vector {"at" 100 "event" "start" "name" (str role %) "role" role}
                                           {"at" 100 "event" "report" "name" (str role %)})
                                  (range n)))
        graded (fn [role] (map #(hash-map "at" 100 "event" "grade" "name" (str role %)) (range 10)))]
    (is (= 2 (count (doctor/check-habits (runs 10 "omp") 200))))
    (is (empty? (doctor/check-habits (runs 9 "omp") 200)))
    (is (= 1 (count (doctor/check-habits (runs 10 "implement") 200))) "roles used, still ungraded")
    (is (empty? (doctor/check-habits (into (runs 10 "implement") (graded "implement")) 200))
        "graded runs are not ungraded")))

(deftest tool-fix-hint-names-the-module
  (is (= #{"./dotsh --no-deps install ai/agents"}
         (set (map #(get % "fix") (doctor/check-tools {:which-fn (constantly nil)}))))))
