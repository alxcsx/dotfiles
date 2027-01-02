(ns dot.tui.markdown
  "A README as themed lines no wider than the panel, each a vector of {:text :style} segments. Pure.
   Covers what READMEs use; anything else stays as the text it is. Escape codes are stripped."
  (:require [clojure.string :as str]
            [dot.tui.ansi :as ansi]
            [dot.tui.boxes :as boxes]))

(declare blocks block-lines spans wrap chunks code-lines table-lines indented)

(defn render [text width]
  (let [width (max 2 width)]
    (->> (blocks (mapv ansi/strip (str/split-lines text)))
         (reduce (fn [[out previous] block]
                   (let [gap? (and previous (not= :item previous (:kind block)))]
                     [(into (cond-> out gap? (conj [])) (block-lines width block)) (:kind block)]))
                 [[] nil])
         first)))

(def ^:private fence #"^(\s*)(`{3,}|~{3,})[^`]*$")
(def ^:private heading #"^ {0,3}(#{1,6})(?:\s+(.*?))??(?:\s+#+)?\s*$")
(def ^:private thematic #"^ {0,3}([-*_])(?:\s*\1){2,}\s*$")
(def ^:private quoted #"^\s*>\s?(.*)$")
(def ^:private item #"^(\s*)([-*+]|\d{1,9}[.)])(?:\s+(.*))?$")
(def ^:private delimiter #"^\s*\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)*\|?\s*$")

(defn- leading [line]
  (count (re-find #"^ *" line)))

(defn- table-start? [[line following]]
  (boolean (and (str/includes? line "|") following (str/includes? following "|") (re-matches delimiter following))))

(defn- text-line?
  "Whether the first of lines carries on the paragraph or list item before it."
  [[line :as lines]]
  (and line
       (not (str/blank? line))
       (not-any? #(re-matches % line) [fence heading thematic quoted item])
       (not (table-start? lines))))

(defn- fenced
  "[block lines-left] for the code between a fence and its closing one, or the end."
  [[_ indent marks] lines]
  (let [closing (re-pattern (str "\\s*" (first marks) "{" (count marks) ",}\\s*"))
        [code left] (split-with #(not (re-matches closing %)) lines)
        margin (re-pattern (str "^ {0," (count indent) "}"))]
    [{:kind :code :indent (count indent) :lines (mapv #(str/replace-first % margin "") code)} (rest left)]))

(defn- cells [line]
  (->> (str/split (str/replace (str/trim line) #"^\||(?<!\\)\|$" "") #"(?<!\\)\|" -1)
       (mapv #(str/trim (str/replace % "\\|" "|")))))

(defn- depth
  "The indents of the list items open once one at indent starts."
  [open indent]
  (conj (vec (take-while #(< % indent) open)) indent))

(defn- blocks [lines]
  (loop [[line & more :as all] lines, open [], out []]
    (if-not line
      out
      (let [indent (leading line)
            in-list? (seq open)
            ;; A blank line keeps the list open, and so does anything indented under it.
            open* (if (zero? indent) [] open)]
        (if (str/blank? line)
          (recur more open out)
          (if-let [opening (re-matches fence line)]
            (let [[block left] (fenced opening more)]
              (recur left open* (conj out block)))
            (if-let [[_ marks title] (re-matches heading line)]
              (recur more [] (conj out {:kind :heading :level (count marks) :text (str title)}))
              (cond
                (re-matches thematic line)
                (recur more [] (conj out {:kind :rule}))

                (table-start? all)
                (let [[rows left] (split-with #(str/includes? % "|") (rest more))]
                  (recur left open* (conj out {:kind :table :head (cells line) :rows (mapv cells rows)})))

                (re-matches quoted line)
                (let [[quote-lines left] (split-with #(re-matches quoted %) all)]
                  (recur left open*
                         (conj out {:kind :quote :lines (mapv #(second (re-matches quoted %)) quote-lines)})))

                (re-matches item line)
                (let [[_ _ marker text] (re-matches item line)
                      open (depth open indent)
                      [tail left] (loop [tail [], left more]
                                    (if (text-line? left)
                                      (recur (conj tail (str/trim (first left))) (rest left))
                                      [tail left]))]
                  (recur left open (conj out {:kind :item
                                              :indent (* 2 (dec (count open)))
                                              :marker (if (re-find #"\d" marker) (str marker " ") "• ")
                                              :text (str/join " " (cons (str text) tail))})))

                (and (>= indent 4) (not in-list?))
                (let [[code left] (split-with #(>= (leading %) 4) all)]
                  (recur left [] (conj out {:kind :code :indent 0 :lines (mapv #(subs % 4) code)})))

                :else
                (let [[tail left] (loop [tail [(str/trim line)], left more]
                                    (if (text-line? left)
                                      (recur (conj tail (str/trim (first left))) (rest left))
                                      [tail left]))]
                  (recur left open* (conj out {:kind :paragraph
                                               :indent (if (seq open*) (* 2 (count open*)) 0)
                                               :text (str/join " " tail)})))))))))))

(defn- block-lines [width {:keys [kind indent level text marker lines head rows]}]
  (let [margin (min (or indent 0) (quot width 3))]
    (case kind
      :heading (let [style (if (< level 3) :md-title :md-heading)]
                 (wrap width (into [{:text (str (str/join (repeat level "#")) " ") :style style}] (spans style text))))
      :paragraph (indented margin (wrap (- width margin) (spans nil text)))
      :item (let [hang (+ margin (count marker))]
              (if (< hang width)
                (let [[head-line & tail] (or (seq (wrap (- width hang) (spans nil text))) [[]])]
                  (into [(into (cond-> [] (pos? margin) (conj {:text (str/join (repeat margin " "))}))
                               (cons {:text marker :style :md-marker} head-line))]
                        (indented hang tail)))
                (wrap width (spans nil (str marker text)))))
      :code (indented margin (code-lines (- width margin) lines))
      :quote (mapv #(into [{:text "│ " :style :md-rule}] %) (render (str/join "\n" lines) (- width 2)))
      :rule [[{:text (str/join (repeat width "─")) :style :md-rule}]]
      :table (table-lines width head rows))))

(defn- indented [n lines]
  (if (pos? n)
    (mapv #(into [{:text (str/join (repeat n " "))}] %) lines)
    (vec lines)))

(def ^:private inline
  "An escape, a code span, a link or image, an address in angle brackets, bold, then italic."
  (re-pattern (str "\\\\([\\\\`*_{}\\[\\]()<>#+.!|-])"
                   "|(?<!`)(`+)(?!`)(.+?)(?<!`)\\2(?!`)"
                   "|!?\\[((?:[^\\[\\]]|\\[[^\\[\\]]*\\])*)\\]\\(\\s*<?((?:[^()\\s>]|\\([^()\\s]*\\))*)>?(?:\\s+\"[^\"]*\")?\\s*\\)"
                   "|<((?:https?://|mailto:)[^>\\s]+)>"
                   "|\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*"
                   "|(?<![\\p{L}\\p{N}_])__(?=\\S)(.+?)(?<=\\S)__(?![\\p{L}\\p{N}_])"
                   "|\\*(?=[^\\s*])(.+?)(?<=[^\\s*])\\*"
                   "|(?<![\\p{L}\\p{N}_])_(?=[^\\s_])(.+?)(?<=[^\\s_])_(?![\\p{L}\\p{N}_])")))

(defn- spans
  "text as segments, what has no style of its own taking style."
  [style text]
  (let [matcher (re-matcher inline text)
        plain (fn [out from to] (cond-> out (< from to) (conj {:text (subs text from to) :style style})))]
    (loop [at 0, out []]
      (if-not (.find matcher)
        (plain out at (count text))
        (let [[_ escaped _ code label address auto bold bold2 italic italic2] (re-groups matcher)
              start (.start matcher)
              end (.end matcher)
              found (cond
                      escaped [{:text escaped :style style}]
                      code [{:text (if (re-matches #" .*[^ ].* " code) (subs code 1 (dec (count code))) code)
                             :style :md-code}]
                      address (cond
                                (contains? #{"" address} label) [{:text address :style :md-link}]
                                (= "" address) (spans :md-link-text label)
                                :else (concat (spans :md-link-text label)
                                              [{:text " (" :style style} {:text address :style :md-link}
                                               {:text ")" :style style}]))
                      auto [{:text auto :style :md-link}]
                      (or bold bold2) (spans :md-bold (or bold bold2))
                      :else (spans :md-italic (or italic italic2)))]
          (recur (long end) (into (plain out at start) found)))))))

(defn- words
  "segments split at spaces into words, each the segments it is made of."
  [segments]
  (->> (for [{:keys [text style]} segments
             part (re-seq #"\s+|\S+" text)]
         {:text part :style style})
       (partition-by #(str/blank? (:text %)))
       (remove #(str/blank? (:text (first %))))))

(defn- wrap
  "segments as lines of at most width cells, broken between words, and inside one only when it is
   wider than a line."
  [width segments]
  (->> (words segments)
       (reduce (fn [lines word]
                 (let [line (peek lines)
                       size (boxes/line-width word)]
                   (cond
                     (and line (<= (+ (boxes/line-width line) 1 size) width))
                     (let [style (:style (peek line))]
                       (conj (pop lines) (into (conj line {:text " " :style (when (= style (:style (first word))) style)})
                                               word)))
                     (<= size width) (conj lines (vec word))
                     :else (into lines (chunks width word)))))
               [])))

(defn- chunks
  "The segments cut into lines of width cells, losing nothing."
  [width segments]
  (->> (for [{:keys [text style]} segments
             character (re-seq #"(?s)." text)]
         {:text character :style style})
       (reduce (fn [[lines used] piece]
                 (let [size (boxes/text-width (:text piece))]
                   (if (and (seq lines) (<= (+ used size) width))
                     [(conj (pop lines) (conj (peek lines) piece)) (+ used size)]
                     [(conj lines [piece]) size])))
               [[] 0])
       first
       (mapv (fn [line]
               (mapv (fn [run] {:text (str/join (map :text run)) :style (:style (first run))})
                     (partition-by :style line))))))

(defn- code-lines
  "Code set in by two cells. A line too long is continued under a mark, at a space where it has one."
  [width lines]
  (let [room (max 1 (- width 2))]
    (vec (for [line lines
               [index piece] (map-indexed vector
                                          (loop [text line, out []]
                                            (if (<= (boxes/text-width text) room)
                                              (conj out text)
                                              (let [head (:text (ffirst (chunks room [{:text text}])))
                                                    space (str/last-index-of head " ")
                                                    size (if (and space (> space (quot room 2))) (inc space) (count head))]
                                                (recur (subs text size) (conj out (subs text 0 size)))))))]
           [{:text (if (zero? index) "  " "↳ ") :style :md-rule} {:text piece :style :md-block}]))))

(defn- column-widths
  "The natural widths, the widest narrowed until the row fits; nil when columns would get too narrow
   to read."
  [width natural]
  (let [room (- width (* 3 (dec (count natural))))]
    (loop [widths natural]
      (if (<= (reduce + widths) room)
        widths
        (let [widest (apply max widths)]
          (when (> widest 10)
            (recur (assoc widths (.indexOf ^java.util.List widths widest) (dec widest)))))))))

(defn- grid-row [widths row]
  (let [columns (mapv wrap widths row)]
    (for [n (range (apply max 1 (map count columns)))]
      (vec (apply concat
                  (interpose [{:text " │ " :style :md-rule}]
                             (map (fn [column size]
                                    (let [line (get column n [])]
                                      (conj line {:text (str/join (repeat (- size (boxes/line-width line)) " "))})))
                                  columns widths)))))))

(defn- table-lines
  "A grid, or where that does not fit, each row as its \"heading: value\" lines."
  [width head rows]
  (let [size (apply max (map count (cons head rows)))
        full (fn [style row] (mapv #(spans style (get row % "")) (range size)))
        header (full :md-bold head)
        body (mapv #(full nil %) rows)
        natural (apply mapv (fn [& column] (apply max 1 (map boxes/line-width column))) header body)]
    (if-let [widths (column-widths width natural)]
      (vec (concat (grid-row widths header)
                   [[{:text (str/join "─┼─" (map #(str/join (repeat % "─")) widths)) :style :md-rule}]]
                   (mapcat #(grid-row widths %) body)))
      (vec (if (empty? body)
             (mapcat #(wrap width %) header)
             (for [row body
                   [column label value] (map vector (range) header row)
                   :let [margin (if (zero? column) 0 2)]
                   line (indented margin (wrap (- width margin)
                                               (concat (when (seq label) (conj (vec label) {:text ": "}))
                                                       value)))]
               line))))))
