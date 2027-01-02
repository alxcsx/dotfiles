(ns dot.runner
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.catalog :as catalog]
            [clojure.test :as t])
  (:import (java.util.concurrent Callable Executors)))

(declare committed-files run-here run-parallel run-process with-timing print-slow
         glob-pattern git base-candidates lines test-roots suite-mappings run-command)

(defn -main [& args]
  (let [exit (run-command (vec args))]
    (when-not (zero? exit) (System/exit exit))))

(defn changed-files
  "Repo-relative files changed since the merge base with the base ref, plus uncommitted and untracked ones.
  Base falls back through @{u}, origin/main, HEAD~1, then HEAD's own commit."
  []
  (into (committed-files)
        (mapcat lines)
        [(git "diff" "--name-only" "--no-renames" "HEAD")
         (git "ls-files" "--others" "--exclude-standard")]))

(defn- committed-files []
  (if-let [base (first (filter #(git "rev-parse" "--verify" "--quiet" %) base-candidates))]
    (if (git "merge-base" base "HEAD")
      (lines (git "diff" "--name-only" "--no-renames" (str base "...HEAD")))
      [])
    (lines (git "show" "--pretty=" "--name-only" "HEAD"))))

(defn all-suites []
  (mapv first (suite-mappings)))

(defn changed-suites [files]
  (into []
        (keep (fn [[suite globs]]
                (when (some #(some (partial re-matches (glob-pattern %)) files) globs)
                  suite)))
        (suite-mappings)))

(defn run-suites
  "One suite runs here. Several run side by side, each in its own bb process, because suites
  replace shared functions with with-redefs, which every thread would see."
  [suites]
  (case (count suites)
    0 (do (println "run: no suite covers the changed files") 0)
    1 (run-here (first suites))
    (run-parallel suites)))

(defn- run-here [suite]
  (try
    (doseq [root (test-roots)
            dir [(fs/path (fs/parent (fs/absolutize root)) "src") root]
            :when (fs/directory? dir)]
      (cp/add-classpath (str (fs/absolutize dir))))
    (require suite)
    (let [{:keys [fail error]} (with-timing #(t/run-tests suite))]
      (if (pos? (+ fail error)) 1 0))
    (catch Exception e
      (println (str "run: " (ex-message e)))
      1)))

(defn- run-parallel
  "Print one line per passing suite and the whole output of a failing one, then the combined totals."
  [suites]
  (let [pool (Executors/newFixedThreadPool (.availableProcessors (Runtime/getRuntime)))
        printing (Object.)
        run (fn [suite]
              (let [{:keys [exit out seconds] :as result} (run-process suite)]
                (locking printing
                  (println (format "%s %s %.1fs" (if (zero? exit) "ok  " "FAIL") suite seconds))
                  (when-not (zero? exit) (println out))
                  (flush))
                result))]
    (try
      (let [results (mapv deref (mapv (fn [suite] (.submit pool ^Callable (fn [] (run suite)))) suites))
            failed (remove (comp zero? :exit) results)
            sum (fn [pattern] (apply + (map #(parse-long (or (second (re-find pattern (:out %))) "0")) results)))]
        (print-slow (mapcat (fn [{:keys [out]}]
                              (map (fn [[_ seconds test]] [(parse-double seconds) test])
                                   (re-seq #"(?m)^slow: ([\d.]+)s (\S+)$" out)))
                            results))
        (println (format "\nRan %d tests containing %d assertions in %d suites.\n%d failures, %d errors."
                         (sum #"(?m)^Ran (\d+) tests") (sum #"(?m)^Ran \d+ tests containing (\d+)") (count suites)
                         (sum #"(?m)^(\d+) failures,") (sum #"(?m)^\d+ failures, (\d+) errors")))
        (when (seq failed)
          (println (str "run: failed: " (str/join " " (map :suite failed)))))
        (if (seq failed) 1 0))
      (finally (.shutdownNow pool)))))

(defn- run-process [suite]
  (let [started (System/nanoTime)
        {:keys [exit out]} @(proc/process {:cmd ["bb" "--classpath" (cp/get-classpath) "-m" "dot.runner" (str suite)]
                                           :in "" :out :string :err :out})]
    {:suite suite :exit exit :out out :seconds (/ (- (System/nanoTime) started) 1e9)}))

(defn- with-timing
  "Call RUN and print the tests that took a second or more, slowest first."
  [run]
  (let [started (atom nil)
        times (atom [])
        report t/report]
    (binding [t/report (fn [{:keys [type] :as event}]
                         (when (= :begin-test-var type) (reset! started (System/nanoTime)))
                         (when (= :end-test-var type)
                           (swap! times conj [(/ (- (System/nanoTime) @started) 1e9) (str (symbol (:var event)))]))
                         (report event))]
      (let [result (run)]
        (print-slow @times)
        result))))

(defn- print-slow [times]
  (doseq [[seconds test] (take 10 (sort-by (comp - first) (filter #(>= (first %) 1.0) times)))]
    (println (format "slow: %.1fs %s" seconds test))))

(def ^:private extra-globs
  {'dot.runner-test ["test/dot/runner.clj" "bb.edn" "src/dot/catalog.clj"]
   'dot.catalog-test ["src/dot/**"]
   'dot.roots-test ["src/dot/**"]
   'dot.overrides-test ["src/dot/**" "overrides/**"]
   'dot.mod.arch-server-test ["arch/server/**" "extra/backup/**" "hosts/**" "src/dot/**" "lib/**"]
   'dot.readme-test ["README.md" "**/module.clj" "**/README.md"]
   'dot.dot-test ["dotsh" "src/dot/**" "lib/**" "hosts/**" "**/module.clj" "**/shell/**"]
   'dot.doctor-test ["src/dot/doctor.clj" "src/dot/main.clj" "src/dot/systemd.clj" "src/dot/module.clj"
                     "arch/server/module.clj" "extra/backup/module.clj"]
   'dot.drift-test ["src/dot/drift.clj" "src/dot/main.clj" "src/dot/pkg.clj" "src/dot/compat.clj" "src/dot/module.clj"
                    "**/module.clj"]
   'dot.ensure-dir-test ["src/dot/link.clj" "src/dot/step.clj"]
   'dot.isolation-test ["src/dot/main.clj" "src/dot/step.clj" "src/dot/state.clj"]
   'dot.foundation-test ["src/dot/**" "lib/**" "dotsh" "bb.edn" "hosts/**" "test/dot/fixtures/**"]
   'dot.exec-test ["src/dot/exec.clj" "src/dot/main.clj" "src/dot/step.clj" "**/shell/env.zsh"]
   'dot.step-test ["src/dot/step.clj" "src/dot/ui.clj" "src/dot/module.clj" ".clj-kondo/hooks/dot/module.clj"]
   'dot.link-test ["src/dot/link.clj"]
   'dot.pkg-test ["src/dot/pkg.clj"]
   'dot.system-test ["src/dot/system.clj"]
   'dot.systemd-test ["src/dot/systemd.clj"]
   'dot.tui.jobs-test ["dotsh" "src/dot/**" "test/dot/tui/fixtures_test.clj"]
   'dot.tui.render-test ["src/dot/**" "test/dot/tui/fixtures_test.clj" "**/README.md"]
   'dot.tui.state-test ["src/dot/**" "test/dot/tui/fixtures_test.clj"]
   'dot.tui.view-test ["src/dot/**" "test/dot/tui/fixtures_test.clj"]
   'dot.compat-test ["src/dot/compat.clj" "src/dot/pkg.clj"]
   'dot.mod.ai-test ["ai/agents/**" "extra/herdr/**" "overrides/**" "src/dot/**" "lib/**"]
   'dot.mod.base-test ["core/unix/**" "core/zsh/**" "extra/kitty/**" "extra/mntssh/**" "dev/emacs/**" "macos/**" "hosts/**"
                       "overrides/**" "src/dot/**" "lib/**"]
   'dot.mod.desktop-test ["arch/desktop/**" "arch/server/**" "extra/backup/**" "hosts/**" "overrides/**" "src/dot/**" "lib/**"]
   'dot.mod.dev-test ["dev/base/**" "dev/backend/**" "dev/gamedev/**" "dev/devops/**" "ai/local/**" "overrides/**" "src/dot/**" "lib/**"]})

(defn- glob-pattern [glob]
  (let [sb (StringBuilder. "^")]
    (loop [i 0]
      (if (>= i (count glob))
        (do (.append sb "$") (re-pattern (str sb)))
        (let [c (.charAt glob i)]
          (cond
            (and (= c \*) (< (inc i) (count glob)) (= \* (.charAt glob (inc i))))
            (do (.append sb ".*") (recur (+ i 2)))

            (= c \*) (do (.append sb "[^/]*") (recur (inc i)))
            (= c \?) (do (.append sb "[^/]") (recur (inc i)))

            :else (do (.append sb (java.util.regex.Pattern/quote (str c)))
                      (recur (inc i)))))))))

(defn- git [& args]
  (let [{:keys [exit out]} @(proc/process {:cmd (into ["git"] args) :out :string :err :discard})]
    (when (zero? exit) (str/trimr out))))

(def ^:private base-candidates ["@{u}" "origin/main" "HEAD~1"])

(defn- lines [s]
  (->> (str/split-lines (or s "")) (remove str/blank?) vec))

(defn- suite-name [root file]
  (-> (str (fs/relativize root file))
      (str/replace #"\.clj$" "")
      (str/replace "/" ".")
      (str/replace "_" "-")
      symbol))

(defn- test-roots []
  (filter fs/directory? (cons (fs/path "test")
                              (map #(fs/path (:id %) "test") (catalog/discover ".")))))

(defn- suite-mappings []
  (sort-by first
           (for [root (test-roots)
                 :let [module (some-> (fs/parent (fs/relativize "." root)) str)]
                 file (fs/glob root "**_test.clj")
                 :when (fs/regular-file? file)
                 :let [suite (suite-name root file)
                       globs (cond-> (into [(str (fs/relativize "." file))] (extra-globs suite))
                               module (conj (str module "/**") (str "overrides/" module "/**") "src/dot/**" "lib/**"))]]
             [suite globs])))

(defn- list-suites []
  (doseq [[suite globs] (suite-mappings)]
    (println (str suite ": " (str/join " " globs)))))

(defn- usage []
  (println "Usage: dot.runner [--changed|--all|--list|suite...]")
  (println)
  (println "  --changed  run suites whose mapped paths changed (default)")
  (println "  --all      run every clojure.test suite under test/ and module test directories")
  (println "  --list     print each suite and its mapped paths")
  (println "  suite...   run the named suites (namespace, path, or basename)"))

(defn- resolve-suite [arg suites]
  (let [clean (-> arg
                  (str/replace #"^\./" "")
                  (str/replace #"^(?:[^/]+/)*?test/" "")
                  (str/replace #"\.clj$" "")
                  (str/replace "/" ".")
                  (str/replace "_" "-"))
        exact (symbol clean)
        suffix (str "." clean)]
    (or (some #(when (= % exact) %) suites)
        (when-not (str/includes? arg "/")
          (some #(when (or (= (name %) clean) (str/ends-with? (name %) suffix)) %)
                suites)))))

(defn- run-command [args]
  (cond
    (or (empty? args) (= ["--changed"] args))
    (run-suites (changed-suites (changed-files)))

    (= ["--all"] args) (run-suites (all-suites))
    (= ["--list"] args) (do (list-suites) 0)
    (and (= 1 (count args)) (#{"-h" "--help"} (first args))) (do (usage) 0)

    (some #(str/starts-with? % "-") args)
    (let [bad (first (filter #(str/starts-with? % "-") args))]
      (binding [*out* *err*]
        (println (str "run: unknown option: " bad))
        (usage))
      2)

    :else
    (let [suites (all-suites)
          resolved (mapv #(resolve-suite % suites) args)]
      (if (some nil? resolved)
        (do (binding [*out* *err*]
              (doseq [[arg suite] (map vector args resolved) :when (nil? suite)]
                (println (str "run: unknown suite: " arg))))
            2)
        (run-suites resolved)))))
