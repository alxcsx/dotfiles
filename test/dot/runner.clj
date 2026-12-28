(ns dot.runner
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :as t]))

(declare committed-files with-timing glob-pattern git base-candidates lines test-roots suite-mappings run-command)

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

(defn run-suites [suites]
  (if (empty? suites)
    (do (println "run: no suite covers the changed files") 0)
    (try
      (doseq [root (test-roots)
              dir [(fs/path (fs/parent (fs/absolutize root)) "src") root]
              :when (fs/directory? dir)]
        (cp/add-classpath (str (fs/absolutize dir))))
      (doseq [suite suites] (require suite))
      (let [{:keys [fail error]} (with-timing #(apply t/run-tests suites))]
        (if (pos? (+ fail error))
          (do (binding [*out* *err*]
                (println (str "run: failed: " (str/join " " suites))))
              1)
          0))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "run: " (ex-message e))))
        1))))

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
        (doseq [[seconds test] (take 10 (sort-by (comp - first) (filter #(>= (first %) 1.0) @times)))]
          (println (format "slow: %.1fs %s" seconds test)))
        result))))

(def ^:private extra-globs
  {'dot.runner-test ["test/dot/runner.clj" "bb.edn"]
   'dot.mod.arch-server-test ["arch_server/**" "hosts/**" "src/dot/**"]
   'dot.dot-test ["dot" "src/dot/**" "hosts/**" "*/module.clj" "*/shell/**"]
   'dot.ensure-dir-test ["src/dot/link.clj" "src/dot/step.clj"]
   'dot.isolation-test ["src/dot/main.clj" "src/dot/step.clj" "src/dot/state.clj"]
   'dot.foundation-test ["src/dot/**" "dot" "bb.edn" "hosts/**" "test/dot/fixtures/**"]
   'dot.exec-test ["src/dot/exec.clj" "src/dot/main.clj" "src/dot/step.clj" "*/shell/env.zsh"]
   'dot.step-test ["src/dot/step.clj" "src/dot/ui.clj"]
   'dot.link-test ["src/dot/link.clj"]
   'dot.pkg-test ["src/dot/pkg.clj"]
   'dot.system-test ["src/dot/system.clj"]
   'dot.systemd-test ["src/dot/systemd.clj"]
   'dot.compat-test ["src/dot/compat.clj" "src/dot/pkg.clj"]
   'dot.mod.ai-test ["ai/**" "src/dot/**"]
   'dot.mod.base-test ["unix_base/**" "zsh/**" "kitty/**" "emacs/**" "macos/**" "hosts/**" "src/dot/**"]
   'dot.mod.desktop-test ["arch_desktop/**" "arch_server/**" "hosts/**" "src/dot/**"]
   'dot.mod.dev-test ["dev/**" "local-ai/**" "src/dot/**"]})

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
  (filter fs/directory? (cons (fs/path "test") (sort (fs/glob "." "*/test")))))

(defn- suite-mappings []
  (sort-by first
           (for [root (test-roots)
                 :let [module (some-> (fs/parent (fs/relativize "." root)) str)]
                 file (fs/glob root "**_test.clj")
                 :when (fs/regular-file? file)
                 :let [suite (suite-name root file)
                       globs (cond-> (into [(str (fs/relativize "." file))] (extra-globs suite))
                               module (conj (str module "/**") "src/dot/**"))]]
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
                  (str/replace #"^(?:[^/]+/)?test/" "")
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
