(ns ai.agents.kit.support
  "Small shared helpers for kit checks: file classification, bounded tool runs,
  problem records and the recorded diff base."
  (:require [ai.agents.spec :as spec]
            [babashka.fs :as fs]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [clojure.string :as str])
  (:import [java.io OutputStream]
           [java.nio.file Files OpenOption]
           [java.security DigestInputStream MessageDigest]))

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

(def clojure-exts #{"clj" "cljs" "cljc" "bb"})

(defn digest-file!
  "Feed the bytes of the file at `path` into `digest`."
  [^MessageDigest digest path]
  (with-open [in (DigestInputStream. (Files/newInputStream (fs/path path) (into-array OpenOption [])) digest)]
    (.transferTo in (OutputStream/nullOutputStream))))

(defn definitions
  "Top-level definitions [{:sym :line}] in `lines` ({:line :text}) of a file with extension `ext`."
  [ext lines]
  (let [pat (case ext
              ("clj" "cljs" "cljc" "bb")
              #"^\((?:defn-?|defmacro|defmulti|defonce|def)\s+(?:\^[^\s]+\s+)*([A-Za-z][A-Za-z0-9_*!?<>+-]*)"
              ("js" "jsx" "ts" "tsx" "mjs" "cjs")
              #"^(?:export\s+(?:default\s+)?)?(?:async\s+)?(?:function\*?|class|const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)"
              "py"
              #"^(?:(?:async\s+)?(?:def|class)\s+([A-Za-z_][A-Za-z0-9_]*)|([A-Z][A-Z0-9_]{2,})\s*=)"
              ("ex" "exs")
              #"^\s{0,2}(?:def|defp|defmacro|defmacrop|defmodule)\s+([A-Za-z_][A-Za-z0-9_!?]*)"
              "gd"
              #"^(?:static\s+)?(?:func|class|const)\s+([A-Za-z_][A-Za-z0-9_]*)"
              "cs"
              (re-pattern
               (str "^\\s{0,4}(?:(?:public|private|protected|internal|static|async|virtual|"
                    "override|abstract|sealed|readonly|const)\\s+)+"
                    "(?:(?:class|struct|interface|record|enum)\\s+|[\\w<>\\[\\]?]+\\s+)"
                    "([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\(|[{;=<])"))
              ("sh" "bash")
              #"^(?:function\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)"
              nil)]
    (if (nil? pat)
      []
      (vec (keep (fn [{:keys [line text]}]
                   (when-let [m (re-find pat text)]
                     (when-let [sym (some value/present (rest m))]
                       {:sym sym :line line})))
                 lines)))))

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
  "Copy the worktree at `root` to `dest` without .git (cp -a, with reflinks on Linux)."
  [ctx root dest]
  (fs/create-dirs dest)
  (let [entries (vec (remove #(= ".git" (str (fs/file-name %))) (fs/list-dir root)))]
    (when (seq entries)
      ;; BSD cp (macOS) rejects --reflink.
      (let [reflink (when (= "Linux" (System/getProperty "os.name")) ["--reflink=auto"])]
        (run-or-throw! ctx (concat ["cp" "-a"] reflink ["--"] (map str entries) [dest]) {}))))
  dest)

(defn problem [check kind path line message]
  (let [where (str path ":" line)]
    {:id (str check ":" kind ":" where) :where where :message message}))
