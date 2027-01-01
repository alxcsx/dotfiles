(ns ai.agents.config-version-test
  (:require [ai.agents.config-version :as config-version]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare write! changed)

(deftest each-part-changes-only-with-its-own-files
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/path root "bin")) :env (into {} (System/getenv))}
          roles (fn [implement]
                  (write! root "config/roles.json"
                          (json/generate-string {"implement" implement
                                                 "read" {"context" false "rules" "short"}})))
          snap #(config-version/snapshot ctx "implement" "omp")
          after (fn [edit!] (let [before (snap)] (edit!) (changed before (snap))))]
      (write! root "config/AGENTS.md" "rules")
      (roles {"agents" ["omp:a"]})
      (is (empty? (select-keys (snap) ["commit" "dirty"])) "no git, no checkout metadata")
      (is (= #{} (after #(write! root "omp/config.yml.lock" ""))))
      (is (= #{} (after #(write! root "agy/settings.json" "{}"))) "another agent's settings")
      (is (= #{"harness"} (after #(write! root "omp/extensions/x.ts" "x"))))
      (is (= #{"gate"} (after #(write! root "src/ai/agents/gate/shell.clj" "x"))))
      (is (= #{"routing"} (after #(roles {"agents" ["omp:b"]}))))
      (is (= #{"prompt"} (after #(roles {"agents" ["omp:b"] "rules" "r"}))))
      (let [read-role #(config-version/snapshot ctx "read" "omp")
            before (read-role)]
        (is (= #{"prompt"} (after #(write! root "config/AGENTS.md" "new rules"))))
        (is (= before (read-role)) "a role without context files never sees the shared rules"))
      (is (not (contains? (config-version/snapshot ctx "omp" "omp") "routing")) "started by agent name"))))

(deftest records-the-commit-and-uncommitted-changes
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/path root "bin")) :env (into {} (System/getenv))}
          git (fn [& args]
                (str/trim (:out (apply proc/shell {:dir (str root) :out :string :err :string}
                                       "git" "-c" "user.name=t" "-c" "user.email=t@t"
                                       "-c" "commit.gpgsign=false" args))))
          state #(select-keys (config-version/snapshot ctx "implement" "omp") ["commit" "dirty"])]
      (write! root "config/roles.json" "{}")
      (git "init" "-q")
      (git "add" ".")
      (git "commit" "-qm" "one")
      (let [commit (git "rev-parse" "--short=12" "HEAD")]
        (is (= {"commit" commit "dirty" false} (state)))
        (write! root "config/roles.json" "{ }")
        (is (= {"commit" commit "dirty" true} (state)))))))

(deftest unreadable-config-never-stops-a-launch
  (fs/with-temp-dir [root {}]
    (let [ctx {:bin-dir (str (fs/path root "bin")) :env {}}]
      (doseq [text [nil "{"]]
        (when text (write! root "config/roles.json" text))
        (is (nil? (config-version/snapshot ctx "implement" "omp")) (or text "missing roles.json"))))))

(defn- changed [before after]
  (set (for [part (keys (merge before after)) :when (not= (get before part) (get after part))] part)))

(defn- write! [root path text]
  (let [file (fs/path root path)]
    (fs/create-dirs (fs/parent file))
    (spit (str file) text)))
