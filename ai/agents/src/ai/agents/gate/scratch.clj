(ns ai.agents.gate.scratch
  "Recognizes shell commands that recursively delete only temporary folders of a
  sandboxed child, whose /tmp is private. Whatever is not provably that is refused,
  so the command goes to review as before."
  (:require [ai.agents.scope :as scope]
            [ai.agents.value :as value]
            [clojure.string :as str]))

(declare nodes calls literal rm-target? fresh-dirs leading-calls rebound? mktemp-dir?)

(def ^:private rm-word-re #"(?<![\w-])rm(?![\w-])")
(def ^:private recursive-re #"-[a-zA-Z]*[rR][a-zA-Z]*|--recursive")
(def ^:private flag-re #"-[a-zA-Z]+|--recursive|--force|--")
;; One component only: a deeper path could pass through a symlink to somewhere else.
(def ^:private tmp-entry-re #"/tmp/(?!\.\.?$)[A-Za-z0-9._-]+")
(def ^:private rebinding-commands #{"eval" "source" "." "alias" "trap"})

(defn own-cleanup?
  "Whether every recursive rm in the parsed command `ast` of text `cmd` deletes only
  entries directly in /tmp or folders that the same command made with `mktemp -d`."
  [env cmd ast]
  (boolean
   (when (and ast (value/present (get env "ASK_OUTBOX")))
     (let [all (nodes ast)
           found (calls all)
           rms (filter #(= "rm" (first (:words %))) found)
           fresh (fresh-dirs ast all)]
       (and (seq rms)
            ;; An rm outside a plain call (xargs, sh -c, a heredoc, a trap) is not understood.
            (= (count rms) (count (re-seq rm-word-re cmd)))
            (not-any? #(= "FuncDecl" (get % "Type")) all)
            (not-any? (comp rebinding-commands first :words) found)
            (every? (fn [{:keys [args words offset]}]
                      (let [targets (keep (fn [[arg word]] (when-not (and word (re-matches flag-re word)) arg))
                                          (map vector (rest args) (rest words)))]
                        (or (not-any? #(and % (re-matches recursive-re %)) words)
                            (and (seq targets) (every? #(rm-target? env fresh offset %) targets)))))
                    rms))))))

(defn- rm-target? [env fresh offset arg]
  (if-let [path (literal arg)]
    (and (re-matches tmp-entry-re path)
         (not-any? #(some-> (value/present (get env %)) (scope/within path))
                   ["ASK_WORKSPACE" "ASK_BASE" "ASK_OUTBOX"]))
    ;; Only a quoted "$name": unquoted it may split, and with a suffix an empty value would reach /.
    (let [[quoted & more] (get arg "Parts")
          [param & others] (get quoted "Parts")
          made-at (get fresh (get-in param ["Param" "Value"]))]
      (and (nil? more) (nil? others)
           (= "DblQuoted" (get quoted "Type")) (= "ParamExp" (get param "Type"))
           (every? #{"Type" "Pos" "End" "Dollar" "Rbrace" "Short" "Param"} (keys param))
           made-at (< made-at offset)))))

(defn- fresh-dirs
  "Variables that always hold a folder made by mktemp, as {name offset}: set once,
  by a statement that runs first and in this shell."
  [ast all]
  (into {}
        (for [call (mapcat leading-calls (get ast "Stmts"))
              :when (empty? (get call "Args"))
              assign (get call "Assigns")
              :let [name (get-in assign ["Name" "Value"])]
              :when (and (mktemp-dir? assign) (not (rebound? all name)))]
          [name (get-in assign ["Pos" "Offset"] 0)])))

(defn- leading-calls
  "The call that a top-level statement always runs, in the shell itself."
  [stmt]
  (when-not (get stmt "Background")
    (let [cmd (get stmt "Cmd")]
      (case (get cmd "Type")
        "CallExpr" [cmd]
        "BinaryCmd" (when (#{"&&" "||"} (get cmd "Op")) (recur (get cmd "X")))
        nil))))

(defn- rebound? [all name]
  (or (not= 1 (count (filter #(= name (get-in % ["Name" "Value"])) all)))
      ;; `read d`, `printf -v d` and `((d=1))` name it as plain text.
      (some #(and (#{"Lit" "SglQuoted"} (get % "Type")) (#{name (str "-v" name)} (get % "Value"))) all)
      (some #(and (= "ParamExp" (get % "Type")) (= name (get-in % ["Param" "Value"])) (get % "Exp")) all)))

(defn- mktemp-dir? [assign]
  (let [parts (get-in assign ["Value" "Parts"])
        parts (if (and (= 1 (count parts)) (= "DblQuoted" (get (first parts) "Type"))) (get (first parts) "Parts") parts)
        part (first parts)
        stmts (get part "Stmts")
        cmd (get (first stmts) "Cmd")
        [binary & words] (map literal (get cmd "Args"))]
    (and (= 1 (count parts)) (= 1 (count stmts))
         (= "CmdSubst" (get part "Type")) (= "CallExpr" (get cmd "Type"))
         (not-any? #(get assign %) ["Append" "Index" "Naked"])
         (not (get (first stmts) "Background"))
         (= "mktemp" binary)
         (some #{"-d"} words)
         ;; A template with a path, or a bare one without -t, makes the folder outside /tmp.
         (every? #(and % (or (#{"-d" "-t"} %)
                             (re-matches tmp-entry-re %)
                             (and (some #{"-t"} words) (re-matches #"[A-Za-z0-9_][A-Za-z0-9._-]*" %))))
                 words))))

(defn- calls [all]
  (for [node all
        :when (= "CallExpr" (get node "Type"))
        :let [args (get node "Args")]
        :when (seq args)]
    {:args args :words (map literal args) :offset (get-in node ["Pos" "Offset"] 0)}))

(defn- literal
  "The text of a word without expansions or escapes, else nil."
  [word]
  (let [text (fn text [part]
               (case (get part "Type")
                 "Lit" (get part "Value")
                 "SglQuoted" (when-not (get part "Dollar") (get part "Value" ""))
                 "DblQuoted" (let [inner (map text (get part "Parts"))] (when (every? some? inner) (apply str inner)))
                 nil))
        parts (map text (get word "Parts"))]
    (when (and (every? some? parts) (not-any? #(str/includes? % "\\") parts))
      (apply str parts))))

(defn- nodes [ast]
  (filter map? (tree-seq #(or (map? %) (sequential? %)) #(if (map? %) (vals %) %) ast)))
