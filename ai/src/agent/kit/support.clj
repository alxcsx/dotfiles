(ns agent.kit.support
  "Small shared helpers for kit checks: file classification, bounded tool runs,
  problem records and the recorded diff base."
  (:require [agent.spec :as spec]
            [babashka.fs :as fs]
            [agent.state :as state]
            [clojure.string :as str]))

(def file-ref-re
  #"(?:^|[\s(`\"\[,])([A-Za-z0-9_./-]+(?:/[A-Za-z0-9_./-]+|\.[A-Za-z][A-Za-z0-9_+-]*)):(\d+)(?:-(\d+))?(?=$|[\s)`\"\],;.?])")

(defn file-refs
  "All file:line references in `text` as re-seq matches."
  [text]
  (re-seq file-ref-re text))

(defn test-file? [rel]
  (boolean
   (re-find #"(?i)(?:^|/)(?:test|tests|__tests__|spec|specs)/|(?:_test|\.test|_spec|\.spec)\.[^./]+$|(?:^|/)test_[^/]+$"
            rel)))

(defn load-diff-base
  "Read the recorded diff base from launch-path for ASK_RUN_ID, or nil without a run id."
  [ctx]
  (let [rid (get-in ctx [:env "ASK_RUN_ID"])]
    (when (state/valid-run-id? rid)
      (let [launch (state/read-json (state/launch-path (:env ctx) rid))]
        (when (map? (get launch "diff_base"))
          (get launch "diff_base"))))))

(defn remaining
  "Seconds left before the check deadline, or the plain check timeout when no
  deadline was set. Throws :timeout when nothing is left."
  [ctx]
  (if-let [deadline (:check-deadline ctx)]
    (let [left (- deadline (spec/mono-now ctx))]
      (when-not (pos? left)
        (throw (ex-info "check timed out" {:type :timeout})))
      left)
    (:check-timeout ctx)))

(defn run
  "Run a tool with the remaining check budget as timeout."
  ([ctx argv] (run ctx argv {}))
  ([ctx argv opts]
   (let [seconds (remaining ctx)]
     (spec/run ctx argv (cond-> opts seconds (assoc :timeout seconds))))))

(defn run-or-throw!
  "Like `run`, but throws when the command exits non-zero."
  [ctx argv opts]
  (let [{:keys [exit err]} (run ctx argv opts)]
    (when-not (zero? exit)
      (throw (ex-info (str (first argv) " failed (" exit ")"
                           (when-not (str/blank? err) (str ": " (str/trim err))))
                      {:exit exit})))
    nil))

(defn copy-tree!
  "Copy the worktree at `root` to `dest` without .git (cp -a --reflink=auto)."
  [ctx root dest]
  (fs/create-dirs dest)
  (let [entries (vec (remove #(= ".git" (str (fs/file-name %))) (fs/list-dir root)))]
    (when (seq entries)
      (run-or-throw! ctx (into ["cp" "-a" "--reflink=auto" "--"] (concat (map str entries) [dest])) {})))
  dest)

(defn problem [check kind path line message]
  (let [where (str path ":" line)]
    {:id (str check ":" kind ":" where) :where where :message message}))
