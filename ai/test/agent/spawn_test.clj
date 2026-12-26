(ns agent.spawn-test
  (:require [agent.cooldown :as cooldown]
            [agent.spawn :as spawn]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))

(declare write-text!)

(deftest agent-argv-builds-each-agents-command
  (let [ctx {:env {} :which-fn (constantly "/bin/agent")}]
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "task"]
           (spawn/agent-argv ctx "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "llamacpp/local-code" "--max-time" "2h" "task"]
           (spawn/agent-argv (assoc ctx :env {"ASK_MAX_TIME" "2h"}) "omp" "local-code" "" "task")))
    (is (= ["/bin/agent" "--model" "gemini-4-hydrogen-xhigh" "--effort" "xhigh" "-i" "task"]
           (spawn/agent-argv ctx "agy" "hydrogen" "xhigh" "task")))
    (is (= ["/bin/agent" "--model" "gpt-oss-120b-medium" "-i" "task"]
           (spawn/agent-argv ctx "agy" "gpt-oss" "" "task")))
    (is (= ["env" "OPENCODE_FLAGS=todo" "OPENCODE_CONFIG_CONTENT={\"model\":\"opencode/free\"}"
            "/bin/agent" "--standalone" "--prompt" "task"]
           (spawn/agent-argv ctx "opencode" "opencode/free" "high" "task")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"blocked"
                          (spawn/agent-argv ctx "omp" "beam-free" "" "task")))))

(deftest pick-role-and-explicit-target
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          roles-path (fs/path root "agents" "roles.json")
          ctx {:bin-dir (str bin)
               :env {"HOME" (str root)}
               :now-fn (constantly 1000)
               :which-fn (fn [cmd] (when (= cmd "claude") "/bin/claude"))}]
      (write-text! roles-path (json/generate-string
                               {"implement" {"agents" ["claude:sonnet"]}
                                "review" {"agents" ["claude:opus"]}}))
      (is (= ["implement" "claude" "sonnet"] (spawn/pick ctx "implement" {"claude" "ok"})))
      (is (= ["claude" "claude" "sonnet"] (spawn/pick ctx "claude:sonnet" {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no candidate"
                            (spawn/pick ctx "implement" {"claude" "out"}))))))

(deftest pick-prefers-the-free-copy-and-skips-cooling-models
  (fs/with-temp-dir [root {}]
    (let [now (atom 1000)
          paid "opencode-go/flash"
          model (fn [id cost] {"canonical_model_id" id "cost" {"input" cost "output" cost}})
          ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin")))
               :env {"HOME" (str root)}
               :now-fn (fn [] @now)
               :which-fn (fn [cmd] (str "/bin/" cmd))}
          pick (fn [target] (vec (rest (spawn/pick ctx target {"omp" "ok" "agy" "ok"}))))]
      (write-text! (fs/path root "agents" "roles.json")
                   (json/generate-string {"implement" {"agents" [(str "omp:" paid) "agy:hydrogen"]}
                                          "hard" {"agents" ["omp:opencode-go/pro"]}}))
      (is (= ["omp" paid] (pick "implement")) "no catalog, no swap")
      (write-text! (fs/path root ".cache" "opencode" "models.json")
                   (json/generate-string
                    {"opencode-go" {"models" {"flash" (model "x/flash" 1) "pro" (model "x/pro" 2)}}
                     "opencode" {"models" {"gratis" (model "x/flash" 0) "pro" (model "x/pro" 2)
                                           "other-free" (model "x/other" 0)}}}))
      (is (= ["opencode" "opencode/gratis"] (pick "implement") (pick (str "omp:" paid))))
      (is (= ["omp" "opencode-go/pro"] (pick "hard")) "a paid copy is not a free twin")
      (cooldown/record! ctx "opencode:opencode/gratis" "quota" 2000 "limit")
      (is (= ["omp" paid] (pick "implement") (pick (str "omp:" paid))))
      (cooldown/record! ctx (str "omp:" paid) "outage" 1500 "overloaded")
      (is (= ["agy" "hydrogen"] (pick "implement")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cooling down" (pick (str "omp:" paid))))
      (reset! now 1600)
      (is (= ["omp" paid] (pick "implement")) "the shorter cooldown is over")
      (cooldown/clear! ctx "opencode:opencode/gratis")
      (is (= ["opencode" "opencode/gratis"] (pick "implement"))))))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))
