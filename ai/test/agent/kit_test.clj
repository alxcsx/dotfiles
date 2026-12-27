(ns agent.kit-test
  (:require [agent.ask :as ask]
            [agent.kit :as kit]
            [agent.kit.checks :as checks]
            [babashka.fs :as fs]
            [babashka.process :as bp]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(declare write-text! make-exe! init-git-repo! test-ctx with-out-str-code)

(deftest check-refs-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "src/app.clj") "line1\nline2\nline3\n")
    (let [ctx (test-ctx root)
          run #(checks/run-checks ctx ["refs"] {:root (str root) :changed [] :added {} :report %})]
      (testing "silent on valid refs, URLs, and WAIVE lines"
        (let [r (run "Updated src/app.clj:2 and src/app.clj:1-3. See https://example.com:8080/x.\nWAIVE refs:missing.clj:1 ok")]
          (is (= 1 (:passed r)))
          (is (empty? (:open r)))))
      (testing "fires on missing file and out-of-range line"
        (let [r (run "See src/missing.clj:4 and src/app.clj:99.")]
          (is (= 0 (:passed r)))
          (is (= #{"refs:src/missing.clj:4" "refs:src/app.clj:99"}
                 (set (map :id (:open r))))))))))

(deftest check-unused-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (init-git-repo! root)
    (write-text! (fs/path root "src/a.clj")
                 "(ns a)\n(defn used-fn [] 1)\n(defn orphan-fn [] 2)\n(defn -main [] (used-fn))\n")
    (write-text! (fs/path root "test/a_test.clj")
                 "(ns a-test)\n(defn test-helper [] 1)\n")
    (let [ctx (test-ctx root)
          added {"src/a.clj" [{:line 2 :text "(defn used-fn [] 1)"}
                              {:line 3 :text "(defn orphan-fn [] 2)"}
                              {:line 4 :text "(defn -main [] (used-fn))"}]
                 "test/a_test.clj" [{:line 2 :text "(defn test-helper [] 1)"}]}
          r (checks/run-checks ctx ["unused"] {:root (str root)
                                               :changed ["src/a.clj" "test/a_test.clj"]
                                               :added added :report ""})]
      (is (= 0 (:passed r)))
      (is (= ["unused:orphan-fn"] (mapv :id (:open r)))
          "skips referenced fn, entry point -main, and test files"))
    (testing "silent when symbol is referenced elsewhere"
      (write-text! (fs/path root "src/b.clj") "(ns b)\n(def x (orphan-fn))\n")
      (let [ctx (test-ctx root)
            r (checks/run-checks ctx ["unused"] {:root (str root)
                                                 :changed ["src/a.clj"]
                                                 :added {"src/a.clj" [{:line 3 :text "(defn orphan-fn [] 2)"}]}
                                                 :report ""})]
        (is (= 1 (:passed r)))
        (is (empty? (:open r)))))))

(deftest check-deps-fires-and-notes-missing-lockfile
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "package.json")
                 "{\n  \"name\": \"demo\",\n  \"dependencies\": {\n    \"ghost-pkg\": \"^1.0.0\"\n  }\n}\n")
    (let [ctx (test-ctx root)
          added {"package.json" [{:line 4 :text "    \"ghost-pkg\": \"^1.0.0\""}]}
          r1 (checks/run-checks ctx ["deps"] {:root (str root) :changed ["package.json"] :added added :report ""})]
      (is (= 0 (:passed r1)))
      (is (= ["deps:ghost-pkg"] (mapv :id (:open r1))))
      (is (str/includes? (:message (first (:open r1))) "not in lockfile or installed"))
      (testing "notes when in lockfile and clears with WAIVE reason"
        (write-text! (fs/path root "package-lock.json") "{\"packages\":{\"node_modules/ghost-pkg\":{}}}")
        (let [r2 (checks/run-checks ctx ["deps"] {:root (str root) :changed ["package.json"] :added added :report ""})]
          (is (not (str/includes? (:message (first (:open r2))) "not in lockfile"))))
        (let [r3 (checks/run-checks ctx ["deps"]
                                    {:root (str root) :changed ["package.json"] :added added
                                     :report "WAIVE deps:ghost-pkg needed for parsing"})]
          (is (= 1 (:passed r3)))
          (is (empty? (:open r3)))
          (is (= ["deps:ghost-pkg"] (mapv :id (:waived r3)))))
        (let [r4 (checks/run-checks ctx ["deps"]
                                    {:root (str root) :changed ["package.json"] :added added
                                     :report "WAIVE deps:ghost-pkg   "})]
          (is (= 0 (:passed r4)))
          (is (= ["deps:ghost-pkg"] (mapv :id (:open r4))) "empty waiver reason does not count"))))
    (testing "silent when no manifest changed"
      (let [r (checks/run-checks (test-ctx root) ["deps"] {:root (str root) :changed ["src/x.js"] :added {} :report ""})]
        (is (= 1 (:passed r)))
        (is (empty? (:open r)))))))

(deftest check-compile-filters-to-changed-files
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "src/good.py") "x = 1\n")
    (write-text! (fs/path root "src/bad.py") "print(unknown_name)\n")
    (let [fake-ruff (make-exe! (fs/path root "bin/ruff")
                               (str "#!/bin/sh\nfor f in \"$@\"; do\n  case \"$f\" in\n"
                                    "    *bad.py) echo 'src/bad.py:1:7: F821 Undefined name'; "
                                    "echo 'src/other.py:9:1: F821 Unrelated'; exit 1;;\n"
                                    "  esac\ndone\nexit 0\n"))
          ctx (assoc (test-ctx root) :which-fn (fn [c] (when (= c "ruff") (str fake-ruff))))]
      (testing "fires only on changed file errors, ignoring unrelated files"
        (let [r (checks/run-checks ctx ["compile"] {:root (str root) :changed ["src/bad.py"] :added {} :report ""})]
          (is (= 0 (:passed r)))
          (is (= ["compile:src/bad.py:1"] (mapv :id (:open r))))))
      (testing "silent on clean changed file"
        (let [r (checks/run-checks ctx ["compile"] {:root (str root) :changed ["src/good.py"] :added {} :report ""})]
          (is (= 1 (:passed r)))
          (is (empty? (:open r)))))
      (testing "skipped when tool missing"
        (let [r (checks/run-checks (assoc ctx :which-fn (constantly nil)) ["compile"]
                                   {:root (str root) :changed ["src/bad.py"] :added {} :report ""})]
          (is (= 0 (:passed r)))
          (is (= "compile" (:check (first (:not-run r))))))))))

(deftest check-format-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "lib/a.ex") "defmodule A do end\n")
    (write-text! (fs/path root "lib/bad.ex") "defmodule Bad do   end\n")
    (let [fake-mix (make-exe! (fs/path root "bin/mix")
                              (str "#!/bin/sh\nfor f in \"$@\"; do\n  case \"$f\" in\n"
                                   "    *bad.ex) echo 'lib/bad.ex'; exit 1;;\n  esac\ndone\nexit 0\n"))
          ctx (assoc (test-ctx root) :which-fn (fn [c] (when (= c "mix") (str fake-mix))))]
      (let [r1 (checks/run-checks ctx ["format"] {:root (str root) :changed ["lib/bad.ex"] :added {} :report ""})]
        (is (= 0 (:passed r1)))
        (is (= ["format:lib/bad.ex"] (mapv :id (:open r1)))))
      (let [r2 (checks/run-checks ctx ["format"] {:root (str root) :changed ["lib/a.ex"] :added {} :report ""})]
        (is (= 1 (:passed r2)))
        (is (empty? (:open r2)))))))

(deftest check-test-lint-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (let [bad-lines ["(ns foo-test)"
                     "(deftest no-assert-test"
                     "  (let [x 1] (+ x 2)))"
                     "(deftest bad-tricks-test"
                     "  (Thread/sleep 50)"
                     "  (is true))"
                     "it.only('focused', () => expect(1).toBe(1));"]
          good-lines ["(ns good-test)"
                      "(deftest real-test"
                      "  (is (= 3 (+ 1 2))))"]]
      (write-text! (fs/path root "test/foo_test.clj") (str/join "\n" bad-lines))
      (write-text! (fs/path root "test/good_test.clj") (str/join "\n" good-lines))
      (let [ctx (test-ctx root)
            to-added (fn [ls] (vec (map-indexed (fn [i t] {:line (inc i) :text t}) ls)))
            r1 (checks/run-checks ctx ["test-lint"]
                                  {:root (str root)
                                   :changed ["test/foo_test.clj"]
                                   :added {"test/foo_test.clj" (to-added bad-lines)}
                                   :report ""})
            ids (set (map :id (:open r1)))]
        (is (= 0 (:passed r1)))
        (is (contains? ids "test-lint:no-assert:test/foo_test.clj:2"))
        (is (contains? ids "test-lint:sleep:test/foo_test.clj:5"))
        (is (contains? ids "test-lint:always-true:test/foo_test.clj:6"))
        (is (contains? ids "test-lint:skip:test/foo_test.clj:7")))
      (let [ctx (test-ctx root)
            to-added (fn [ls] (vec (map-indexed (fn [i t] {:line (inc i) :text t}) ls)))
            r2 (checks/run-checks ctx ["test-lint"]
                                  {:root (str root)
                                   :changed ["test/good_test.clj"]
                                   :added {"test/good_test.clj" (to-added good-lines)}
                                   :report ""})]
        (is (= 1 (:passed r2)))
        (is (empty? (:open r2)))))))

(deftest check-prose-fires-and-ignores-code-and-quotes
  (fs/with-temp-dir [root {}]
    (let [bad-lines ["Let us delve into this topic—it is not just fast, but also clean—and more—yes."
                     "- **Speed**: runs fast"
                     "- **Safety**: checks input"
                     "- **Clarity**: easy to read"
                     "In conclusion, it works."]
          good-lines ["```"
                      "delve into not just x but y — — —"
                      "In conclusion, inside code."
                      "```"
                      "> delve into a quoted tapestry"
                      "Plain direct sentences explain the change clearly."]]
      (write-text! (fs/path root "docs/bad.md") (str/join "\n" bad-lines))
      (write-text! (fs/path root "docs/good.md") (str/join "\n" good-lines))
      (let [ctx (test-ctx root)
            to-added (fn [ls] (vec (map-indexed (fn [i t] {:line (inc i) :text t}) ls)))
            r1 (checks/run-checks ctx ["prose"]
                                  {:root (str root)
                                   :changed ["docs/bad.md"]
                                   :added {"docs/bad.md" (to-added bad-lines)}
                                   :report ""})
            ids (set (map :id (:open r1)))]
        (is (= 0 (:passed r1)))
        (is (contains? ids "prose:ai-word:docs/bad.md:1"))
        (is (contains? ids "prose:not-just:docs/bad.md:1"))
        (is (contains? ids "prose:dash-density:docs/bad.md"))
        (is (contains? ids "prose:bold-bullets:docs/bad.md:2"))
        (is (contains? ids "prose:summary-closer:docs/bad.md:5")))
      (let [ctx (test-ctx root)
            to-added (fn [ls] (vec (map-indexed (fn [i t] {:line (inc i) :text t}) ls)))
            r2 (checks/run-checks ctx ["prose"]
                                  {:root (str root)
                                   :changed ["docs/good.md"]
                                   :added {"docs/good.md" (to-added good-lines)}
                                   :report ""})]
        (is (= 1 (:passed r2)))
        (is (empty? (:open r2)))))))

(deftest check-blender-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "scripts/ok.py") "import bpy\nprint('ok')\n")
    (write-text! (fs/path root "scripts/broken.py") "import bpy\nraise RuntimeError('boom')\n")
    (write-text! (fs/path root "scripts/plain.py") "print('no bpy')\n")
    (let [fake-blender (make-exe! (fs/path root "bin/blender")
                                  (str "#!/bin/sh\nfor a in \"$@\"; do\n  case \"$a\" in\n"
                                       "    *broken.py) echo 'RuntimeError: boom' >&2; exit 1;;\n"
                                       "  esac\ndone\nexit 0\n"))
          ctx (assoc (test-ctx root) :which-fn (fn [c] (when (= c "blender") (str fake-blender))))]
      (let [r1 (checks/run-checks ctx ["blender"] {:root (str root) :changed ["scripts/broken.py"] :added {} :report ""})]
        (is (= 0 (:passed r1)))
        (is (= ["blender:scripts/broken.py"] (mapv :id (:open r1)))))
      (let [r2 (checks/run-checks ctx ["blender"] {:root (str root) :changed ["scripts/ok.py" "scripts/plain.py"] :added {} :report ""})]
        (is (= 1 (:passed r2)))
        (is (empty? (:open r2)))))))

(deftest check-meta-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (let [guid-a "0123456789abcdef0123456789abcdef"
          guid-b "fedcba9876543210fedcba9876543210"]
      (write-text! (fs/path root "Assets/hero.png") "png")
      (write-text! (fs/path root "Assets/hero.png.meta") (str "fileFormatVersion: 2\nguid: " guid-a "\n"))
      (testing "silent on valid asset + unique meta"
        (let [r (checks/run-checks (test-ctx root) ["meta"]
                                   {:root (str root) :changed ["Assets/hero.png" "Assets/hero.png.meta"] :added {} :report ""})]
          (is (= 1 (:passed r)))
          (is (empty? (:open r)))))
      (testing "fires on missing .meta, orphan .meta, and duplicate guid"
        (write-text! (fs/path root "Assets/no-meta.png") "png")
        (write-text! (fs/path root "Assets/ghost.png.meta") (str "fileFormatVersion: 2\nguid: " guid-b "\n"))
        (write-text! (fs/path root "Assets/dup.png") "png")
        (write-text! (fs/path root "Assets/dup.png.meta") (str "fileFormatVersion: 2\nguid: " guid-a "\n"))
        (let [r (checks/run-checks (test-ctx root) ["meta"]
                                   {:root (str root)
                                    :changed ["Assets/no-meta.png" "Assets/dup.png" "Assets/dup.png.meta"]
                                    :added {} :report ""})
              ids (set (map :id (:open r)))]
          (is (= 0 (:passed r)))
          (is (contains? ids "meta:missing:Assets/no-meta.png"))
          (is (contains? ids "meta:orphan:Assets/ghost.png.meta"))
          (is (contains? ids (str "meta:dup-guid:" guid-a))))))))

(deftest check-cites-fires-on-404-410-unknown-host-and-stays-silent-otherwise
  (fs/with-temp-dir [root {}]
    (let [responses {"https://ok.example/paper" {:status 200}
                     "https://blocked.example/paper" {:status 403}
                     "https://doi.org/10.1000/dead" {:status 404}
                     "https://arxiv.org/abs/2602.12670" {:status 200}
                     "https://gone.example/old" {:status 410}
                     "https://nx.invalid/x" {:unknown-host true}}
          ctx (assoc (test-ctx root) :http-fn #(get responses % {:status 200}))]
      (testing "silent on 200 and 403"
        (let [r (checks/run-checks ctx ["cites"]
                                   {:root (str root) :changed [] :added {}
                                    :report "See https://ok.example/paper, https://blocked.example/paper and arXiv:2602.12670."})]
          (is (= 1 (:passed r)))
          (is (empty? (:open r)))))
      (testing "fires on 404, 410, and unknown host"
        (let [r (checks/run-checks ctx ["cites"]
                                   {:root (str root) :changed [] :added {}
                                    :report "Refs: doi:10.1000/dead, https://gone.example/old, https://nx.invalid/x"})]
          (is (= 0 (:passed r)))
          (is (= 3 (count (:open r)))))))))

(deftest check-render-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "docs/good.pdf") "%PDF-1.4")
    (write-text! (fs/path root "docs/empty.pdf") "corrupt")
    (write-text! (fs/path root "docs/slide.pptx") "pptx")
    (let [fake-pdftotext (make-exe! (fs/path root "bin/pdftotext")
                                    "#!/bin/sh\ncase \"$1\" in\n  *empty.pdf) exit 1;;\n  *) printf 'Page 1\\f'; exit 0;;\nesac\n")
          fake-soffice (make-exe! (fs/path root "bin/soffice")
                                  (str "#!/bin/sh\noutdir=''\nwhile [ $# -gt 0 ]; do\n"
                                       "  if [ \"$1\" = '--outdir' ]; then outdir=\"$2\"; shift 2; "
                                       "else shift; fi\ndone\n"
                                       "printf '%%PDF' > \"$outdir/slide.pdf\"\nexit 0\n"))
          ctx (assoc (test-ctx root) :which-fn (fn [c]
                                                 (case c
                                                   "pdftotext" (str fake-pdftotext)
                                                   "soffice" (str fake-soffice)
                                                   nil)))]
      (let [r1 (checks/run-checks ctx ["render"] {:root (str root) :changed ["docs/empty.pdf"] :added {} :report ""})]
        (is (= 0 (:passed r1)))
        (is (= ["render:docs/empty.pdf"] (mapv :id (:open r1)))))
      (let [r2 (checks/run-checks ctx ["render"] {:root (str root) :changed ["docs/good.pdf" "docs/slide.pptx"] :added {} :report ""})]
        (is (= 1 (:passed r2)))
        (is (empty? (:open r2)))))))

(deftest check-contract-errors-and-timeout-are-not-run
  (fs/with-temp-dir [root {}]
    (with-redefs [checks/registry {"boom" (fn [_] (throw (RuntimeException. "kaboom")))
                                   "slow" (fn [_] (Thread/sleep 2000) [])}]
      (let [ctx (assoc (test-ctx root) :kit-check-seconds 0.05)
            r (checks/run-checks ctx ["boom" "slow"] {:root (str root) :changed [] :added {} :report ""})]
        (is (= 0 (:passed r)))
        (is (= 2 (:total r)))
        (is (= #{"boom" "slow"} (set (map :check (:not-run r)))))))))

(deftest diff-base-isolates-child-changes-from-preexisting-work
  (fs/with-temp-dir [root {}]
    (init-git-repo! root)
    (write-text! (fs/path root "tracked.txt") "base\n")
    (bp/shell {:dir (str root) :out :discard :err :discard} "git" "add" "tracked.txt")
    (bp/shell {:dir (str root) :out :discard :err :discard} "git" "commit" "-m" "init")
    ;; Pre-existing dirty edit and pre-existing untracked file before spawn
    (write-text! (fs/path root "tracked.txt") "base\npreexisting dirty\n")
    (write-text! (fs/path root "old-untracked.txt") "already here\n")
    (let [ctx (test-ctx root)
          base (kit/capture-diff-base ctx (str root))]
      (is (some? (get base "commit")))
      (is (contains? (get base "untracked") "old-untracked.txt"))
      ;; No child changes yet
      (let [empty-diff (kit/diff-changes ctx (str root) base)]
        (is (empty? (:changed empty-diff))))
      ;; Child edits tracked.txt and adds new.txt
      (write-text! (fs/path root "tracked.txt") "base\npreexisting dirty\nchild line\n")
      (write-text! (fs/path root "new.txt") "hello\nworld\n")
      (let [{:keys [changed added]} (kit/diff-changes ctx (str root) base)]
        (is (= ["new.txt" "tracked.txt"] changed))
        (is (= [{:line 3 :text "child line"}] (get added "tracked.txt")))
        (is (= [{:line 1 :text "hello"} {:line 2 :text "world"}] (get added "new.txt")))))))

(deftest sync-clones-only-chosen-folder-and-keeps-old-copy-on-failure
  (fs/with-temp-dir [root {}]
    (let [remote (fs/path root "remote-repo")
          bin (fs/create-dirs (fs/path root "bin"))
          data-home (fs/path root "data")]
      (init-git-repo! remote)
      (write-text! (fs/path remote "skills/wanted/SKILL.md") "# Wanted\n")
      (write-text! (fs/path remote "skills/other/SKILL.md") "# Other\n")
      (bp/shell {:dir (str remote) :out :discard :err :discard} "git" "add" ".")
      (bp/shell {:dir (str remote) :out :discard :err :discard} "git" "commit" "-m" "seed")
      (write-text! (fs/path root "agents/kits.json")
                   (json/generate-string {"demo" {"brief" "Non-interactive."
                                                  "skills" ["acme/pack/skills/wanted"]
                                                  "checks" []}}))
      (let [ctx (assoc (test-ctx root)
                       :bin-dir (str bin)
                       :env (assoc (:env (test-ctx root)) "XDG_DATA_HOME" (str data-home))
                       :repo-url-fn (fn [_ _] (str "file://" (fs/canonicalize remote))))]
        (is (= 0 (kit/run-cli ["sync"] ctx)))
        (is (fs/regular-file? (fs/path data-home "agent-kits/acme/pack/skills/wanted/SKILL.md")))
        (is (not (fs/exists? (fs/path data-home "agent-kits/acme/pack/skills/other/SKILL.md"))))
        ;; Now point to a failing URL and ensure the old copy stays intact
        (let [bad-ctx (assoc ctx :repo-url-fn (fn [_ _] (str "file://" (fs/path root "missing-repo"))))]
          (is (= 1 (kit/run-cli ["sync"] bad-ctx)))
          (is (fs/regular-file? (fs/path data-home "agent-kits/acme/pack/skills/wanted/SKILL.md"))))))))

(deftest list-and-check-cli-commands
  (fs/with-temp-dir [root {}]
    (init-git-repo! root)
    (write-text! (fs/path root "doc.md") "Clean start.\n")
    (bp/shell {:dir (str root) :out :discard :err :discard} "git" "add" ".")
    (bp/shell {:dir (str root) :out :discard :err :discard} "git" "commit" "-m" "init")
    (write-text! (fs/path root "doc.md") "Clean start.\nLet us delve into this.\n")
    (let [bin (fs/create-dirs (fs/path root "bin"))
          _ (write-text! (fs/path root "agents/kits.json")
                         (json/generate-string {"writer" {"brief" "Non-interactive."
                                                          "skills" ["own/debunk"]
                                                          "checks" ["prose"]}}))
          ctx (assoc (test-ctx root) :bin-dir (str bin))
          list-out (with-out-str (is (= 0 (kit/run-cli ["list"] ctx))))
          check-out (atom nil)]
      (is (str/includes? list-out "writer"))
      (is (str/includes? list-out "prose"))
      (let [code (with-out-str-code #(kit/run-cli ["check" "writer"] ctx) check-out)]
        (is (= 1 code))
        (is (str/includes? @check-out "prose:ai-word:doc.md:2"))))))

(defn- with-out-str-code [f out-atom]
  (let [w (java.io.StringWriter.)
        code (binding [*out* w] (f))]
    (reset! out-atom (str w))
    code))

(defn- test-ctx [root]
  (ask/context {"PATH" (System/getenv "PATH")
                "HOME" (str (fs/create-dirs (fs/path root "home")))
                "XDG_STATE_HOME" (str (fs/path root "state"))
                "XDG_DATA_HOME" (str (fs/path root "data"))
                "TMPDIR" (str (fs/create-dirs (fs/path root "tmp")))}
    {:cwd (str root)}))

(defn- init-git-repo! [dir]
  (fs/create-dirs dir)
  (bp/shell {:dir (str dir) :out :discard :err :discard} "git" "init" "-q")
  (bp/shell {:dir (str dir) :out :discard :err :discard} "git" "config" "user.email" "test@example.com")
  (bp/shell {:dir (str dir) :out :discard :err :discard} "git" "config" "user.name" "Test"))

(defn- write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content :encoding "UTF-8"))

(defn- make-exe! [path content]
  (write-text! path content)
  (fs/set-posix-file-permissions path "rwx------")
  path)

(deftest gate-report-never-loses-the-report
  (let [res (kit/gate-report! {:env {"ASK_KIT" "debunk"} :bin-dir "/nonexistent/bin"} "r" "done" nil)]
    (is (str/starts-with? (:kit-line res) "KIT debunk not run: "))
    (is (nil? (:bounce res)))))
