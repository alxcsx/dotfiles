(ns agent.config-version-test
  (:require [agent.config-version :as config-version]
            [agent.proc :as proc]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is]]))

(declare write! changed)

(deftest each-part-changes-only-with-its-own-files
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/path root "bin")) :env (into {} (System/getenv))}
          roles (fn [implement]
                  (write! root "agents/roles.json"
                          (json/generate-string {"implement" implement
                                                 "read" {"context" false "rules" "short"}})))
          snap #(config-version/snapshot ctx "implement" "omp")
          after (fn [edit!] (let [before (snap)] (edit!) (changed before (snap))))]
      (write! root "agents/AGENTS.md" "rules")
      (roles {"agents" ["omp:a"]})
      (is (= #{"prompt" "routing" "harness" "gate"} (set (keys (snap)))) "no git, no commit")
      (is (= #{} (after #(write! root "omp/config.yml.lock" ""))))
      (is (= #{} (after #(write! root "agy/settings.json" "{}"))) "another agent's settings")
      (is (= #{"harness"} (after #(write! root "omp/extensions/x.ts" "x"))))
      (is (= #{"gate"} (after #(write! root "src/agent/gate/shell.clj" "x"))))
      (is (= #{"routing"} (after #(roles {"agents" ["omp:b"]}))))
      (is (= #{"prompt"} (after #(roles {"agents" ["omp:b"] "rules" "r"}))))
      (let [read-role #(config-version/snapshot ctx "read" "omp")
            before (read-role)]
        (is (= #{"prompt"} (after #(write! root "agents/AGENTS.md" "new rules"))))
        (is (= before (read-role)) "a role without context files never sees the shared rules"))
      (is (not (contains? (config-version/snapshot ctx "omp" "omp") "routing")) "started by agent name"))))

(deftest records-the-commit-and-uncommitted-changes
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/path root "bin")) :env (into {} (System/getenv))}
          git (fn [& args]
                (is (zero? (:exit (proc/run-capture
                                   {:cmd (into ["git" "-C" (str root) "-c" "user.name=t" "-c" "user.email=t@t"
                                                "-c" "commit.gpgsign=false"] args)} 5000)))))
          state #(select-keys (config-version/snapshot ctx "implement" "omp") ["commit" "dirty"])]
      (write! root "agents/roles.json" "{}")
      (git "init" "-q")
      (git "add" ".")
      (git "commit" "-qm" "one")
      (is (re-matches #"[0-9a-f]{12}" (get (state) "commit")))
      (is (false? (get (state) "dirty")))
      (write! root "agents/roles.json" "{ }")
      (is (true? (get (state) "dirty"))))))

(deftest unreadable-config-never-stops-a-launch
  (is (nil? (config-version/snapshot {:bin-dir "/nonexistent/bin" :env {}} "implement" "omp"))))

(defn- changed [before after]
  (set (for [[part version] after :when (not= version (get before part))] part)))

(defn- write! [root path text]
  (let [file (fs/path root path)]
    (fs/create-dirs (fs/parent file))
    (spit (str file) text)))
