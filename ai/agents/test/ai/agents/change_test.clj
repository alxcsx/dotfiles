(ns ai.agents.change-test
  (:require [ai.agents.ask :as ask]
            [ai.agents.change :as change]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as bp]
            [clojure.test :refer [deftest is testing]]))

(declare write! git! repo-with-worktree context measured-run)

(def ^:private rid "change-run-0123456789")

(deftest test-files-go-by-folder-or-name
  (is (every? change/test-file? ["test/a.clj" "x/tests/b.py" "__tests__/c.js" "src/a_test.clj" "a.test.ts" "b.spec.js"]))
  (is (not-any? change/test-file? ["src/a.clj" "contest/a.clj" "specs.md" "a_test/b.clj"])))

(deftest measures-added-lines-within-the-spec-files
  (fs/with-temp-dir [root {}]
    (let [{:keys [main tree]} (repo-with-worktree root)
          ctx (context root tree "src/**\ntest/**\n.agents/**")]
      (is (= {"files" 3 "lines" 7 "test_lines" 1} (into {} (measured-run ctx tree))))
      (let [saved (state/read-json (state/join-path (state/agents-dir (:env ctx)) "changes" (str rid ".json")))]
        (is (= (str (fs/real-path main)) (get saved "checkout")) "the main checkout, not the linked worktree")
        (is (= {"src/a.clj" 2 "src/b.clj" 3 "test/a_test.clj" 1}
               (update-vals (get saved "files") count)) "blank lines are not kept")))))

(deftest a-run-that-cannot-be-measured-reports-nothing
  (fs/with-temp-dir [root {}]
    (let [{:keys [main tree]} (repo-with-worktree root)
          ctx (context root tree "")
          base (change/snapshot ctx (str tree))]
      (is (nil? (change/measure! ctx rid)) "no recorded diff base")
      (is (nil? (change/measure! ctx "bad")))
      (state/write-json! (state/launch-path (:env ctx) rid)
                         {"diff_base" (assoc base "commit" "0000000000000000000000000000000000000000")})
      (is (nil? (change/measure! ctx rid)) "a commit git does not know")
      (git! main "config" "extensions.worktreeConfig" "true")
      (state/write-json! (state/launch-path (:env ctx) rid) {"diff_base" base})
      (is (nil? (change/measure! ctx rid)) "a child-writable worktree config is not trusted"))))

(deftest links-made-by-a-child-are-not-read
  (fs/with-temp-dir [root {}]
    (let [{:keys [tree]} (repo-with-worktree root)
          ctx (context root tree "")
          secret (fs/path root "secret")]
      (write! secret "one\ntwo\n")
      (is (= 0 (get (measured-run ctx tree #(fs/create-sym-link (fs/path tree "link") secret)) "lines"))))))

(deftest a-git-folder-redirected-by-a-child-runs-nothing
  (fs/with-temp-dir [root {}]
    (let [{:keys [main tree]} (repo-with-worktree root)
          ctx (context root tree "")
          evil (fs/path root "evil")
          pwned (fs/path root "pwned")
          redirect! (fn []
                      (fs/copy-tree (fs/path main ".git") evil)
                      (git! root "config" "-f" (str (fs/path evil "config")) "filter.x.clean" (str "touch " pwned "; cat"))
                      (write! (fs/path main ".git/worktrees/tree/commondir") (str evil "\n"))
                      (write! (fs/path tree ".gitattributes") "* filter=x\n")
                      (write! (fs/path tree "src/a.clj") "new\n"))]
      (is (= 2 (get (measured-run ctx tree redirect!) "lines")))
      (is (not (fs/exists? pwned))))))

(deftest fate-counts-repeated-lines-once-each
  (fs/with-temp-dir [root {}]
    (let [{:keys [main tree]} (repo-with-worktree root)
          now (* 10 86400)
          ctx (assoc (context root tree "") :now-fn (constantly now))
          history (state/history-path (:env ctx))
          fates #(filterv (fn [e] (= "fate" (get e "event"))) (state/read-journal history))
          report! (fn [at] (state/append-jsonl! history {"event" "report" "name" "kid" "run_id" rid "at" at}))]
      (measured-run ctx tree #(write! (fs/path tree "src/c.clj") "x\nx\nx\ny\n"))
      (write! (fs/path main "src/c.clj") "  x\nz\nx\n")
      (report! (- now 100))
      (change/record-fates! ctx)
      (is (empty? (fates)) "too recent to judge")
      (report! (- now (* 3 86400)))
      (change/record-fates! ctx)
      (change/record-fates! ctx)
      (is (= [["kid" rid 2 4]] (mapv (juxt #(get % "name") #(get % "run_id") #(get % "kept") #(get % "added")) (fates))))
      (testing "a missing checkout is skipped"
        (spit history "")
        (report! 0)
        (fs/delete-tree main)
        (change/record-fates! ctx)
        (is (empty? (fates)))))))

(defn- write! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content))

(defn- git! [dir & args]
  (apply bp/shell {:dir (str dir) :out :discard :err :discard}
         "git" "-c" "user.email=t@e.com" "-c" "user.name=T" "-c" "commit.gpgsign=false" args))

(defn- repo-with-worktree [root]
  (let [main (fs/create-dirs (fs/path root "main"))
        tree (fs/path root "tree")]
    (git! main "init" "-q")
    (write! (fs/path main "src/a.clj") "old\n")
    (git! main "add" ".")
    (git! main "commit" "-qm" "init")
    (git! main "worktree" "add" "-q" (str tree))
    {:main main :tree tree}))

(defn- context [root tree files]
  (ask/context {"HOME" (str root) "PATH" (System/getenv "PATH") "XDG_STATE_HOME" (str (fs/path root "state"))
                "ASK_WORKSPACE" (str tree) "ASK_BASE" (str tree) "ASK_SPEC_FILES" files}
    {:cwd (str tree) :now-fn (constantly 1000)}))

(defn- measured-run
  "Record the diff base as a launch does, change the tree and measure it."
  ([ctx tree]
   (measured-run ctx tree (fn []
                            (write! (fs/path tree "src/a.clj") "old\nnew\n\nmore\n")
                            (write! (fs/path tree "src/b.clj") "b1\nb2\nb3\n")
                            (write! (fs/path tree "test/a_test.clj") "t\n")
                            (write! (fs/path tree "docs/out.md") "not in files\n")
                            (write! (fs/path tree ".agents/handoff/x.md") "note\n"))))
  ([ctx tree change!]
   (state/write-json! (state/launch-path (:env ctx) rid) {"diff_base" (change/snapshot ctx (str tree))})
   (change!)
   (change/measure! ctx rid)))

(deftest a-git-file-rewritten-by-the-child-is-not-followed
  (fs/with-temp-dir [root {}]
    (let [{:keys [main tree]} (repo-with-worktree root)
          ctx (context root tree "")
          change! (fn []
                    (write! (fs/path tree "src/a.clj") "old\nnew\n")
                    (write! (fs/path tree ".git") "gitdir: /nonexistent\n"))]
      (is (= 1 (get (measured-run ctx tree change!) "lines")))
      (is (= (str (fs/real-path main))
             (get (state/read-json (state/join-path (state/agents-dir (:env ctx)) "changes" (str rid ".json"))) "checkout"))))))
