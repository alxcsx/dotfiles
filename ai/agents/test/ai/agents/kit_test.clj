(ns ai.agents.kit-test
  "Verify kit CLI checks, gates, design/proof/mutate commands and launch state."
  (:require [ai.agents.ask :as ask]
            [ai.agents.kit :as kit]
            [ai.agents.kit.checks :as checks]
            [ai.agents.kit.design :as design]
            [ai.agents.kit.diff :as diff]
            [ai.agents.kit.mutate :as mutate]
            [ai.agents.kit.proof :as proof]
            [ai.agents.kit.refs.common :as common]
            [ai.agents.kit.support :as support]
            [ai.agents.proc :as proc]
            [ai.agents.sandbox :as sandbox]
            [ai.agents.spec :as spec]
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
        (is (empty? (:open r2)))))
    (write-text! (fs/path root "src/bad.clj") "(def  a 1)\n")
    (let [cljfmt (make-exe! (fs/path root "bin/cljfmt") "#!/bin/sh\necho \"$2 has incorrect formatting\"; exit 1\n")
          args {:root (str root) :changed ["src/bad.clj"] :added {} :report ""}
          with (fn [bin] (checks/run-checks (assoc (test-ctx root) :which-fn (constantly bin)) ["format"] args))]
      (is (= ["format:src/bad.clj"] (mapv :id (:open (with (str cljfmt))))))
      (is (= 0 (:passed (with nil))) "a missing tool never counts as passed"))))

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
      ;; No child changes yet, including after the child stages the pre-existing file
      (bp/shell {:dir (str root) :out :discard :err :discard} "git" "add" "old-untracked.txt")
      (let [empty-diff (kit/diff-changes ctx (str root) base)]
        (is (empty? (:changed empty-diff)))
        (is (empty? (:added empty-diff))))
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
      (write-text! (fs/path root "config/kits.json")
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
          _ (write-text! (fs/path root "config/kits.json")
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
        (is (str/includes? @check-out "prose:ai-word:doc.md:2")))
      (is (= 0 (kit/check-cli ctx [])) "no kits is a clean no-op")
      (let [env-out (atom nil)
            env-code (with-out-str-code #(kit/check-cli (assoc-in ctx [:env "ASK_KIT"] "writer") []) env-out)]
        (is (= 1 env-code) "falls back to ASK_KIT when no kit is given")
        (is (str/includes? @env-out "prose:ai-word:doc.md:2"))))))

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

;; ---------------------------------------------------------------------------
;; part 2: tells, design, proof, mutate

(deftest check-tells-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (let [lines ["<div class=\"grid rounded-xl shadow-lg\">"
                 "<p>01</p>"
                 "<h1>Build <span class=\"text-purple-500\">faster</span></h1>"
                 "<p class=\"uppercase tracking-widest\">Features</p>"
                 "<span class=\"icon\">🚀</span>"
                 "background: linear-gradient(90deg, #6366f1, #a855f7);"
                 "background-clip: text;"
                 "font-family: Inter, sans-serif;"
                 "backdrop-filter: blur(12px);"
                 ".card:hover { transform: scale(1.05); }"]
          added {"index.html" (vec (map-indexed (fn [i l] {:line (inc i) :text l}) lines))}
          r (checks/run-checks (test-ctx root) ["tells"]
                               {:root (str root) :changed ["index.html"] :added added :report ""})
          kinds (mapv #(nth (str/split (:id %) #":") 1) (:open r))]
      (is (= 0 (:passed r)))
      (is (= ["rounded-card-grid" "number-markers" "accented-headline" "eyebrow" "emoji-icon"
              "purple-gradient" "gradient-text" "stock-font" "backdrop-blur" "hover-scale"]
             kinds)
          "structure first, then colour, font and effects")
      (is (every? #(re-find #"^(structure|colour|font|effect): " (:message %)) (:open r)))
      (is (= "tells:rounded-card-grid:index.html:1" (:id (first (:open r)))))
      (testing "silent on clean markup and non-UI files"
        (let [clean {"index.html" [{:line 1 :text "<main class=\"layout\"><h1>Inventory</h1><p>Rows sorted by quantity.</p></main>"}]
                     "src/app.clj" [{:line 1 :text "(def x \"font-family: Inter; background: linear-gradient(#a855f7, #6366f1)\")"}]}]
          (is (empty? (:open (checks/run-checks (test-ctx root) ["tells"]
                                                {:root (str root) :changed ["index.html" "src/app.clj"]
                                                 :added clean :report ""}))))))
      (testing "silent on look-alikes seen in real projects"
        (let [css [".a { border-radius: 4px; }"
                   ".b { box-shadow: 0 1px 2px #000; }"
                   ".c { border-radius: 4px; box-shadow: inset 0 -2px red; }"
                   ".d{letter-spacing:.1em}.e{text-transform:uppercase}"
                   ".f:hover { color: red; }"
                   ".g { transform: scale(0.7); }"
                   "const s = node.getWorldScale(v);"
                   "<button aria-label=\"Close\">✕</button>"
                   "<link href=\"https://fonts.googleapis.com/css2?family=Archivo:wght@400&family=IBM+Plex+Mono\">"]
              added (vec (map-indexed (fn [i l] {:line (inc i) :text l}) css))]
          (is (empty? (:open (checks/run-checks (test-ctx root) ["tells"]
                                                {:root (str root) :changed ["index.html" "vendor/x.css"]
                                                 :added {"index.html" added
                                                         "vendor/x.css" [{:line 1 :text "backdrop-filter: blur(2px);"}]}
                                                 :report ""}))))))
      (testing "multi-line CSS rules are reported at the offending line"
        (let [css ["<style>"
                   ".card {"
                   "  border-radius: 16px;"
                   "  box-shadow: 0 8px 24px #000;"
                   "  text-transform: uppercase;"
                   "  letter-spacing: 0.2em;"
                   "}"
                   "</style>"]
              r2 (checks/run-checks (test-ctx root) ["tells"]
                                    {:root (str root) :changed ["styles/site.css"]
                                     :added {"styles/site.css" (vec (map-indexed (fn [i l] {:line (inc i) :text l}) css))}
                                     :report ""})]
          (is (= #{"tells:rounded-card-grid:styles/site.css:4"
                   "tells:eyebrow:styles/site.css:6"}
                 (set (map :id (:open r2))))))))))

(deftest check-tells-covers-phoenix-views
  (fs/with-temp-dir [root {}]
    (let [card [{:line 1 :text "<div class=\"rounded-xl shadow-lg\">"}]
          open-files (fn [files]
                       (->> (checks/run-checks (test-ctx root) ["tells"]
                                               {:root (str root) :changed files
                                                :added (zipmap files (repeat card)) :report ""})
                            :open
                            (map #(nth (str/split (:id %) #":") 2))
                            set))
          views ["lib/shop_web/controllers/page_html/home.html.heex"
                 "lib/shop_web/templates/page/index.html.eex"
                 "lib/shop_web/components/core_components.ex"
                 "lib/shop_web/live/cart/index.ex"
                 "lib/shop_web/controllers/page_html.ex"
                 "apps/shop_web/lib/shop_web/cart_live.ex"]]
      (is (= (set views) (open-files views)))
      (is (empty? (open-files ["lib/shop/cart.ex"
                               "lib/shop/components/part.ex"
                               "lib/shop_web/router.ex"
                               "lib/shop_web/controllers/page_controller.ex"
                               "test/shop_web/live/cart_live_test.exs"]))))))

(deftest design-draw-never-repeats-recent-values
  (let [first-values (into {} (for [[axis [choice & _]] common/axes] [(name axis) choice]))
        blocked (vec (repeat 6 {"values" first-values}))
        rng (java.util.Random. 42)]
    (dotimes [_ 50]
      (let [v (design/draw-values blocked rng)]
        (is (= (set (map first common/axes)) (set (keys v))))
        (doseq [[axis choices] common/axes]
          (is (not= (first choices) (get v axis))
              (str axis " excluded from the last 6 entries")))))
    (testing "only the last 6 entries are excluded"
      (let [second-values (into {} (for [[axis [_ second & _]] common/axes] [(name axis) second]))
            entries (vec (concat [{"values" first-values}]
                                 (repeat 6 {"values" second-values})))
            v (design/draw-values entries (fn [] 0))]
        (doseq [[axis choices] common/axes]
          (is (= (first choices) (get v axis))
              "the 7th-oldest value may come back")))))
  (fs/with-temp-dir [root {}]
    (let [ctx (test-ctx root)
          _ (with-out-str (design/draw! ctx))
          second-entry (with-out-str (design/draw! ctx))
          entries (common/read-log (:env ctx))]
      (is (= 2 (count entries)))
      (is (every? #(= "draw" (get % "kind")) entries))
      (is (= (set (map (fn [[axis _]] (name axis)) common/axes))
             (set (keys (get (first entries) "values")))))
      (is (str/includes? second-entry "DESIGN CONSTRAINTS"))
      (is (not= (get (first entries) "values") (get (second entries) "values"))
          "consecutive draws exclude each other"))))

(deftest design-shot-takes-desktop-and-phone-pngs
  (fs/with-temp-dir [root {}]
    (let [ctx (test-ctx root)
          _ (fs/write-bytes (fs/path root "index.html")
                            (.getBytes (str "<meta name=viewport content='width=device-width'>"
                                            "<style>body{background:#fff}@media(max-width:400px){body{background:#000}}</style>")
                                       "UTF-8"))
          result (with-out-str
                   (design/shot! ctx root {:before false :target "index.html"}))]
      (is (str/includes? result "desktop: "))
      (is (str/includes? result "phone: "))
      (is (str/includes? result "closest: none logged"))
      (let [entries (common/read-log (:env ctx))
            shot (first entries)]
        (is (= "shot" (get shot "kind")))
        (is (fs/regular-file? (get shot "desktop")))
        (is (fs/regular-file? (get shot "phone")))
        (is (every? #(= 255 %) (common/grayscale-grid ctx (get shot "desktop"))))
        (is (every? zero? (common/grayscale-grid ctx (get shot "phone")))
            "the page itself is laid out at phone width")))))

(deftest design-shot-captures-the-state-a-setup-script-makes
  (fs/with-temp-dir [root {}]
    (let [ctx (test-ctx root)
          _ (spit (str (fs/path root "index.html")) "<body style='background:#fff'></body>")
          _ (spit (str (fs/path root "open.js"))
                  "await new Promise(r => setTimeout(r, 10));\ndocument.body.style.background = '#000';")]
      (with-out-str (design/run-cli ctx (str root) ["shot" "--setup" "open.js" "index.html"]))
      (is (every? zero? (common/grayscale-grid ctx (get (first (common/read-log (:env ctx))) "desktop"))))
      (spit (str (fs/path root "bad.js")) "await Promise.reject(new Error('no button'));")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"page setup failed"
                            (design/run-cli ctx (str root) ["shot" "--setup" "bad.js" "index.html"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such setup script"
                            (design/run-cli ctx (str root) ["shot" "--setup" "nope.js" "index.html"]))))))

(defn- make-png!
  "Write a non-constant greyscale PNG with magick."
  [ctx path draw]
  (let [res (spec/run ctx ["magick" "-size" "64x64" "xc:white" "-fill" "black" "-draw" draw (str path)])]
    (when-not (zero? (:exit res))
      (throw (ex-info "magick failed" {:out (:out res) :err (:err res)})))
    (str path)))

(defn- design-project!
  "Git project with a modified UI file older than now."
  [root html]
  (init-git-repo! root)
  (write-text! (fs/path root "index.html") "<html><body>base</body></html>")
  (bp/shell {:dir (str root) :out :discard :err :discard} "git" "add" ".")
  (bp/shell {:dir (str root) :out :discard :err :discard} "git" "commit" "-m" "init")
  (write-text! (fs/path root "index.html") html)
  (fs/set-last-modified-time (fs/path root "index.html")
                             (java.time.Instant/ofEpochSecond (- (long (proc/now-seconds)) 30)))
  root)

(defn- add-log-shot!
  [ctx project desktop phone]
  (let [at (proc/now-seconds)
        entry {"at" at "kind" "shot" "id" (str "shot-" (System/nanoTime))
               "before" false "project" project "desktop" desktop "phone" phone}]
    (common/append! (:env ctx) entry)
    entry))

(defn- add-log-draw! [ctx project at]
  (common/append! (:env ctx) {"at" at "kind" "draw" "id" (str "draw-" (System/nanoTime))
                              "project" project
                              "values" {"layout" "asymmetric split" "type" "grotesk sans"
                                        "colour" "warm paper and ink" "density" "airy"
                                        "media" "iconographic"}}))

(deftest design-check-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (let [root (fs/real-path root) ; recorded paths are resolved; macOS /var is a symlink
          a-root (fs/create-dirs (fs/path root "a"))
          b-root (fs/create-dirs (fs/path root "b"))
          c-root (fs/create-dirs (fs/path root "c"))
          _ (design-project! a-root "<html><body>clean page</body></html>")
          _ (design-project! b-root "<html><body>clean page</body></html>")
          _ (design-project! c-root "<html><body>clean page</body></html>")
          ctx (test-ctx root)
          a-png (make-png! ctx (fs/path root "a.png") "rectangle 0,0 31,63")
          a-png2 (make-png! ctx (fs/path root "a2.png") "rectangle 0,0 31,63")
          b-png (make-png! ctx (fs/path root "b.png") "rectangle 0,0 63,15")
          before-png (make-png! ctx (fs/path root "before.png") "rectangle 0,0 63,15")
          diff-png (make-png! ctx (fs/path root "diff.png") "rectangle 20,20 44,44")]
      (testing "skips without UI file changes"
        (is (= {:skipped "no UI files changed"}
               (design/check-design ctx {:root (str a-root) :changed ["src/app.clj"]}))))
      (testing "new work needs a fresh shot newer than the last UI edit"
        (let [res (design/check-design ctx {:root (str a-root) :changed ["index.html"]})]
          (is (= ["design:shot"] (mapv :id res)))))
      (testing "new work needs a draw"
        (add-log-shot! ctx (str a-root) a-png a-png)
        (let [res (design/check-design ctx {:root (str a-root) :changed ["index.html"]})]
          (is (= ["design:draw"] (mapv :id res)))))
      (testing "passing design is added to the log once"
        (add-log-draw! ctx (str a-root) (- (proc/now-seconds) 5))
        (is (= [] (design/check-design ctx {:root (str a-root) :changed ["index.html"]})))
        (let [designs (filter #(= "design" (get % "kind")) (common/read-log (:env ctx)))]
          (is (= 1 (count designs)))
          (is (= a-png (get (first designs) "desktop"))))
        (is (= [] (design/check-design ctx {:root (str a-root) :changed ["index.html"]}))
            "re-checking the same shot stays silent")
        (is (= 1 (count (filter #(= "design" (get % "kind")) (common/read-log (:env ctx)))))))
      (testing "a later edit of the same page may look like its logged version"
        (add-log-shot! ctx (str a-root) a-png2 a-png2)
        (is (= [] (design/check-design ctx {:root (str a-root) :changed ["index.html"]}))))
      (testing "different project with the same look is over the likeness limit"
        (add-log-draw! ctx (str b-root) (- (proc/now-seconds) 5))
        (add-log-shot! ctx (str b-root) a-png2 a-png2)
        (let [res (design/check-design ctx {:root (str b-root) :changed ["index.html"]})]
          (is (= ["design:likeness"] (mapv :id res)))))
      (testing "a page with a different structure passes"
        (add-log-draw! ctx (str c-root) (- (proc/now-seconds) 5))
        (add-log-shot! ctx (str c-root) b-png b-png)
        (is (= [] (design/check-design ctx {:root (str c-root) :changed ["index.html"]}))))
      (testing "redesign needs fewer tells and a different before shot"
        (let [r-root (fs/create-dirs (fs/path root "r"))
              _ (design-project! r-root "<html><body>clean page</body></html>")
              at (proc/now-seconds)]
          (common/append! (:env ctx)
                          {"at" (- at 10) "kind" "shot" "id" "before-1" "before" true
                           "project" (str r-root) "desktop" before-png "phone" before-png
                           "tells" 1})
          (add-log-shot! ctx (str r-root) before-png before-png)
          (let [res (design/check-design ctx {:root (str r-root) :changed ["index.html"]})]
            (is (contains? (set (map :id res)) "design:before-likeness")))
          (write-text! (fs/path r-root "index.html")
                       "<style>.x{background:linear-gradient(90deg,#6366f1,#a855f7)}</style>")
          (fs/set-last-modified-time (fs/path r-root "index.html")
                                     (java.time.Instant/ofEpochSecond (- (long (proc/now-seconds)) 20)))
          (add-log-shot! ctx (str r-root) diff-png diff-png)
          (let [res (design/check-design ctx {:root (str r-root) :changed ["index.html"]})]
            (is (contains? (set (map :id res)) "design:tells")))
          (write-text! (fs/path r-root "index.html") "<html><body>clean page</body></html>")
          (fs/set-last-modified-time (fs/path r-root "index.html")
                                     (java.time.Instant/ofEpochSecond (- (long (proc/now-seconds)) 20)))
          (add-log-shot! ctx (str r-root) diff-png diff-png)
          (let [res (design/check-design ctx {:root (str r-root) :changed ["index.html"]})]
            (is (empty? res) (str res))))
        (testing "a page without tells may stay without them"
          (let [z-root (fs/create-dirs (fs/path root "z"))
                _ (design-project! z-root "<html><body>clean page</body></html>")]
            (common/append! (:env ctx)
                            {"at" (- (proc/now-seconds) 10) "kind" "shot" "id" "before-0" "before" true
                             "project" (str z-root) "desktop" before-png "phone" before-png
                             "tells" 0})
            (add-log-shot! ctx (str z-root) diff-png diff-png)
            (is (not-any? #{"design:tells"}
                          (map :id (design/check-design ctx {:root (str z-root) :changed ["index.html"]}))))))))))

(defn- commit-all! [root]
  (bp/shell {:dir (str root) :out :discard :err :discard} "git" "add" ".")
  (bp/shell {:dir (str root) :out :discard :err :discard} "git" "commit" "-m" "init"))

(deftest check-proof-fires-and-stays-silent
  (fs/with-temp-dir [root {}]
    (let [repo (fs/create-dirs (fs/path root "repo"))
          _ (init-git-repo! repo)
          _ (write-text! (fs/path repo "src/calc.clj") "(ns calc)\n(defn add [a b] (+ a b))\n")
          _ (commit-all! repo)]
      (write-text! (fs/path repo "src/calc.clj") "(ns calc)\n(defn add [a b] (+ a b 1))\n")
      (let [ctx (assoc (test-ctx root) :env (assoc (:env (test-ctx root)) "XDG_CACHE_HOME" (str (fs/path root "cache")))
                       :check-timeout 120)
            accept "test ! -d .git && bb -cp src -e '(require (quote calc)) (assert (= 6 (calc/add 2 3)))'"]
        (testing "passes when accept[] fails after restoring non-test files"
          (is (= [] (proof/check-proof (assoc ctx :proof-accept [accept])
                                       {:root (str repo) :changed ["src/calc.clj"]})))
          (is (empty? (fs/list-dir (fs/path root "cache" "agent-kits")))
              "the proof copy is removed"))
        (testing "fires when the tests still pass after restoring the base"
          (let [res (proof/check-proof
                     (assoc ctx :proof-accept
                            ["test ! -d .git && bb -cp src -e '(require (quote calc)) (assert (= 0 (* 0 (calc/add 2 3))))'"])
                     {:root (str repo) :changed ["src/calc.clj"]})]
            (is (= ["proof:tests"] (map :id res)))
            (is (str/includes? (:message (first res)) "prove nothing")))
          (is (= ["proof:tests"]
                 (map :id (:open (checks/run-checks
                                  (assoc ctx :proof-accept ["true"]) ["proof"]
                                  {:root (str repo) :changed ["src/calc.clj"] :added {} :report ""}))))
              "the runner reports it as open, not passed"))
        (testing "not run when accept[] fails in the copy"
          (let [res (proof/check-proof (assoc ctx :proof-accept ["exit 1"])
                                       {:root (str repo) :changed ["src/calc.clj"]})]
            (is (str/includes? (:skipped res) "does not pass"))))
        (testing "tests-only changes need a recorded mutate run of 60% or more"
          (let [args {:root (str repo) :changed ["test/calc_test.clj"]}]
            (is (str/includes? (:message (first (proof/check-proof ctx args))) "mutate"))
            (proof/record-mutation! ctx (str repo) "src/calc.clj" {:killed 3 :total 5 :survivors []})
            (is (= [] (proof/check-proof ctx args)))
            (is (seq (proof/check-proof (assoc-in ctx [:env "ASK_RUN_ID"] "other-run") args))
                "a run recorded by another child does not count")
            (proof/record-mutation! ctx (str repo) "src/calc.clj" {:killed 2 :total 5 :survivors []})
            (is (str/includes? (:message (first (proof/check-proof ctx args))) "2/5"))))))))

(deftest mutate-flips-tokens-and-leaves-the-tree-untouched
  (testing "token categories: operator, comparison, boolean, boundary, return"
    (let [clj (set (map #(str (:old %) "->" (:new %))
                        (mutate/candidates-in-line 1 "(defn f [x] (and (>= x 0) true))" "clj")))
          js (set (map #(str (:old %) "->" (:new %))
                       (mutate/candidates-in-line 1 "if (a === b && flag) return 1;" "js")))]
      (is (contains? clj "and->or"))
      (is (contains? clj ">=->>"))
      (is (contains? clj "0->1"))
      (is (contains? clj "true->false"))
      (is (contains? js "===->!=="))
      (is (contains? js "&&->||"))
      (is (contains? js "return->return null"))
      (is (contains? js "1->0"))))
  (testing "strings, docstrings, comments, arrows and generics are not mutated"
    (let [olds (fn [rel content] (map (juxt :line :old) (mutate/mutation-candidates rel content)))]
      (is (= [[4 "+"]] (olds "a.clj" "(defn f\n  \"one and 1\n  or true\"\n  [x] (+ 'x \\\" x)) ; and 1")))
      (is (= [[2 "<"]] (olds "a.ts" "const f = (a: Array<T>) => a; /* 1\n 1 */ a < b; i++ // 0")))
      (is (= [[3 "+"]] (olds "a.py" "\"\"\"doc 1\nTrue\"\"\"\na + b # 0")))))
  (testing "at most 20 mutants, spread over the file"
    (let [content (str/join "\n" (repeat 40 "(+ x 1)"))
          cands (mutate/mutation-candidates "src/x.clj" content)
          picked (mutate/spread cands 20)]
      (is (> (count cands) 20))
      (is (= 20 (count picked)))
      (is (= (first cands) (first picked)))
      (is (= (last cands) (last picked)))))
  (fs/with-temp-dir [root {}]
    (let [repo (fs/create-dirs (fs/path root "repo"))
          _ (init-git-repo! repo)
          source "(ns calc)\n(defn add [a b] (+ a b))\n"
          _ (write-text! (fs/path repo "src/calc.clj") source)
          _ (commit-all! repo)
          ctx (assoc (test-ctx root)
                     :cwd (str repo)
                     :env (assoc (:env (test-ctx root)) "XDG_CACHE_HOME" (str (fs/path root "cache")))
                     :mutate-timeout 60)
          src-file (fs/path repo "src/calc.clj")]
      (testing "killed mutant and recorded run"
        (let [res (mutate/run-mutate ctx "src/calc.clj" "grep -q '(+ a b)' src/calc.clj")]
          (is (= 0 (:exit res)))
          (is (= 1 (:killed res)))
          (is (= 1 (:total res)))
          (is (= source (slurp (str src-file))))
          (is (empty? (fs/list-dir (fs/path root "cache" "agent-kits")))
              "the mutation copy is removed")
          (let [recorded (proof/mutation-run ctx (str repo) "src/calc.clj")]
            (is (= 1 (get recorded "killed")))
            (is (= 1 (get recorded "total"))))))
      (testing "a quoted argument after -- reaches the shell as one word"
        (let [out (with-out-str
                    (is (= 0 (mutate/run-cli ctx ["src/calc.clj" "--" "bash" "-c" "grep -q '(+ a b)' src/calc.clj"]))))]
          (is (str/includes? out "killed 1/1"))))
      (testing "survivors are printed as file:line and the real tree stays untouched"
        (let [out (java.io.StringWriter.)
              res (binding [*out* out]
                    (mutate/run-mutate ctx "src/calc.clj" "true"))]
          (is (= 0 (:killed res)))
          (is (= 1 (:total res)))
          (is (str/includes? (str out) "src/calc.clj:2: + -> -"))
          (is (= source (slurp (str src-file))))
          (is (empty? (fs/list-dir (fs/path root "cache" "agent-kits")))))))))

(deftest design-polarity-and-launch-additions
  (fs/with-temp-dir [root {}]
    (let [ctx (test-ctx root)
          a (make-png! ctx (fs/path root "a.png") "rectangle 0,0 31,63")
          b (str (fs/path root "inv.png"))
          _ (spec/run ctx ["magick" "-size" "64x64" "xc:black" "-fill" "white"
                           "-draw" "rectangle 0,0 31,63" b])
          ga (common/grayscale-grid ctx a)
          gb (common/grayscale-grid ctx b)]
      (is (< (common/correlation ga gb) -0.99))
      (is (> (common/similarity ctx a b) 0.99)
          "either polarity counts as looking alike"))
    (let [ctx (test-ctx root)
          dir (common/directory (:env ctx))]
      (is (not (fs/exists? dir)))
      (let [add (kit/launch-additions ctx "claude"
                                      {:kits ["ui"] :paths ["/skills/unalike"]
                                       :briefs [["ui" "Use unalike."]]
                                       :design? true})]
        (is (fs/directory? dir) "spawn creates the shared design log directory for the ui kit")
        (is (= {"ASK_KIT" "ui"} (:env add)))
        (is (nil? (:argv add)))
        (is (str/includes? (:task add) "Kit (ui):\nUse unalike."))
        (is (str/includes? (:task add) "- /skills/unalike/SKILL.md")))
      (is (some #(= dir (str %)) (sandbox/writable-paths (:env ctx)))
          "the sandbox may write to the shared design log"))))

(deftest kit-version-hashes-kit-content-and-skill-files
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          skill (fs/path root "skills" "demo")
          _ (write-text! (fs/path skill "SKILL.md") "# Demo v1\n")
          _ (write-text! (fs/path root "config/kits.json")
                         (json/generate-string
                          {"demo" {"brief" "Brief" "skills" ["own/demo"] "checks" ["refs"]}
                           "missing" {"brief" "B" "skills" ["acme/pack/nope"] "checks" []}}))
          ctx (assoc (test-ctx root) :bin-dir (str bin))
          v1 (kit/kit-version ctx "demo")]
      (is (re-matches #"[0-9a-f]{12}" v1))
      (is (= v1 (kit/kit-version ctx "demo")))
      (is (re-matches #"[0-9a-f]{12}" (kit/kit-version ctx "missing"))
          "a missing skill is part of the hash and does not crash")
      (write-text! (fs/path skill "SKILL.md") "# Demo v2\n")
      (is (not= v1 (kit/kit-version ctx "demo")) "bytes of skill files are hashed")
      (let [v2 (kit/kit-version ctx "demo")]
        (write-text! (fs/path skill "extra.md") "more\n")
        (is (not= v2 (kit/kit-version ctx "demo")) "new files in the skill folder change the hash"))
      (is (= {"demo" (kit/kit-version ctx "demo")
              "missing" (kit/kit-version ctx "missing")}
             (kit/kit-versions ctx ["demo" "missing"]))))))

(deftest bounce-state-reads-plain-broken-and-json
  (fs/with-temp-dir [root {}]
    (let [env {"TMPDIR" (str root)}
          rid "run-bounce-0123456789"
          path (kit/bounce-path env rid)]
      (is (= {:count 0 :first nil :bounced []} (kit/bounce-state env rid)))
      (spit path "2")
      (is (= 2 (kit/bounce-count env rid)))
      (is (= {:count 2 :first nil :bounced []} (kit/bounce-state env rid)))
      (spit path "{not json")
      (is (= 0 (kit/bounce-count env rid)) "a broken file does not crash")
      (spit path (json/generate-string {"count" 1 "first" [1 2] "bounced" ["refs:a"]}))
      (is (= {:count 1 :first [1 2] :bounced ["refs:a"]} (kit/bounce-state env rid)))
      (spit path (json/generate-string {"count" "x" "first" ["a"] "bounced" "no"}))
      (is (= {:count 0 :first nil :bounced []} (kit/bounce-state env rid)))
      (doseq [first [[0 2] [1 0]]]
        (spit path (json/generate-string {"count" 0 "first" first "bounced" []}))
        (is (= first (:first (kit/bounce-state env rid)))))
      (doseq [first [[-1 2] [1 "x"] [1 2 3]]]
        (spit path (json/generate-string {"count" 0 "first" first "bounced" []}))
        (is (nil? (:first (kit/bounce-state env rid)))))
      (is (= 1 (kit/increment-bounce! env rid)))
      (is (= {"count" 1 "first" nil "bounced" []}
             (json/parse-string (slurp path)))))))

(deftest first-stop-tokens-survive-later-bounces
  (fs/with-temp-dir [root {}]
    (let [env {"ASK_KIT" "debunk" "ASK_WORKSPACE" (str root) "TMPDIR" (str (fs/create-dirs (fs/path root "tmp")))}
          rid "first-tokens-run-0123456789"
          gate (fn [input text]
                 (kit/gate-report! {:env (assoc env "ASK_TOKENS" (str "{\"input\":" input "}"))} rid text nil))]
      (with-redefs [kit/evaluate-report (fn [_ _ report]
                                          (let [open (if (= "clean" report) [] [{:id "refs:a:1" :where "a:1" :message "no"}])]
                                            {:kits ["debunk"] :open open :passed (- 1 (count open)) :total 1}))]
        (is (some? (:bounce (gate 100 "dirty"))))
        (is (some? (:bounce (gate 700 "dirty"))))
        (let [final (gate 1200 "dirty")]
          (is (nil? (:bounce final)) "the bounce limit is enforced")
          (is (str/starts-with? (:kit-line final) "KIT debunk")))
        (is (= {"input" 100} (:first-tokens (kit/bounce-state env rid))))
        (is (= {"input" 100} (get-in (gate 900 "clean") [:kit-result :first_tokens])))))))

(deftest launches-tell-the-child-where-its-kit-skills-are
  (fs/with-temp-dir [root {}]
    (let [skill (fs/path root "skills" "debunk")]
      (write-text! (fs/path skill "SKILL.md") "---\nname: \"debunking\"\n---\nbody\n")
      (write-text! (fs/path root "config" "kits.json")
                   (json/generate-string {"debunk" {"skills" ["own/debunk" "own/missing"]}}))
      (let [ctx {:bin-dir (str (fs/create-dirs (fs/path root "bin"))) :env {"HOME" (str root)}}
            env (:env (kit/launch-additions ctx "claude" (kit/resolve-kit-bundle ctx ["debunk"])))]
        (is (= {"own/debunk" {"dir" (str skill) "name" "debunking"}}
               (json/parse-string (get env "ASK_KIT_SKILLS"))))
        (is (= {"own/debunk" (count (slurp (str (fs/path skill "SKILL.md"))))}
               (into {} (kit/skill-sizes ctx ["debunk"]))))))))

(deftest diff-paths-with-spaces-lose-gits-trailing-tab
  (is (= ["a dir/x.clj" "old name.clj"]
         (:changed (#'diff/parse-unified-diff
                    (str "--- a/a dir/x.clj\t\n+++ b/a dir/x.clj\t\n@@ -0,0 +1 @@\n+x\n"
                         "--- a/old name.clj\t\n+++ /dev/null\n"))))))

(deftest bb-files-count-as-clojure-in-definitions
  (is (= ["f"] (map :sym (support/definitions "bb" [{:line 1 :text "(defn f [])"}])))))

(deftest bb-files-are-compiled-and-format-checked
  (fs/with-temp-dir [root {}]
    (write-text! (fs/path root "a.bb") "(ns a)\n")
    (let [calls (atom [])
          ctx (assoc (test-ctx root) :which-fn identity)]
      (with-redefs [support/run (fn [_ argv _] (swap! calls conj (vec argv)) {:exit 0 :out ""})]
        (checks/run-checks ctx ["compile" "format"] {:root (str root) :changed ["a.bb"] :added {} :report ""}))
      (is (= #{"clj-kondo" "cljfmt"} (set (map first @calls))))
      (is (every? #(= "a.bb" (last %)) @calls)))
    (is (mutate/clojure-ext? "BB"))))
