(ns ai.agents.change
  "What a run added to the worktree, and how much of it the main checkout kept.
  Runs on the host, in folders an untrusted child wrote."
  (:require [ai.agents.kit :as kit]
            [ai.agents.scope :as scope]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare measure changes-path git-out main-checkout line-hashes checkout-lines kept-lines due-runs)

(def ^:private fate-age-s (* 3 86400))
(def ^:private fate-limit 50)
(def ^:private measure-ms "A child can leave a tree that takes git forever." 30000)
(def ^:private max-file-bytes (* 2 1024 1024))
(def ^:private test-file-pattern #"(?:^|/)(?:test|tests|__tests__)/|(?:_test|\.test\.|\.spec\.)[^/]*$")

(def ^:private safe-config
  "Nothing a repository can name gets run."
  [["core.hooksPath" "/dev/null"] ["core.fsmonitor" "false"]])

(defn test-file?
  "A file under a test folder, or named like a test."
  [rel]
  (boolean (re-find test-file-pattern rel)))

(defn hardened
  "`ctx` whose git calls run no hooks or fsmonitor. With the git directories recorded
  before the child started, a `.git` or `commondir` it rewrote cannot name another config,
  whose filters git would run."
  [ctx diff-base root]
  (let [git-dir (value/present (get diff-base "git_dir"))
        common-dir (value/present (get diff-base "git_common_dir"))]
    (update ctx :env
            (fn [env]
              (cond-> (reduce (fn [env [i [k v]]]
                                (assoc env (str "GIT_CONFIG_KEY_" i) k (str "GIT_CONFIG_VALUE_" i) v))
                              (assoc env "GIT_CONFIG_COUNT" (str (count safe-config)))
                              (map-indexed vector safe-config))
                git-dir (assoc "GIT_DIR" git-dir "GIT_WORK_TREE" (str root))
                common-dir (assoc "GIT_COMMON_DIR" common-dir))))))

(defn snapshot
  "The diff base of a run that is about to start; nil outside a repository."
  [ctx root]
  (try
    (kit/capture-diff-base (hardened ctx nil root) root)
    (catch Exception _ nil)))

(defn measure!
  "{files lines test_lines} added since the run's diff base, limited to the spec's
  files[] when it has any, keeping a hash of each added line for `record-fates!`.
  Nil when it cannot tell or takes too long: a report never waits on a failure here."
  [ctx run-id]
  (let [measuring (future (measure ctx run-id))
        change (deref measuring measure-ms nil)]
    (future-cancel measuring)
    change))

(defn- trusted-config?
  "Whether git reads only the shared config, which the sandbox keeps read-only: both
  directories were recorded, and no per-worktree config (writable by the child) is on."
  [git root diff-base]
  (and (value/present (get diff-base "git_dir"))
       (value/present (get diff-base "git_common_dir"))
       (not= "true" (some-> (git-out git root "config" "--file" (str (fs/path (get diff-base "git_common_dir") "config"))
                                     "--type=bool" "--get" "extensions.worktreeConfig")
                            str/trim))))

(defn- measure [ctx run-id]
  (try
    (let [env (:env ctx)
          workspace (value/present (get env "ASK_WORKSPACE"))
          diff-base (when (and workspace (state/valid-run-id? run-id))
                      (kit/load-diff-base (assoc-in ctx [:env "ASK_RUN_ID"] run-id)))]
      (when diff-base
        (let [root (state/resolve-path* workspace)
              git (hardened ctx diff-base root)]
          (when (and (trusted-config? git root diff-base)
                     (git-out git root "rev-parse" "--verify" (str (get diff-base "commit") "^{commit}")))
            (let [base (state/resolve-path* (or (value/present (get env "ASK_BASE")) root))
                  allowed (vec (text/split-lines-or-empty (get env "ASK_SPEC_FILES" "")))
                  wanted? (fn [rel]
                            (and (not (str/starts-with? rel ".agents/"))
                                 (or (empty? allowed)
                                     (scope/in-spec-scope (str (fs/path root rel)) allowed root base))))
                  {:keys [changed added]} (kit/diff-changes git root diff-base)
                  files (filterv wanted? changed)
                  line-count (fn [rels] (reduce + 0 (map #(count (get added %)) rels)))]
              (when-let [checkout (main-checkout git root)]
                (state/write-json! (changes-path env run-id)
                                   (state/omap "checkout" checkout "files" (line-hashes added files))))
              (state/omap "files" (count files)
                          "lines" (line-count files)
                          "test_lines" (line-count (filter test-file? files))))))))
    (catch Exception _ nil)))

(defn record-fates!
  "For reports at least 3 days old, journal how many of their added lines are still
  in the same files of the main checkout. At most 50 runs per call."
  [ctx]
  (try
    (let [env (:env ctx)
          events (state/read-journal (state/history-path env))]
      (doseq [{:keys [name run-id checkout files]} (take fate-limit (due-runs env events (- ((:now-fn ctx)) fate-age-s)))]
        (try
          (spec/log ctx "fate" name ""
                    "run_id" run-id
                    "kept" (reduce + 0 (for [[rel hashes] files] (kept-lines checkout rel hashes)))
                    "added" (reduce + 0 (map count (vals files))))
          (catch Exception _ nil))))
    (catch Exception _ nil)))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- changes-path [env run-id]
  (state/join-path (state/agents-dir env) "changes" (str run-id ".json")))

(defn- git-out [ctx root & args]
  (let [{:keys [exit out]} (spec/run ctx (into ["git" "-C" (str root)] args))]
    (when (zero? exit) out)))

(defn- main-checkout
  "The main working tree, listed first by git; nil for a bare repository."
  [ctx root]
  (when-let [out (git-out ctx root "worktree" "list" "--porcelain")]
    (let [[first-entry] (str/split out #"\n\n")
          [head & more] (str/split-lines first-entry)]
      (when (and (str/starts-with? head "worktree ") (not (some #{"bare"} more)))
        (subs head (count "worktree "))))))

(defn- line-hash [line]
  (let [s (str/trim line)]
    (when-not (str/blank? s)
      (subs (state/sha1-hex s) 0 16))))

(defn- line-hashes [added files]
  (into (state/omap)
        (for [rel files
              :let [hashes (vec (keep #(line-hash (:text %)) (get added rel)))]
              :when (seq hashes)]
          [rel hashes])))

(defn- checkout-lines
  "Hashes of a checkout file's lines; none for a missing, linked, outside or huge one."
  [checkout rel]
  (let [path (fs/path checkout rel)]
    (if (and (fs/regular-file? path)
             (not (fs/sym-link? path))
             (fs/starts-with? (state/resolve-path* path) (state/resolve-path* checkout))
             (<= (fs/size path) max-file-bytes))
      (keep line-hash (text/split-lines-or-empty (slurp (str path) :encoding "UTF-8")))
      [])))

(defn- kept-lines
  "How many of `hashes` the file still has, a repeated line counting as often as it is there."
  [checkout rel hashes]
  (let [now (frequencies (checkout-lines checkout rel))]
    (reduce + 0 (for [[h n] (frequencies hashes)] (min n (get now h 0))))))

(defn- due-runs
  "Reports older than `cutoff` with saved changes, a checkout and no fate yet."
  [env events cutoff]
  (let [judged (into #{} (comp (filter #(= "fate" (get % "event"))) (keep #(get % "run_id"))) events)]
    (->> (for [{:strs [event name at run_id]} events
               :when (and (= "report" event)
                          (number? at) (<= at cutoff)
                          (state/valid-run-id? run_id)
                          (not (judged run_id)))]
           [run_id name])
         (into (state/omap))
         (keep (fn [[run-id name]]
                 (let [{:strs [checkout files]} (state/read-json (changes-path env run-id))]
                   (when (and (value/present checkout) (map? files) (fs/directory? checkout))
                     {:name name :run-id run-id :checkout checkout :files files})))))))
