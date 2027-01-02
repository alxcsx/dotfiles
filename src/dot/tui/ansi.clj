(ns dot.tui.ansi
  "Text printed by other programs, made safe to draw: only colour and text attribute codes survive,
   and they become segment styles, so the text that is measured and clipped holds no escapes. Pure."
  (:require [clojure.string :as str]))

(declare apply-code codes sgr-of coded)

(def ^:private tokens
  "A control or string sequence, any other escape, a control character, or a run of plain text."
  (re-pattern (str "\u001b(?:\\[[0-?]*[ -/]*[@-~]|[\\]PX^_][^\u0007\u001b]*(?:\u0007|\u001b\\\\)?|[ -/]*[0-~])?"
                   "|[\\x00-\\x1f\\x7f-\\x9f]"
                   "|[^\\x00-\\x1f\\x7f-\\x9f]+")))

(defn runs
  "[segments state]: one line as {:text} or {:text :style {:sgr}} pieces, and the colours still open
   at its end. state holds those open where it starts."
  ([line] (runs {} line))
  ([state line]
   (reduce (fn [[out state] token]
             (if-let [[_ params] (re-matches #"\u001b\[([0-9;:]*)m" token)]
               [out (reduce apply-code state (codes params))]
               (if (re-find #"^[\x00-\x1f\x7f-\x9f]" token)
                 [out state]
                 (let [style (some->> (sgr-of state) (hash-map :sgr))
                       previous (peek out)]
                   [(if (and previous (= style (:style previous)))
                      (conj (pop out) (update previous :text str token))
                      (conj out (cond-> {:text token} style (assoc :style style))))
                    state]))))
           [[] (or state {})]
           (re-seq tokens (str/replace line "\t" "    ")))))

(defn sanitise
  "[line state]: the line with its colour codes only, complete in itself."
  [state line]
  (let [[segments state] (runs state line)]
    [(str/join (map coded segments)) state]))

(defn strip
  "The plain text."
  [line]
  (str/join (map :text (first (runs line)))))

(defn mark
  "segments with the characters of every [from to] range drawn in style."
  [segments ranges style]
  (loop [[{:keys [text] :as segment} & more] segments, at 0, out []]
    (if-not segment
      out
      (let [end (+ at (count text))
            cuts (->> (apply concat ranges) (filter #(< at % end)) (concat [at end]) sort distinct)]
        (recur more end
               (into out (for [[from to] (partition 2 1 cuts)
                               :let [inside? (some (fn [[a b]] (and (<= a from) (< from b))) ranges)
                                     piece (assoc segment :text (subs text (- from at) (- to at)))]]
                           (if inside? (assoc piece :style style) piece))))))))

(defn- coded [{:keys [text style]}]
  (if style (str "\u001b[" (:sgr style) "m" text "\u001b[0m") text))

(defn- codes
  "The parameters of a colour sequence as codes, an extended colour being one code."
  [params]
  (loop [[n & more :as all] (map #(if (= % "") 0 (or (parse-long %) -1))
                                 (str/split (str/replace params "::" ":") #"[;:]" -1))
         out []]
    (if-not n
      out
      (if (#{38 48} n)
        (let [size ({5 3 2 5} (first more))
              group (when size (take size all))]
          (if (and size (= size (count group)) (every? #(<= 0 % 255) (drop 2 group)))
            (recur (drop size all) (conj out (vec group)))
            out))
        (recur more (conj out [n]))))))

(defn- apply-code
  "Anything that is not a colour, bold, dim, italic, underline, strike or their end is dropped."
  [state [n :as code]]
  (let [value (str/join ";" code)]
    (cond
      (= n 0) {}
      (= n 1) (assoc state :bold value)
      (= n 2) (assoc state :dim value)
      (= n 3) (assoc state :italic value)
      (= n 4) (assoc state :underline value)
      (= n 9) (assoc state :strike value)
      (= n 22) (dissoc state :bold :dim)
      (= n 23) (dissoc state :italic)
      (= n 24) (dissoc state :underline)
      (= n 29) (dissoc state :strike)
      (or (<= 30 n 38) (<= 90 n 97)) (assoc state :fg value)
      (= n 39) (dissoc state :fg)
      (or (<= 40 n 48) (<= 100 n 107)) (assoc state :bg value)
      (= n 49) (dissoc state :bg)
      :else state)))

(defn- sgr-of [state]
  (when (seq state)
    (str/join ";" (keep state [:bold :dim :italic :underline :strike :fg :bg]))))
