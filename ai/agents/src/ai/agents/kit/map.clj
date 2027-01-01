(ns ai.agents.kit.map
  "`agent-kit map`: measure a whole repository without a model (size, history, imports,
  copy-paste, function list). Prints a short summary; the full data goes to `.agents/map/`."
  (:require [ai.agents.kit.support :as support]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare tool-json! sizes history clojure-analysis syntax-edges copies text-functions
         same-names summary source-ext clojure-exts file-text present-files)

(def ^:private tool-seconds 180)
(def ^:private max-commits 1000)
(def ^:private max-commit-files 30)
(def ^:private min-together 3)

(defn usage []
  "  agent-kit map             measure this repository into .agents/map/ and print a summary")

(defn directory [root]
  (state/join-path root ".agents" "map"))

(defn source-hashes
  "{path sha1} of the source files git knows or would add."
  [ctx root]
  (into (sorted-map)
        (for [rel (present-files ctx root)
              ;; Hidden folders hold tool settings and imported configs, not this project's code.
              :when (and (not (str/starts-with? rel ".")) (source-ext root rel))]
          [rel (state/sha1-hex (file-text root rel))])))

(defn cycles
  "Groups of files that import each other, directly or through others."
  [edges]
  (let [prune (fn [edges]
                (let [from (set (map first edges))
                      to (set (map second edges))]
                  (filterv (fn [[a b]] (and (to a) (from b))) edges)))
        ;; Only files on or between cycles survive, so the search below stays small.
        core (loop [edges (vec (remove #(apply = %) edges))]
               (let [kept (prune edges)]
                 (if (= (count kept) (count edges)) kept (recur kept))))
        next-files (update-vals (group-by first core) #(map second %))
        reach (fn [start]
                (loop [todo (next-files start) seen #{}]
                  (if-let [file (first todo)]
                    (if (seen file)
                      (recur (rest todo) seen)
                      (recur (concat (rest todo) (next-files file)) (conj seen file)))
                    seen)))
        reached (into {} (map (fn [file] [file (reach file)])) (keys next-files))]
    (->> (keys next-files)
         (keep (fn [file]
                 (not-empty (sort (filter #(contains? (reached % #{}) file) (reached file))))))
         distinct
         (sort-by first)
         (mapv vec))))

(defn cochanges
  "Pairs of files that mostly change in the same commits although neither imports the other."
  [commits edges]
  (let [commits (filter #(<= 2 (count %) max-commit-files) (map distinct commits))
        totals (frequencies (apply concat commits))
        linked (set (map set edges))]
    (->> (for [files commits
               a files
               b files
               :when (neg? (compare a b))]
           [a b])
         frequencies
         (keep (fn [[[a b] together]]
                 (let [fewest (min (totals a) (totals b))]
                   (when (and (>= together min-together)
                              (>= (* 2 together) fewest)
                              (not (linked #{a b})))
                     {"a" a "b" b "together" together "of" fewest}))))
         (sort-by (juxt #(- (get % "together")) #(get % "a") #(get % "b")))
         vec)))

(defn measure
  "Everything `agent-kit map` knows about `root`, as plain data with string keys."
  [ctx root]
  (let [hashes (source-hashes ctx root)
        exts (into {} (map (fn [rel] [rel (source-ext root rel)])) (keys hashes))
        missing (atom [])
        attempt (fn [what f]
                  (try (f)
                       (catch Exception e
                         (swap! missing conj (str what " (" (ex-message e) ")"))
                         nil)))
        clj-files (filterv #(clojure-exts (exts %)) (keys exts))
        other-files (filterv #(not (clojure-exts (exts %))) (keys exts))
        size (attempt "size" #(sizes ctx root))
        commits (attempt "history" #(history ctx root exts))
        clj (when (seq clj-files)
              (attempt "Clojure imports" #(clojure-analysis ctx root clj-files)))
        syntax (attempt "other imports" #(syntax-edges ctx root exts other-files))
        copied (attempt "copy-paste" #(copies ctx root exts))
        unread (when syntax
                 (sort (distinct (remove (:exts syntax) (map exts other-files)))))
        edges (vec (sort (distinct (concat (:edges clj) (:edges syntax)))))
        code-edges (remove (fn [[from to]] (and (support/test-file? from) (not (support/test-file? to)))) edges)
        importers (frequencies (map second code-edges))
        imports (frequencies (map first edges))
        churn (frequencies (mapcat distinct commits))
        functions (concat (:functions clj)
                          (text-functions root exts (if clj other-files (keys exts))))]
    (when (seq unread)
      (swap! missing conj (str "imports of ." (str/join ", ." unread) " files")))
    {"hashes" hashes
     "files" (into (sorted-map)
                   (for [[rel ext] exts]
                     [rel (merge {"ext" ext
                                  "test" (support/test-file? rel)
                                  "lines" (count (text/split-lines-or-empty (file-text root rel)))
                                  "commits" (get churn rel 0)
                                  "imports" (get imports rel 0)
                                  "importers" (get importers rel 0)
                                  "graph" (boolean (if (clojure-exts ext) clj ((or (:exts syntax) #{}) ext)))}
                                 (get size rel))]))
     "edges" edges
     "cycles" (cycles edges)
     "cochanges" (cochanges (map (fn [files] (remove support/test-file? files)) commits) edges)
     "copies" copied
     "functions" (vec (sort-by (juxt :file :line) functions))
     "same_names" (same-names functions)
     "not_assessed" @missing}))

(defn run-cli [ctx root args]
  (if (seq args)
    (do (binding [*out* *err*] (println "usage: agent-kit map"))
        2)
    (let [dir (directory root)
          map-path (state/join-path dir "map.json")
          before (get (state/read-json map-path) "hashes")
          data (measure ctx root)]
      (fs/create-dirs dir)
      (spit (state/join-path dir ".gitignore") "*\n")
      (spit (state/join-path dir "functions.txt")
            (str/join (for [{:keys [file line name args doc]} (get data "functions")]
                        (str file ":" line " " name
                             (when args (str " " args))
                             (when doc (str " - " (text/first-n doc 100))) "\n"))))
      (state/write-json! map-path (dissoc data "functions"))
      (println (summary data before))
      0)))

;; ---------------------------------------------------------------------------
;; Summary

(defn- section [title lines limit]
  (when (seq lines)
    (concat [(str title ":")]
            (map #(str "  " %) (take limit lines))
            (when (> (count lines) limit)
              [(str "  ... " (- (count lines) limit) " more in map.json")]))))

(defn- summary [data before]
  (let [files (get data "files")
        hashes (get data "hashes")
        code (remove #(get (val %) "test") files)
        lines-of #(or (get % "code") (get % "lines"))
        by (fn [f] (sort-by (fn [[rel m]] [(- (f m)) rel]) (filter #(pos? (f (val %))) code)))
        heat #(* (get % "commits") (get % "complexity" 0))
        changed (when before
                  (sort (filter #(not= (get before %) (get hashes %))
                                (distinct (concat (keys before) (keys hashes))))))
        folders (->> code
                     (group-by #(str (or (fs/parent (key %)) ".")))
                     (map (fn [[dir items]] [dir (count items) (value/sum (map (comp lines-of val) items))]))
                     (sort-by (fn [[dir _ n]] [(- n) dir])))]
    (str/join
     "\n"
     (concat
      [(str "Map: " (count code) " source files, " (value/sum (map (comp lines-of val) code)) " lines, "
            (- (count files) (count code)) " test files, " (count (get data "edges")) " imports.")
       "Data: .agents/map/map.json, .agents/map/functions.txt (every function, one a line)."]
      (cond
        (nil? before) nil
        (empty? changed) ["Nothing changed since the last map."]
        :else (section "Changed since the last map (re-read only these)" changed 20))
      (section "Folders" (for [[dir n lines] folders] (str dir "/ " n " files, " lines " lines")) 15)
      (section "Largest files" (for [[rel m] (by lines-of)] (str rel ":1 " (lines-of m) " lines")) 10)
      (section "Complex and often changed"
               (for [[rel m] (by heat)] (str rel ":1 " (get m "commits") " commits, complexity " (get m "complexity"))) 10)
      (section "Most imported" (for [[rel m] (by #(get % "importers"))] (str rel ":1 by " (get m "importers"))) 8)
      (or (section "Import cycles" (map #(str/join " <-> " %) (get data "cycles")) 8)
          ["Import cycles: none found."])
      (section "Change together without an import (a clue, not proof)"
               (for [{:strs [a b together of]} (get data "cochanges")] (str a " + " b " " together " of " of " commits")) 8)
      (section "Copy-paste" (for [{:strs [a b lines]} (get data "copies")] (str a " = " b " (" lines " lines)")) 8)
      (section "Same function name in several files"
               (for [{:strs [name places]} (get data "same_names")] (str name ": " (str/join ", " places))) 10)
      (section "Imported by no other source file (entry point or unused?)"
               (for [[rel m] code
                     ;; A file without an extension is a command.
                     :when (and (fs/extension rel) (get m "graph") (zero? (get m "importers")))]
                 (str rel ":1")) 12)
      (section "Not assessed" (get data "not_assessed") 10)))))

;; ---------------------------------------------------------------------------
;; Measures

(defn- sizes
  "{path {\"code\" \"complexity\"}} from scc."
  [ctx root]
  (into {}
        (for [language (tool-json! ctx root "scc" ["--by-file" "-f" "json" "."])
              file (get language "Files")]
          [(str (fs/normalize (get file "Location")))
           {"code" (get file "Code") "complexity" (get file "Complexity")}])))

(defn- history
  "Source files of each recent commit, newest first."
  [ctx root exts]
  (let [{:keys [exit out]} (spec/run ctx ["git" "-c" "core.quotePath=false" "-C" root "log" "--no-merges"
                                          "--relative" "--name-only" "--format=tformat:@" "-n" max-commits])]
    (when-not (zero? exit)
      (throw (ex-info "no git history" {})))
    (->> (str/split out #"(?m)^@$")
         (map (fn [block] (filterv exts (text/split-lines-or-empty block))))
         (filterv seq))))

(defn- clojure-analysis
  "{:edges :functions} of the Clojure files, from clj-kondo."
  [ctx root files]
  (let [config "{:output {:format :json} :analysis {:arglists true :var-usages false}}"
        data (get (tool-json! ctx root "clj-kondo" (into ["--cache" "false" "--config" config "--lint"] files)) "analysis")
        file-of (into {} (map (juxt #(get % "name") #(get % "filename"))) (get data "namespace-definitions"))]
    {:edges (for [{:strs [filename to]} (get data "namespace-usages")
                  :let [target (file-of to)]
                  :when (and target (not= target filename))]
              [filename target])
     :functions (for [{:strs [filename name-row name doc] :as definition} (get data "var-definitions")
                      :when (and (get definition "arglist-strs")
                                 (not= "clojure.core/declare" (get definition "defined-by")))]
                  {:file filename :line name-row :name name
                   :args (str/join " " (get definition "arglist-strs"))
                   :doc (some-> doc text/norm-space)})}))

(def ^:private js-exts #{"js" "jsx" "mjs" "cjs" "ts" "tsx" "mts" "cts"})
(def ^:private elixir-exts #{"ex" "exs"})

(def ^:private import-rules
  (str/join
   "\n---\n"
   (concat
    (for [language ["JavaScript" "TypeScript" "Tsx"]]
      (str "id: js-" language "\nlanguage: " language "\nrule:\n  any:\n"
           "    - kind: import_statement\n"
           "    - {kind: export_statement, has: {field: source, kind: string}}\n"
           "    - pattern: require($A)\n"
           "    - pattern: import($A)"))
    ["id: py\nlanguage: Python\nrule: {any: [{kind: import_statement}, {kind: import_from_statement}]}"
     "id: ex\nlanguage: Elixir\nrule: {kind: alias}"])))

(defn- js-targets [known file text]
  (for [[_ spec] (take-last 1 (re-seq #"['\"]([^'\"]+)['\"]" text))
        :when (str/starts-with? spec ".")
        :let [path (str (fs/normalize (fs/path (or (fs/parent file) "") spec)))
              stem (str/replace path #"\.[cm]?jsx?$" "")]]
    (first (filter known (concat [path]
                                 (for [base [path stem] ext js-exts] (str base "." ext))
                                 (for [ext js-exts] (str path "/index." ext)))))))

(defn- python-targets [known file text]
  (let [[_ dots module names] (re-find #"(?s)^from\s+(\.*)([\w.]*)\s+import\s+(.*)$" text)
        slashed #(str/replace % "." "/")
        folder (when (seq dots)
                 (nth (iterate #(some-> % fs/parent) (fs/parent file)) (dec (count dots))))
        modules (if names
                  (let [base (slashed module)]
                    (concat (for [[n] (re-seq #"\w+" names)] (str base (when (seq base) "/") n)) [base]))
                  (map (comp slashed second) (re-seq #"(?:^import|,)\s*([\w.]+)" text)))]
    (for [module modules
          :when (seq module)
          :let [path (if folder (str (fs/path folder module)) module)
                endings [(str path ".py") (str path "/__init__.py")]]]
      (or (first (filter known endings))
          ;; Packages often sit under src/ or a service folder.
          (when (empty? dots)
            (first (filter (fn [rel] (some #(str/ends-with? rel (str "/" %)) endings)) (sort known))))))))

(defn- elixir-modules [root files]
  (into {}
        (for [file files
              [_ module] (re-seq #"(?m)^\s*defmodule\s+([\w.]+)" (file-text root file))]
          [module file])))

(defn- syntax-edges
  "{:edges :exts} for JavaScript, TypeScript, Python and Elixir, from ast-grep."
  [ctx root exts files]
  (let [supported (conj (into js-exts elixir-exts) "py")
        files (filterv #(supported (exts %)) files)
        known (set files)
        elixir-files (filter #(elixir-exts (exts %)) files)
        modules (elixir-modules root elixir-files)
        hits (when (seq files)
               (tool-json! ctx root "ast-grep"
                           (into ["scan" "--inline-rules" import-rules "--json=compact"] files)))
        grouped (for [file elixir-files
                      [_ prefix names] (re-seq #"alias\s+([\w.]+)\.\{([^}]*)\}" (file-text root file))
                      n (re-seq #"[\w.]+" names)]
                  [file (modules (str prefix "." n))])
        direct (for [{:strs [file text]} hits
                     :let [ext (exts file)]
                     target (cond
                              (js-exts ext) (js-targets known file text)
                              (= "py" ext) (python-targets known file text)
                              :else [(modules text)])]
                 [file target])]
    {:exts supported
     :edges (filter (fn [[from to]] (and to (not= from to))) (concat direct grouped))}))

(defn- copies
  "Copied blocks between source files, longest first, from jscpd."
  [ctx root exts]
  (fs/with-temp-dir [out {}]
    (when-not ((:which-fn ctx) "npx")
      (throw (ex-info "npx is not installed" {})))
    ;; The sandbox can write the cache folder but not ~/.npm.
    (let [env (assoc (:env ctx) "npm_config_cache" (state/join-path (state/cache-home (:env ctx)) "npm"))
          {:keys [exit]} (spec/run ctx [((:which-fn ctx) "npx") "-y" "jscpd@4" "." "--gitignore" "--silent"
                                        "--reporters" "json" "--output" out]
                                   {:dir root :env env :timeout tool-seconds})
          report (state/read-json (str (fs/path out "jscpd-report.json")))
          place (fn [file]
                  (let [rel (str (fs/normalize (get file "name")))]
                    {:rel rel :text (str rel ":" (get file "start") "-" (get file "end"))}))]
      (when-not (map? report)
        (throw (ex-info (str "jscpd failed, exit " exit) {})))
      (->> (get report "duplicates")
           (keep (fn [{:strs [firstFile secondFile lines]}]
                   (let [[a b] (map place [firstFile secondFile])]
                     (when (and (exts (:rel a)) (exts (:rel b)))
                       {"a" (:text a) "b" (:text b) "lines" lines}))))
           (sort-by #(- (get % "lines")))
           vec))))

(defn- text-functions [root exts files]
  (for [file files
        :let [ext (exts file)
              lines (text/split-lines-or-empty (file-text root file))]
        {:keys [sym line]} (support/definitions
                             (if (= "bb" ext) "clj" ext)
                             (map-indexed (fn [i s] {:line (inc i) :text s}) lines))
        :let [source (nth lines (dec line))]
        ;; Definitions also include constants, classes and modules; only functions belong here.
        :when (cond
                (js-exts ext) (re-find #"\bfunction\b|=>|=\s*(?:async\s*)?\($" source)
                (= "py" ext) (re-find #"\bdef\b" source)
                (elixir-exts ext) (not (str/includes? source "defmodule"))
                :else true)]
    {:file file :line line :name sym}))

(def ^:private expected-names #{"-main" "main" "usage" "run-cli" "check" "init" "start" "stop" "run" "new" "render" "mount"})

(defn- same-names [functions]
  (->> functions
       (remove #(or (support/test-file? (:file %)) (expected-names (:name %))))
       (group-by :name)
       (keep (fn [[n found]]
               (let [places (vals (into (sorted-map) (map (juxt :file identity)) found))]
                 (when (< 1 (count places))
                   {"name" n "places" (mapv #(str (:file %) ":" (:line %)) places)}))))
       (sort-by (juxt #(- (count (get % "places"))) #(get % "name")))
       vec))

;; ---------------------------------------------------------------------------
;; Helpers

(def ^:private clojure-exts #{"clj" "cljs" "cljc" "bb"})

(def ^:private code-exts
  (into clojure-exts
        (concat js-exts elixir-exts
                ["py" "cs" "gd" "go" "rs" "java" "kt" "rb" "lua" "fnl" "el" "swift" "c" "h" "cpp" "hpp"
                 "sh" "bash" "zsh" "sql"])))

(defn- source-ext
  "The code extension of `rel`, from its name or its #! line; nil when it is not code."
  [root rel]
  (if-let [ext (value/present (fs/extension rel))]
    (code-exts (str/lower-case ext))
    (let [start (with-open [in (java.io.FileInputStream. (str (fs/path root rel)))]
                  (String. (.readNBytes in 80) "ISO-8859-1"))]
      (when (str/starts-with? start "#!")
        (condp re-find (first (str/split-lines start))
          #"\bbb\b" "bb"
          #"python" "py"
          #"\b(?:node|deno|bun)\b" "js"
          #"\b(?:ba|z)?sh\b" "sh"
          nil)))))

(defn- present-files [ctx root]
  (let [{:keys [exit out]} (spec/run ctx ["git" "-C" root "ls-files" "--cached" "--others" "--exclude-standard" "-z"])]
    (when-not (zero? exit)
      (spec/die (str "not a git repository: " root)))
    (->> (str/split out #"\x00")
         (remove empty?)
         distinct
         (filter #(let [p (fs/path root %)]
                    (and (fs/regular-file? p) (not (fs/sym-link? p))))))))

(defn- file-text [root rel]
  (slurp (str (fs/path root rel)) :encoding "UTF-8"))

(defn- tool-json! [ctx root tool args]
  (when-not ((:which-fn ctx) tool)
    (throw (ex-info (str tool " is not installed") {})))
  ;; Linters exit non-zero when they find something, so only the output counts.
  (let [{:keys [exit out]} (spec/run ctx (into [((:which-fn ctx) tool)] args) {:dir root :timeout tool-seconds})]
    (or (state/parse-json out)
        (throw (ex-info (str tool " gave no data, exit " exit) {})))))
