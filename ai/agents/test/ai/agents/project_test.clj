(ns ai.agents.project-test
  (:require [ai.agents.project :as project]
            [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]))

(deftest project-snapshot
  (fs/with-temp-dir [dir {}]
    (let [root (str (fs/canonicalize dir))
          write (fn [path text]
                  (let [file (fs/path root path)]
                    (fs/create-dirs (fs/parent file))
                    (spit (str file) text)
                    file))
          names (fn [] (map #(get % "id") (project/commands {} root)))]
      (testing "handoffs list only pending notes"
        (write ".agents/handoff/open.md" "# Finish login\n\nGoal\n")
        (write ".agents/handoff/closed.md" "# Old\n\nHandoff status: done 1700000000\n")
        (is (= ["Finish login"] (map #(get % "title") (project/pending-handoffs root root)))))
      (testing "commands come from every manifest without running it"
        (write "bb.edn" "{:tasks {:init (throw (Exception.)) -hidden 1 lint {:doc \"Lint\" :task (re-find #\"x\" \"x\")}}}")
        (write "package.json" "{\"scripts\":{\"dev\":\"vite\"}}")
        (write "pnpm-lock.yaml" "")
        (fs/set-posix-file-permissions (write "bin/go" "#!/bin/sh\n") "rwxr-xr-x")
        (is (= ["bb:lint" "pnpm:dev" "script:./bin/go"] (names))))
      (testing "commands point at their definition"
        (write "bb.edn" "{:tasks\n {lint 1\n  fmt 2}}")
        (write "package.json" "{\"dev\": 1,\n\"scripts\": {\n\"dev\": \"vite\"}}")
        (is (= [["bb.edn" 3] ["bb.edn" 2] ["package.json" 3] ["go" nil]]
               (map (juxt #(fs/file-name (get % "file")) #(get % "line")) (project/commands {} root)))))
      (testing "a broken manifest hides only itself"
        (write "bb.edn" "{:tasks {")
        (is (= ["pnpm:dev" "script:./bin/go"] (names)))))))

(deftest just-recipes
  (is (= [["just:db" true 3] ["just:dev" false 2]]
         (map (juxt #(get % "id") #(get % "args") #(get % "line"))
              (project/just-recipes
               {"recipes" {"dev" {"name" "dev" "parameters" [{"default" "." "kind" "singular"}]}
                           "db" {"name" "db" "parameters" [{"kind" "singular"}]}
                           "_x" {"name" "_x" "private" true}}}
               "justfile"
               "dev := 'x'\ndev dir='.':\n@db name:\n")))))
