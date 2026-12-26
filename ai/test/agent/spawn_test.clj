(ns agent.spawn-test
  (:require [agent.spawn :as spawn]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))

(declare write-text!)

(deftest agent-argv-builds-omp-and-agy-commands
  (let [ctx {:env {} :which-fn (constantly "/bin/agent")}]
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "task"]
           (spawn/agent-argv ctx "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "--max-time" "2h" "task"]
           (spawn/agent-argv (assoc ctx :env {"ASK_MAX_TIME" "2h"}) "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "gemini-4-hydrogen-xhigh" "--effort" "xhigh" "-i" "task"]
           (spawn/agent-argv ctx "agy" "hydrogen" "xhigh" "task")))
    (is (= ["/bin/agent" "--model" "gpt-oss-120b-medium" "-i" "task"]
           (spawn/agent-argv ctx "agy" "gpt-oss" "" "task")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"blocked"
                          (spawn/agent-argv ctx "omp" "beam-free" "" "task")))))

(deftest pick-role-and-explicit-target
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          roles-path (fs/path root "agents" "roles.json")
          ctx {:bin-dir (str bin)
               :env {}
               :which-fn (fn [cmd] (when (= cmd "claude") "/bin/claude"))}]
      (write-text! roles-path (json/generate-string
                               {"implement" {"agents" ["claude:sonnet"]}
                                "review" {"agents" ["claude:opus"]}}))
      (is (= ["implement" "claude" "sonnet"] (spawn/pick ctx "implement" {"claude" "ok"})))
      (is (= ["claude" "claude" "sonnet"] (spawn/pick ctx "claude:sonnet" {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no candidate"
                            (spawn/pick ctx "implement" {"claude" "out"}))))))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))
