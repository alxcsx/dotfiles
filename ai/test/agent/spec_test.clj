(ns agent.spec-test
  (:require [agent.ask :as ask]
            [agent.spec :as spec]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare write-text! isolated-env)

(deftest spec-validation
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context (isolated-env root) {:cwd (str root)})
          path (fs/path root "spec.json")
          valid {"goal" "Check the workspace" "files" ["src/**"] "accept" ["true"] "effort" "high"}]
      (write-text! path (json/generate-string valid))
      (is (= valid (spec/load-spec ctx path)))
      (doseq [[field spec-value error]
              [["goal" (dissoc valid "goal") #"goal must be a non-empty string"]
               ["files type" (assoc valid "files" "src/**") #"files must be an array"]
               ["files" (assoc valid "files" ["src/a\nsrc/b"]) #"files entries must be single-line paths or globs"]
               ["accept" (assoc valid "accept" ["if then"]) #"accept\[\] has invalid Bash syntax"]
               ["accept empty" (assoc valid "accept" []) #"accept needs at least one shell command"]
               ["accept missing" (dissoc valid "accept") #"accept needs at least one shell command"]
               ["needs_sudo" (assoc valid "needs_sudo" "yes") #"needs_sudo must be a boolean"]
               ["out_of_scope" (assoc valid "out_of_scope" "allow") #"out_of_scope must be one of: prompt, deny"]
               ["report_max_lines" (assoc valid "report_max_lines" 0) #"report_max_lines must be a positive integer"]
               ["role" (assoc valid "role" "review") #"unknown field: role"]
               ["effort" (assoc valid "effort" "extreme") #"effort must be one of"]
               ["kit type" (assoc valid "kit" "debunk") #"kit must be an array"]
               ["kit blank" (assoc valid "kit" [""]) #"kit must be an array"]]]
        (testing field
          (write-text! path (json/generate-string spec-value))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo error (spec/load-spec ctx path)))))
      (testing "valid kit array"
        (let [with-kit (assoc valid "kit" ["debunk" "testing"])]
          (write-text! path (json/generate-string with-kit))
          (is (= with-kit (spec/load-spec ctx path))))))))

(deftest spec-task-renders-prompt
  (let [task (spec/spec-task {"goal" "Ship it"
                              "context" ["README.md"]
                              "files" ["src/**"]
                              "criteria" ["tests pass"]
                              "report_max_lines" 12
                              "accept" ["true"]})]
    (is (str/starts-with? task "Goal: Ship it\n"))
    (is (str/includes? task "Read first: README.md."))
    (is (str/includes? task "You may edit only: src/**."))
    (is (str/includes? task "- tests pass"))
    (is (str/includes? task "Report at most 12 lines"))
    (is (str/ends-with? task "Acceptance (shell commands; each must exit 0):\n- true"))))

(deftest run-timeout-kills-process
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context {"HOME" (str root)} {:cwd (str root)})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"process timed out"
                            (spec/run ctx ["/bin/sh" "-c" "sleep 5"] {:timeout 0.1}))))))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))

(defn- isolated-env [root]
  (let [tools (fs/create-dirs (fs/path root "tools"))]
    (doseq [tool ["bash" "git"]]
      (fs/create-sym-link (fs/path tools tool) (fs/absolutize (fs/which tool))))
    {"PATH" (str tools)
     "HOME" (str (fs/create-dirs (fs/path root "home")))
     "XDG_STATE_HOME" (str (fs/path root "state"))
     "GIT_CONFIG_NOSYSTEM" "1"
     "LC_ALL" "C.UTF-8"
     "AGENT_GATE_HC" (str (fs/path root "no-hc"))}))
