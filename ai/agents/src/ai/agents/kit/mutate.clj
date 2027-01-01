(ns ai.agents.kit.mutate
  "`agent-kit mutate <source file> -- <test command>`: flip one thing at a time in a
  copy of the worktree and see whether the tests notice."
  (:require [ai.agents.kit.proof :as proof]
            [ai.agents.kit.support :as support]
            [ai.agents.spec :as spec]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def max-mutants 20)
(def default-timeout 180)

(defn usage []
  "  agent-kit mutate <source file> -- <test command>   flip one thing at a time in a copy; print survivors")

(defn clojure-ext? [ext]
  (contains? #{"clj" "cljs" "cljc" "bb" "edn"} (some-> ext str/lower-case)))

(defn clojure-file? [rel]
  (clojure-ext? (some-> (fs/extension (str rel)))))

(def ^:private hash-comment-exts #{"py" "rb" "sh" "bash" "zsh" "ex" "exs"})

(defn- region-end
  "End index of the string or comment that starts at `i` of `s`, or nil when none does."
  [^String s i ext]
  (let [n (count s)
        clj? (clojure-ext? ext)
        hash? (contains? hash-comment-exts ext)
        at? (fn [prefix] (.startsWith s ^String prefix (int i)))
        line-end (fn [] (let [j (.indexOf s "\n" (int i))] (if (neg? j) n j)))
        until (fn [open close multiline?]
                (loop [j (+ i (count open))]
                  (cond
                    (>= j n) n
                    (.startsWith s ^String close (int j)) (+ j (count close))
                    (= \\ (.charAt s j)) (recur (+ j 2))
                    (and (not multiline?) (= \newline (.charAt s j))) j
                    :else (recur (inc j)))))]
    (cond
      (and clj? (at? "\\")) (min n (+ i 2))
      (and clj? (at? ";")) (line-end)
      clj? (when (at? "\"") (until "\"" "\"" true))
      (and hash? (at? "#")) (line-end)
      (and hash? (at? "\"\"\"")) (until "\"\"\"" "\"\"\"" true)
      (and hash? (at? "'''")) (until "'''" "'''" true)
      (and (not hash?) (at? "//")) (line-end)
      (and (not hash?) (at? "/*")) (until "/*" "*/" true)
      (at? "`") (until "`" "`" true)
      (at? "\"") (until "\"" "\"" false)
      (at? "'") (until "'" "'" false))))

(defn mask-text
  "Blank out strings and comments, also those over several lines, keeping every position."
  [s ext]
  (let [n (count s)
        sb (StringBuilder. ^String s)]
    (loop [i 0]
      (when (< i n)
        (if-let [end (region-end s i ext)]
          (do (doseq [j (range i (min n end))
                      :when (not= \newline (.charAt ^String s j))]
                (.setCharAt sb j \space))
              (recur (long end)))
          (recur (inc i)))))
    (str sb)))

(def ^:private clj-mutations
  {"=" "not=" "not=" "=" "<=" "<" "<" "<=" ">=" ">" ">" ">="
   "and" "or" "or" "and" "true" "false" "false" "true"
   "zero?" "pos?" "pos?" "neg?" "neg?" "zero?"
   "inc" "dec" "dec" "inc" "max" "min" "min" "max"
   "+" "-" "-" "+" "0" "1" "1" "0"})

(def ^:private generic-mutations
  {"===" "!==" "!==" "===" "==" "!=" "!=" "==" "<=" "<" "<" "<=" ">=" ">" ">" ">="
   "&&" "||" "||" "&&" "true" "false" "false" "true"
   "True" "False" "False" "True" "0" "1" "1" "0"
   "+" "-" "-" "+"})

(defn- candidate-re [clj?]
  (if clj?
    #"[^\s()\[\]{},;']+"
    ;; Arrows, ++ and += are matched so that their parts are not; < and > need spaces (generics, JSX).
    #"===|!==|=>|->|\+\+|--|\+=|-=|<<|>>|==|!=|<=|>=|&&|\|\||\+|-|(?<=\s)[<>](?=\s)|[A-Za-z_][A-Za-z0-9_]*|\d+"))

(defn- matches-with-positions [re s]
  (let [m (re-matcher re s)]
    (loop [acc []]
      (if (.find m)
        (recur (conj acc {:start (.start m) :end (.end m) :old (.group m)}))
        acc))))

(defn candidates-in-line
  "Candidate mutations on one masked line of file extension `ext`."
  [line-num masked ext]
  (let [clj? (clojure-ext? ext)
        table (if clj? clj-mutations generic-mutations)
        py? (= "py" ext)
        js-like? (contains? #{"js" "jsx" "ts" "tsx" "mjs" "cjs" "vue" "svelte"} ext)]
    (vec
     (keep (fn [{:keys [start end old]}]
             (let [new (cond
                         (contains? table old) (get table old)
                         (and (not clj?) (= old "return"))
                         (if py? "return None" (if js-like? "return null" "return 0"))
                         (and clj? (= old "nil")) "true"
                         :else nil)]
               (when (and new (not= old new))
                 {:line line-num :start start :end end :old old :new new})))
           (matches-with-positions (candidate-re clj?) masked)))))

(defn mutation-candidates
  "All candidate mutations in `content`, at most one per token position."
  [rel content]
  (let [ext (some-> (fs/extension (str rel)) str/lower-case)]
    (vec
     (mapcat (fn [i line]
               (candidates-in-line (inc i) line ext))
             (range) (str/split (mask-text content ext) #"\n" -1)))))

(defn spread
  "Pick at most `n` items spread evenly across `items`."
  [items n]
  (let [items (vec items)
        total (count items)]
    (cond
      (<= total n) items
      (<= n 1) [(first items)]
      :else
      (vec (map-indexed
            (fn [i _]
              (nth items (min (dec total) (long (Math/floor (* i (/ (double (dec total)) (dec n))))))))
            (range n))))))

(defn apply-mutation
  "Return `content` with one mutation applied at its line and column range."
  [content {:keys [line start end new]}]
  (let [lines (vec (str/split content #"\n" -1))
        idx (dec line)
        original (nth lines idx)
        mutated (str (subs original 0 start) new (subs original end))]
    (str/join "\n" (assoc lines idx mutated))))

(defn- test-command
  "One argument is a shell string; several are an argv, quoted so bash sees the same words."
  [argv]
  (if (= 1 (count argv))
    (str/trim (first argv))
    (str/join " " (map #(str "'" (str/replace % "'" "'\\''") "'") argv))))

(defn run-mutate
  "Run mutation testing for `source` with `test-command`. Returns
  {:killed :total :survivors :exit}."
  [ctx source test-command]
  (let [root (str (spec/project-root ctx))
        src (let [candidate (if (str/starts-with? (str source) "/")
                              (fs/path source)
                              (let [p (fs/path root source)]
                                (if (fs/exists? p) p (fs/path (spec/resolve-dir ctx source)))))]
              (str (fs/absolutize candidate)))
        rel (str (fs/relativize root src))
        content (slurp src :encoding "UTF-8")
        candidates (spread (mutation-candidates rel content) max-mutants)
        base-dir (proof/proof-root (:env ctx))
        _ (fs/create-dirs base-dir)
        dir (str (fs/create-temp-dir {:dir base-dir :prefix "mutate-"}))
        copy (str (fs/path dir "tree"))
        copy-src (str (fs/path copy rel))
        timeout (or (:mutate-timeout ctx) default-timeout)
        run-test (fn []
                   (try
                     (:exit (support/run ctx ["bash" "-c" test-command] {:dir copy :timeout timeout}))
                     (catch clojure.lang.ExceptionInfo e
                       (if (= :timeout (:type (ex-data e))) 124 (throw e)))))]
    (try
      (support/copy-tree! ctx root copy)
      (if-not (zero? (run-test))
        (do
          (println (str "mutate: the test command fails on the unmutated copy: " test-command))
          {:exit 2 :killed 0 :total 0 :survivors []})
        (let [results
              (mapv (fn [m]
                      (fs/write-bytes copy-src (.getBytes (apply-mutation content m) "UTF-8"))
                      (let [exit (run-test)]
                        (fs/write-bytes copy-src (.getBytes content "UTF-8"))
                        (assoc m :exit exit :killed? (not (zero? exit)))))
                    candidates)
              survivors (vec (filter #(not (:killed? %)) results))
              total (count results)
              killed (- total (count survivors))
              percent (if (pos? total) (int (Math/floor (* 100.0 (/ killed total)))) 0)]
          (doseq [{:keys [line old new]} survivors]
            (println (str rel ":" line ": " old " -> " new)))
          (println (str "mutate: killed " killed "/" total " (" percent "%)"))
          (proof/record-mutation! ctx root rel
                                  {:killed killed :total total
                                   :survivors (mapv (fn [{:keys [line old new]}]
                                                      (str rel ":" line ": " old " -> " new))
                                                    survivors)})
          {:exit 0 :killed killed :total total :survivors survivors}))
      (finally
        (try (fs/delete-tree dir) (catch Exception _ nil))))))

(defn run-cli
  "Parse `agent-kit mutate <source file> -- <test command>` and run it."
  [ctx args]
  (let [[before after] (split-with #(not= "--" %) args)
        [source & extra] before
        test-command (test-command (rest after))]
    (cond
      (or (nil? source) (seq extra) (empty? test-command))
      (do (binding [*out* *err*]
            (println "usage: agent-kit mutate <source file> -- <test command>"))
          2)

      :else
      (:exit (run-mutate ctx source test-command)))))
