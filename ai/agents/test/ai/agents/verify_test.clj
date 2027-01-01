(ns ai.agents.verify-test
  (:require [ai.agents.ask :as ask]
            [ai.agents.spec :as spec]
            [ai.agents.verify :as verify]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare write-text! isolated-env git!)

(deftest scope-reports-only-new-outside-changes
  (fs/with-temp-dir [root {}]
    (let [root (fs/real-path root) ; macOS: /var links to /private/var
          workspace (fs/create-dirs (fs/path root "workspace [test]"))
          base (fs/create-dirs (fs/path workspace "subdir"))
          ctx (ask/context (isolated-env root) {:cwd (str workspace)})
          write! #(write-text! (fs/path workspace %1) %2)
          allowed ["docs/[oa]*.md" "src/**/allowed?.txt" (str (fs/path root "workspace [[]test[]]" "abs-ok"))]]
      (git! ctx "init" "-q")
      (doseq [name ["tracked" "staged" "restored" "renamed"]]
        (write! name "index"))
      (git! ctx "add" "--" "tracked" "staged" "restored" "renamed")
      (doseq [name ["tracked" "staged" "restored" "untracked" "unchanged"]]
        (write! name "before"))
      (let [baseline (verify/scope-snapshot ctx (str workspace) (str base) allowed)
            ctx (update ctx :env merge {"ASK_WORKSPACE" (str workspace)
                                        "ASK_BASE" (str base)
                                        "ASK_SPEC_FILES" (str/join "\n" allowed)
                                        "ASK_BASELINE" (json/generate-string baseline)})]
        (is (= "SCOPE ok\n" (verify/scope-note ctx)))
        (doseq [name ["docs/ok.md" "subdir/src/allowed1.txt" "abs-ok" ".agents/handoff/report.md"]]
          (write! name "allowed"))
        (is (= "SCOPE ok\n" (verify/scope-note ctx)))
        (doseq [name ["tracked" "staged" "untracked"]]
          (write! name "after"))
        (git! ctx "add" "--" "staged")
        (write! "staged" "before")
        (write! "restored" "index")
        (fs/move (fs/path workspace "renamed") (fs/path workspace "renamed\nfile"))
        (write! "docs/nested/not.md" "a single * cannot cross /")
        (is (= (str "SCOPE: outside files[]: docs/nested/not.md, renamed, 'renamed\\nfile', "
                    "restored, staged, tracked, untracked\n")
               (verify/scope-note ctx)))))))

(deftest scope-ignores-sibling-edits
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context (isolated-env root) {:cwd (str root)})
          start (fn [name at files] {"event" "start" "name" name "at" at "worktree" "/w" "cwd" "/w" "files" files})
          history (str (fs/path root "state" "agents" "history.jsonl"))
          report "CHECKS 1/1\nSCOPE: outside files[]: mine, theirs/a, logged, old\ndone"]
      (write-text! history
                   (str/join "\n" (map json/generate-string
                                       [(start "gone" 1 ["old"])
                                        {"event" "report" "name" "gone" "at" 5}
                                        (start "me" 10 ["x"])
                                        (start "other" 12 ["theirs/*"])
                                        {"event" "write_gate" "name" "third" "at" 13 "action" "auto" "path" "/w/logged"}])))
      (is (= "CHECKS 1/1\nSCOPE: outside files[]: mine, old\nSIBLING edits ignored: 2\ndone"
             (verify/without-sibling-edits ctx "me" report)))
      (is (= "SCOPE ok\nSIBLING edits ignored: 1"
             (verify/without-sibling-edits ctx "me" "SCOPE: outside files[]: logged")))
      (is (= "SCOPE ok\n" (verify/without-sibling-edits ctx "me" "SCOPE ok\n"))))))

(deftest acceptance-shares-one-deadline
  (fs/with-temp-dir [root {}]
    (let [commands ["true" "false" "slow-check" "never-run"]
          clock (atom 10)
          calls (atom [])
          ctx (ask/context {"ASK_ACCEPT" (json/generate-string commands) "ASK_BASE" (str root)}
                {:cwd (str root) :mono-fn #(deref clock) :check-seconds 3})]
      (with-redefs [spec/run (fn [_ [_ _ command] {:keys [timeout dir]}]
                               (swap! calls conj [command timeout dir])
                               (swap! clock inc)
                               (case command
                                 "true" {:exit 0 :out ""}
                                 "false" {:exit 1 :out ""}
                                 "slow-check" (throw (ex-info "process timed out" {:type :timeout}))
                                 (throw (AssertionError. (str "Unexpected command: " command)))))]
        (let [[summary acceptance] (verify/check-accept-result ctx)]
          (is (= (str "CHECKS 1/4 (failed: false) (timed out: slow-check) "
                      "(not run: 1; deadline expired: never-run)\n") summary))
          (is (= {"passed" 1 "total" 4
                  "results" [{"index" 1 "status" "passed" "command" "true"}
                             {"index" 2 "status" "failed" "command" "false"}
                             {"index" 3 "status" "timed_out" "command" "slow-check"}
                             {"index" 4 "status" "skipped" "command" "never-run"}]}
                 acceptance)))
        (is (= ["never-run"] (:skipped (verify/run-accept ctx ["never-run"] {:timeout 0})))))
      (is (= [["true" 3.0 (str root)] ["false" 2.0 (str root)] ["slow-check" 1.0 (str root)]] @calls)))))

(deftest verify-reports-last-line-across-both-streams
  (fs/with-temp-dir [root {}]
    (let [ctx (ask/context (isolated-env root) {:cwd (str root)})
          path (fs/path root "spec.json")
          commands ["echo info; echo diagnostic >&2; false"
                    "echo warning >&2; echo summary; false"]]
      (write-text! path (json/generate-string {"goal" "Test diagnostics" "files" ["*"] "accept" commands}))
      (let [out (with-out-str
                  (is (= 1 (verify/verify ctx (str path) "."))))]
        (is (= (mapv #(str "[FAIL] " %1 " — " %2) commands ["diagnostic" "summary"])
               (str/split-lines out)))))))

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

(defn- git! [ctx & args]
  (let [result (spec/run ctx (into ["git"] args))]
    (when-not (zero? (:exit result))
      (throw (ex-info "git fixture setup failed" (assoc result :args args))))))
