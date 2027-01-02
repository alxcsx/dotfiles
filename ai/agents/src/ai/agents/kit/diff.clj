(ns ai.agents.kit.diff
  "Snapshot the repo at spawn time and read what changed since then."
  (:require [ai.agents.kit.support :as support]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files OpenOption]
           [java.security MessageDigest]
           [java.util HexFormat]))

(declare git-out file-stamp file-digest binary-file? diff-path parse-unified-diff)

(def ^:private max-diffed-bytes (* 2 1024 1024))

(defn capture-diff-base
  "Snapshot the repo base commit (`git stash create`, else HEAD), untracked file digests
  and the git directories, so later reads need not trust the worktree's `.git`."
  [ctx root]
  (let [root (state/resolve-path* root)
        stash (git-out ctx root "stash" "create")
        commit (or (value/present stash)
                   (value/present (git-out ctx root "rev-parse" "--verify" "HEAD")))]
    (when (some? commit)
      (let [raw (spec/run-bytes ctx ["git" "-C" root "ls-files" "--others" "--exclude-standard" "-z"])
            untracked (if (zero? (:exit raw))
                        (reduce (fn [m rel]
                                  (if (empty? rel)
                                    m
                                    (let [p (fs/path root rel)]
                                      (if (fs/regular-file? p)
                                        (assoc m rel (file-stamp p))
                                        m))))
                                (state/omap)
                                (str/split (String. ^bytes (:out raw) StandardCharsets/UTF_8) #"\x00"))
                        (state/omap))]
        (state/omap "commit" commit
                    "untracked" untracked
                    "git_dir" (git-out ctx root "rev-parse" "--absolute-git-dir")
                    "git_common_dir" (git-out ctx root "rev-parse" "--path-format=absolute" "--git-common-dir"))))))

(defn diff-changes
  "Compute {:changed [...] :added {rel [{:line n :text s}...]}} relative to diff-base (or HEAD)."
  [ctx root diff-base]
  (let [root (state/resolve-path* root)
        base-commit (or (value/present (get diff-base "commit")) "HEAD")
        base-untracked (if (map? (get diff-base "untracked")) (get diff-base "untracked") {})
        diff-res (spec/run ctx ["git" "-c" "core.quotePath=false" "-C" root "diff" "--unified=0" "--no-renames"
                                "--no-ext-diff" "--no-textconv" "--ignore-submodules=all" base-commit]
                           {:dir root})
        parsed (if (zero? (:exit diff-res)) (parse-unified-diff (:out diff-res)) {:changed [] :added {}})
        ;; Drop files that were already untracked with the same bytes before spawn (e.g. only git-added).
        unchanged-untracked? (fn [rel]
                               (when-let [old-dig (get base-untracked rel)]
                                 (let [p (fs/path root rel)]
                                   (and (fs/regular-file? p) (not (fs/sym-link? p)) (= old-dig (file-stamp p))))))
        tracked-changed (remove unchanged-untracked? (:changed parsed))
        tracked-added (into {} (remove (fn [[k _]] (unchanged-untracked? k)) (:added parsed)))
        raw-untracked (spec/run-bytes ctx ["git" "-C" root "ls-files" "--others" "--exclude-standard" "-z"])
        untracked-files (if (zero? (:exit raw-untracked))
                          (remove empty? (str/split (String. ^bytes (:out raw-untracked) StandardCharsets/UTF_8) #"\x00"))
                          [])
        [u-changed u-added]
        (reduce (fn [[ch ad] rel]
                  (let [p (fs/path root rel)]
                    ;; A link could point at anything on this machine.
                    (if (or (fs/sym-link? p) (not (fs/regular-file? p)))
                      [ch ad]
                      (let [dig (file-stamp p)]
                        (if (= dig (get base-untracked rel))
                          [ch ad]
                          [(conj ch rel)
                           (if (or (> (fs/size p) max-diffed-bytes) (binary-file? p))
                             ad
                             (assoc ad rel
                                    (vec (map-indexed (fn [i line] {:line (inc i) :text line})
                                                      (text/split-lines-or-empty (slurp (str p) :encoding "UTF-8"))))))])))))
                [[] {}]
                untracked-files)]
    {:changed (vec (sort (distinct (concat tracked-changed u-changed))))
     :added (merge tracked-added u-added)}))

(defn git-out
  "Trimmed stdout of `git -C root args`, nil when git fails."
  [ctx root & args]
  (let [res (spec/run ctx (into ["git" "-C" (str root)] args) {:dir root})]
    (when (zero? (:exit res))
      (text/trim-whitespace (:out res)))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- file-digest [path]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (support/digest-file! digest path)
    (.formatHex (HexFormat/of) (.digest digest))))

(defn- file-stamp
  "What tells two versions of a file apart: its digest, or size and time when it is huge."
  [path]
  (let [size (fs/size path)]
    (if (> size max-diffed-bytes)
      (str size ":" (fs/file-time->millis (fs/last-modified-time path)))
      (file-digest path))))

(defn- binary-file? [path]
  (try
    (with-open [in (Files/newInputStream (fs/path path) (into-array OpenOption []))]
      (let [buf (byte-array 8192)
            n (.read in buf)]
        (if (pos? n)
          (boolean (some #(zero? (aget buf %)) (range n)))
          false)))
    (catch Exception _ true)))

(defn- diff-path
  "The path of a `--- a/` or `+++ b/` line; git ends one that has a space with a tab."
  [line]
  (str/replace (subs line 6) #"\t$" ""))

(defn- parse-unified-diff [text]
  (loop [lines (text/split-lines-or-empty text)
         prev-a nil
         cur-file nil
         cur-line 0
         changed []
         added {}]
    (if (empty? lines)
      {:changed (vec (distinct changed)) :added added}
      (let [line (first lines)
            more (rest lines)]
        (cond
          (str/starts-with? line "--- a/")
          (recur more (diff-path line) cur-file cur-line changed added)

          (str/starts-with? line "+++ b/")
          (let [rel (diff-path line)]
            (recur more nil rel 0 (conj changed rel) added))

          (str/starts-with? line "+++ /dev/null")
          (recur more nil nil 0 (if prev-a (conj changed prev-a) changed) added)

          (str/starts-with? line "@@ ")
          (let [[_ start-s] (re-find #"\+(\d+)(?:,\d+)?" line)]
            (recur more prev-a cur-file (if start-s (parse-long start-s) 0) changed added))

          (and (some? cur-file) (str/starts-with? line "+") (not (str/starts-with? line "+++")))
          (recur more prev-a cur-file (inc cur-line) changed
                 (update added cur-file (fnil conj []) {:line cur-line :text (subs line 1)}))

          (and (some? cur-file) (str/starts-with? line " "))
          (recur more prev-a cur-file (inc cur-line) changed added)

          :else
          (recur more prev-a cur-file cur-line changed added))))))
