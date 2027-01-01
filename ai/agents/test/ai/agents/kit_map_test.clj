(ns ai.agents.kit-map-test
  "Verify repository map graphs, summaries, and architecture report checks."
  (:require [ai.agents.ask :as ask]
            [ai.agents.kit.checks :as checks]
            [ai.agents.kit.map :as repo-map]
            [babashka.fs :as fs]
            [babashka.process :as bp]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare with-repo write! commit! make-exe! run-check good-finding)

(deftest cycles-find-direct-and-indirect-loops
  (is (= [["a" "b" "c"] ["x" "y"]]
         (repo-map/cycles [["a" "b"] ["b" "c"] ["c" "a"] ["x" "y"] ["y" "x"] ["a" "x"] ["z" "a"] ["y" "leaf"]])))
  (is (= [] (repo-map/cycles [["a" "b"] ["b" "c"] ["a" "c"] ["a" "a"]]))))

(deftest cochanges-need-repetition-and-no-import
  (let [commits [["a" "b" "c"] ["a" "b" "c"] ["a" "b" "c"] ["a"]]]
    (is (= [{"a" "b" "b" "c" "together" 3 "of" 3}]
           (repo-map/cochanges commits [["a" "b"] ["c" "a"]]))
        "importing pairs are explained already")
    (is (= [] (repo-map/cochanges (take 2 commits) [])) "twice is chance")
    (is (= [] (repo-map/cochanges (repeat 5 (map str (range 40))) [])) "sweeping commits say nothing")
    (is (= [{"a" "a" "b" "b" "together" 3 "of" 4}]
           (repo-map/cochanges (concat (repeat 3 ["a" "b"]) (repeat 3 ["a" "x"]) [["b" "y"]])
                               [["a" "x"] ["b" "y"]]))
        "the denominator is the rarer file's commit count")
    (is (= [{"a" "a" "b" "b" "together" 3 "of" 6}]
           (repo-map/cochanges (concat (repeat 3 ["a" "b"]) (repeat 3 ["a" "x"]) (repeat 3 ["b" "y"]))
                               [["a" "x"] ["b" "y"]]))
        "exactly half of the commits is enough")))

(deftest map-measures-reports-changes-and-names-what-it-could-not-do
  (with-repo
    (fn [root ctx]
      (write! root "web/a.ts" "import { b } from \"./b\"\nexport function shared() {}\nconst LIMIT = 3\nconst arrow = (x) => x\n")
      (write! root "web/b.ts" "export function shared() {}\n")
      (write! root "lib/x.ex" "defmodule App.X do\n  alias App.{Y, Z}\nend\n")
      (write! root "lib/y.ex" "defmodule App.Y do\nend\n")
      (write! root "run" "#!/usr/bin/env python3\ndef go():\n    pass\n")
      (write! root "notes.md" "text\n")
      (commit! root)
      (let [grep (make-exe! root "ast-grep"
                            (str "#!/bin/sh\necho '"
                                 (json/generate-string [{"file" "web/a.ts" "text" "import { b } from \"./b\""}])
                                 "'\n"))
            ctx (assoc ctx :which-fn #(when (= "ast-grep" %) grep))
            run #(with-out-str (is (= 0 (repo-map/run-cli ctx root []))))
            first-out (run)
            data (json/parse-string (slurp (str (fs/path root ".agents/map/map.json"))))]
        (is (= [["lib/x.ex" "lib/y.ex"] ["web/a.ts" "web/b.ts"]] (get data "edges")))
        (is (= ["lib/x.ex" "lib/y.ex" "run" "web/a.ts" "web/b.ts"] (sort (keys (get data "files")))))
        (is (= 1 (get-in data ["files" "web/b.ts" "importers"])))
        (is (zero? (get-in data ["files" "lib/x.ex" "importers"])))
        (is (= [{"name" "shared" "places" ["web/a.ts:2" "web/b.ts:1"]}] (get data "same_names")))
        (is (str/includes? first-out "Map: 5 source files,"))
        (is (str/includes? first-out "0 test files, 2 imports."))
        (is (str/includes? first-out "Largest files:\n  web/a.ts:1 4 lines\n  lib/x.ex:1 3 lines\n  run:1 3 lines"))
        (is (= ["run:2 go" "web/a.ts:2 shared" "web/a.ts:4 arrow" "web/b.ts:1 shared"]
               (str/split-lines (slurp (str (fs/path root ".agents/map/functions.txt"))))) "no constants or modules")
        (is (str/includes? first-out "size (scc is not installed)"))
        (is (str/includes? first-out "copy-paste (npx is not installed)"))
        (is (str/includes? (run) "Nothing changed since the last map."))
        (write! root "web/b.ts" "export function other() {}\n")
        (is (str/includes? (run) "Changed since the last map (re-read only these):\n  web/b.ts\n"))
        (is (str/blank? (:out (bp/shell {:dir root :out :string} "git" "status" "--short" ".agents")))
            "the map never shows up as a change")))))

(deftest map-check-accepts-a-good-report-and-rejects-each-defect
  (with-repo
    (fn [root ctx]
      (write! root "src/a.py" "def alpha():\n    pass\n")
      (write! root "src/b.py" "def beta():\n    pass\n")
      (commit! root)
      (let [ctx (assoc ctx :which-fn (constantly nil))
            findings! #(write! root ".agents/map/findings.md" %)
            kinds #(set (map (fn [{:keys [id]}] (second (str/split id #":"))) (run-check ctx root)))]
        (is (= #{"missing" "no-findings" "no-doc"} (kinds)))
        (with-out-str (repo-map/run-cli ctx root []))
        (write! root "ARCHITECTURE.md" "Start at `src/a.py`, then `alpha`.\n```\n`ghost`\n```\nSet `$HOME` or `<name>`.\n")
        (findings! (good-finding "merge" "src/a.py:1, `src/b.py:1`" ""))
        (is (= #{} (kinds)))
        (findings! "No findings.\n")
        (is (= #{} (kinds)))
        (findings! "Looks fine.\n")
        (is (= #{"no-findings"} (kinds)))
        (doseq [[expected kind where callers]
                [["merge" "merge" "src/a.py:1, src/a.py:1" ""]
                 ["extract" "extract" "src/a.py:1" "src/b.py:1"]
                 ["where" "split" "src/a.py" ""]
                 ["place" "split" "src/a.py:99" ""]
                 ["place" "split" "src/gone.py:1" ""]
                 ["kind" "rewrite" "src/a.py:1" ""]]]
          (testing (str expected " " where)
            (findings! (good-finding kind where callers))
            (is (= #{expected} (kinds)))))
        (findings! (good-finding "standalone" "src/a.py:1" ""))
        (is (= #{} (kinds)) "an app of its own needs no callers")
        (findings! (str/replace (good-finding "split" "src/a.py:1" "") #"- cause: .*\n" ""))
        (is (= #{"fields"} (kinds)))
        (findings! (str/join (repeat 11 (good-finding "split" "src/a.py:1" ""))))
        (is (= #{"too-many"} (kinds)))
        (findings! "No findings.\n")
        (write! root "ARCHITECTURE.md" "See `src/gone.py` and `ghost_fn`.\n")
        (is (= ["map:name:src/gone.py" "map:name:ghost_fn"] (map :id (run-check ctx root))))
        (write! root "ARCHITECTURE.md" "See `src/`.\n")
        (write! root "src/a.py" "def alpha():\n    return 1\n")
        (is (= #{"stale"} (kinds)))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- write! [root rel content]
  (let [path (fs/path root rel)]
    (fs/create-dirs (fs/parent path))
    (spit (str path) content)))

(defn- git! [root & args]
  (apply bp/shell {:dir root :out :discard :err :discard} "git" "-c" "user.name=t" "-c" "user.email=t@example.com"
         "-c" "commit.gpgsign=false" args))

(defn- commit! [root]
  (git! root "add" ".")
  (git! root "commit" "-m" "init"))

(defn- with-repo [f]
  (fs/with-temp-dir [dir {}]
    (let [root (str (fs/create-dirs (fs/path (fs/canonicalize dir) "repo")))]
      (git! root "init" "-q")
      (f root (ask/context {"PATH" (System/getenv "PATH") "HOME" (str (fs/path dir "home"))} {:cwd root})))))

(defn- make-exe! [root tool script]
  (let [path (str (fs/path (fs/parent root) "bin" tool))]
    (fs/create-dirs (fs/parent path))
    (spit path script)
    (fs/set-posix-file-permissions path "rwxr-xr-x")
    path))

(defn- run-check [ctx root]
  (:open (checks/run-checks ctx ["map"] {:root root :changed [] :added {} :report ""})))

(defn- good-finding [kind where callers]
  (str "## 1. " kind ": Something to tidy\n- where: " where "\n- callers: " callers
       "\n- symptom: s\n- cause: c\n- consequence: q\n- fix: f\n- gain: high\n- effort: low\n"))
