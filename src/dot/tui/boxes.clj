(ns dot.tui.boxes
  "Lines, boxes and pills. Pure. A line is a vector of segments {:text :style :hit}, so that what is
   drawn and what a click reaches come from the same layout. Widths are terminal cells."
  (:require [clojure.string :as str]
            [dot.tui.theme :as theme]))

(declare seg cell-width cut edge)

(defn body-height
  "The lines left for a tab's content under the header and tabs, above the message and hints."
  [{:keys [height]}]
  (max 1 (- height 4)))

(defn boxed?
  "Whether a box of this many lines leaves enough room for its content."
  [height]
  (>= height 5))

(defn inner-height
  "The content lines of a box that fills height, or all of it when a box does not fit."
  [height]
  (if (boxed? height) (- height 2) height))

(defn seg
  ([text] {:text text})
  ([text style] {:text text :style style})
  ([text style target] {:text text :style style :hit target}))

(defn text-width [text]
  (reduce + 0 (map cell-width (.toArray (.codePoints ^String text)))))

(defn line-width [line]
  (reduce + 0 (map (comp text-width :text) line)))

(defn fit
  "Cut text to width cells, marking the cut."
  [width text]
  (if (> (text-width text) width)
    (str (cut (max 0 (dec width)) text) (when (pos? width) "…"))
    text))

(defn wrap
  "text as lines of at most width cells, broken between words where it can be."
  [width text]
  (reduce (fn [lines word]
            (let [joined (str (peek lines) " " word)]
              (if (and (seq lines) (<= (text-width joined) width))
                (conj (pop lines) joined)
                (conj lines (fit width word)))))
          []
          (str/split (str/trim (str text)) #"\s+")))

(defn clip
  "The line cut to width cells."
  [width line]
  (if (<= (line-width line) width)
    (vec line)
    (loop [[{:keys [text] :as segment} & more] line, left width, out []]
      (let [size (text-width text)]
        (if (< size left)
          (recur more (- left size) (conj out segment))
          (conj out (assoc segment :text (if (and (= size left) (empty? more))
                                           text
                                           (fit left (str text " "))))))))))

(defn pad
  "The line cut or filled to exactly width cells. The filling takes the style and target given."
  ([width line] (pad width line nil nil))
  ([width line style target]
   (let [line (clip width line)
         room (- width (line-width line))]
     (if (pos? room)
       (conj line (seg (str/join (repeat room " ")) style target))
       line))))

(defn highlight
  "The whole row in the cursor's style, out to width."
  [width line]
  (pad width (mapv #(assoc % :style :cursor) line) :cursor (:hit (first line))))

(defn window
  "The height lines to show so that line number at stays in view."
  [height at lines]
  (->> lines (drop (max 0 (- (inc at) height))) (take height) vec))

(defn box
  "content in a box of width and height cells, the title in its top border. A panel too small for a
   box is just the content; :stacked? boxes, which scroll as a whole, are always drawn."
  [screen {:keys [title footer width height active? stacked?]} content]
  (if-not (and (or stacked? (boxed? height)) (>= width 8))
    (mapv #(pad width %) (take height content))
    (let [{:keys [tl tr bl br v] :as chars} (theme/border screen active?)
          style (if active? :active :border)
          inner (- width 4)
          rows (take (- height 2) (concat content (repeat [])))]
      (vec (concat [(edge chars style width tl tr title :title)]
                   (for [row rows]
                     (vec (concat [(seg (str v " ") style)] (pad inner row) [(seg (str " " v) style)])))
                   [(edge chars style width bl br footer :dim)])))))

(defn beside
  "Two blocks of lines side by side, a column apart."
  [left right]
  (mapv (fn [a b] (vec (concat a [(seg " ")] b))) left right))

(defn centred
  "The block in the middle of width by height."
  [width height lines]
  (let [block (apply max 0 (map line-width lines))
        left (seg (str/join (repeat (max 0 (quot (- width block) 2)) " ")))]
    (vec (concat (repeat (max 0 (quot (- height (count lines)) 2)) [])
                 (map #(into [left] %) lines)))))

(defn pill
  "A rounded label of kind :tab-on, :tab-off, :button or :chip. Without colour it is bracketed, or
   padded for a tab that is not chosen."
  [{:keys [color?]} kind label target]
  (let [cap (keyword (str (name kind) "-cap"))
        [left right] (cond
                       color? ["▐" "▌"]
                       (= kind :tab-off) [" " " "]
                       :else ["[" "]"])]
    [(seg left cap target) (seg (str " " label " ") kind target) (seg right cap target)]))

(defn- edge
  "A top or bottom border with a label set into it."
  [{:keys [h]} style width left right label label-style]
  (let [label (when label (fit (- width 6) label))
        used (if label (+ (text-width label) 2) 0)
        rest (str/join (repeat (- width 3 used) h))]
    (if label
      [(seg (str left h " ") style) (seg label label-style) (seg (str " " rest right) style)]
      [(seg (str left h rest right) style)])))

(defn- cell-width
  "0 for marks that combine, 2 for East Asian wide characters and emoji, else 1."
  [code]
  (let [code (long code)]
    (cond
      (or (<= 0x0300 code 0x036F) (<= 0x200B code 0x200F) (<= 0xFE00 code 0xFE0F)) 0
      (or (<= 0x1100 code 0x115F) (<= 0x2E80 code 0xA4CF) (<= 0xAC00 code 0xD7A3)
          (<= 0xF900 code 0xFAFF) (<= 0xFE30 code 0xFE4F) (<= 0xFF00 code 0xFF60)
          (<= 0xFFE0 code 0xFFE6) (<= 0x1F300 code 0x1FAFF) (<= 0x20000 code 0x3FFFD)
          (contains? #{0x2705 0x274C 0x2728 0x26A1} code)) 2
      :else 1)))

(defn- cut
  "The longest prefix of text no wider than width."
  [width ^String text]
  (loop [end 0, used 0]
    (if (< end (count text))
      (let [code (.codePointAt text end)
            used (+ used (cell-width code))]
        (if (> used width)
          (subs text 0 end)
          (recur (+ end (Character/charCount code)) used)))
      text)))
