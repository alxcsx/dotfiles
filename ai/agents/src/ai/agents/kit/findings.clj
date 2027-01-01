(ns ai.agents.kit.findings
  "The map check: an architect report must rest on a fresh map, real places and names that exist."
  (:require [ai.agents.kit.map :as repo-map]
            [ai.agents.kit.support :as support]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare parse finding-problems doc-problems problem)

(def ^:private findings-file ".agents/map/findings.md")
(def ^:private doc-file "ARCHITECTURE.md")
(def ^:private max-findings 10)
(def ^:private kinds #{"simplify" "split" "merge" "extract" "standalone" "boundary" "explain"})
(def ^:private required ["where" "symptom" "cause" "consequence" "fix" "gain" "effort"])

(defn check
  "Check registry entry for 'map'."
  [{:keys [root ctx]}]
  (let [root (str root)
        mapped (get (state/read-json (state/join-path (repo-map/directory root) "map.json")) "hashes")
        findings-path (fs/path root findings-file)
        findings (when (fs/regular-file? findings-path) (slurp (str findings-path)))
        parsed (parse findings)]
    (vec
     (concat
      (cond
        (nil? mapped) [(problem "missing" ".agents/map/map.json" "no map; run `agent-kit map`")]
        (not= mapped (repo-map/source-hashes ctx root))
        [(problem "stale" ".agents/map/map.json" "the code changed after the map; run `agent-kit map` and re-read what it lists")])
      (cond
        (nil? findings) [(problem "no-findings" findings-file "write the findings here, or `No findings.`")]
        (and (empty? parsed) (not (str/includes? findings "No findings.")))
        [(problem "no-findings" findings-file "no `## <n>. <kind>: <title>` heading; write `No findings.` when there are none")])
      (when (> (count parsed) max-findings)
        [(problem "too-many" findings-file (str (count parsed) " findings; keep the best " max-findings))])
      (mapcat #(finding-problems root %) parsed)
      (doc-problems ctx root)))))

(defn parse
  "Findings [{:line :kind :title :fields}] from `## 1. merge: title` headings and `- name: text` lines."
  [markdown]
  (reduce (fn [found [n line]]
            (if-let [[_ kind title] (re-find #"^##\s+\d+\.\s+(\S+):\s+(.+)$" line)]
              (conj found {:line n :kind kind :title title :fields {}})
              (if-let [[_ field content] (when (seq found) (re-find #"^-\s+([a-z]+):\s*(.*)$" line))]
                (assoc-in found [(dec (count found)) :fields field] (str/trim content))
                found)))
          []
          (map-indexed (fn [i line] [(inc i) line]) (text/split-lines-or-empty (or markdown "")))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- problem [kind where message]
  {:id (str "map:" kind) :where where :message message})

(defn- places
  "Distinct [path line] references in `s`."
  [s]
  (distinct (for [[_ path line] (support/file-refs (str/replace (or s "") "`" " "))]
              [(str/replace path #"^\./" "") (parse-long line)])))

(defn- real-place? [root [path line]]
  (let [file (fs/path root path)]
    (and (fs/regular-file? file)
         (<= 1 line (count (text/split-lines-or-empty (slurp (str file))))))))

(defn- finding-problems [root {:keys [line kind title fields]}]
  (let [where (str findings-file ":" line)
        fail (fn [what message] (problem (str what ":" line) where (str title ": " message)))
        missing (remove #(value/present (get fields %)) required)
        found (places (get fields "where"))
        callers (places (get fields "callers"))
        unreal (remove #(real-place? root %) (concat found callers))]
    (cond-> []
      (not (kinds kind))
      (conj (fail "kind" (str "unknown kind '" kind "' (use " (str/join ", " (sort kinds)) ")")))

      (seq missing)
      (conj (fail "fields" (str "missing " (str/join ", " missing))))

      (empty? found)
      (conj (fail "where" "`where` needs a file:line"))

      (seq unreal)
      (conj (fail "place" (str "no such place: " (str/join ", " (map #(str/join ":" %) unreal)))))

      (and (= "merge" kind) (< (count found) 2))
      (conj (fail "merge" "a duplicate needs two real places in `where`"))

      (and (= "extract" kind) (< (count callers) 2))
      (conj (fail "extract" "an extraction needs two real callers in `callers` (or kind `standalone` for an app of its own)")))))

(defn- doc-names
  "[line name] of each single-word code span outside code fences."
  [markdown]
  (->> (text/split-lines-or-empty markdown)
       (map-indexed (fn [i line] [(inc i) line]))
       (reduce (fn [[fenced? found] [n line]]
                 (cond
                   (re-find #"^\s*(?:```|~~~)" line) [(not fenced?) found]
                   fenced? [true found]
                   :else [false (into found (for [[_ span] (re-seq #"`([^`\s]+)`" line)] [n span]))]))
               [false []])
       second))

(defn- in-code? [ctx root span]
  (let [clean (-> span (str/replace #"^\./" "") (str/replace #":\d+(?:-\d+)?$" "") (str/replace #"(?<=.)/$" ""))
        written? (fn [s]
                   ;; 1 means "not found"; any other failure proves nothing.
                   (not= 1 (:exit (support/run ctx ["git" "-C" root "grep" "--untracked" "-q" "-I" "-F" "-e" s
                                                    "--" "." (str ":!" doc-file)]))))]
    (or (fs/exists? (fs/path root clean))
        (written? clean)
        (let [[_ space member] (re-matches #"([^/]+)/([^/]+)" clean)]
          (and space (not (fs/extension clean)) (written? space) (written? member))))))

(defn- doc-problems [ctx root]
  (let [path (fs/path root doc-file)]
    (if-not (fs/regular-file? path)
      [(problem "no-doc" doc-file "draft the newcomer document here")]
      (for [[n span] (doc-names (slurp (str path)))
            ;; Placeholders, globs, variables and paths outside the repository are not names in the code.
            :when (not (re-find #"[<>*$]|^[~/]|://" span))
            :when (not (in-code? ctx root span))]
        (problem (str "name:" span) (str doc-file ":" n) (str "`" span "` is not in the code"))))))
