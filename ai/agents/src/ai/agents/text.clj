(ns ai.agents.text
  "Unicode text helpers shared by the agent tools."
  (:require [ai.agents.state :as state]
            [clojure.string :as str]))

(declare edge-whitespace word-pattern line-break non-printable repr-special)

(defn trim-whitespace [s]
  (str/replace (or s "") edge-whitespace ""))

(defn code-point-count [^String s]
  (if s (.codePointCount s 0 (.length s)) 0))

(defn slice-code-points [^String s start end]
  (if s
    (let [n (code-point-count s)
          a (max 0 (min start n))
          b (max a (min end n))
          offset (.offsetByCodePoints s 0 a)]
      (subs s offset (.offsetByCodePoints s offset (- b a))))
    ""))

(defn split-whitespace [s]
  (vec (re-seq word-pattern (or s ""))))

(defn split-words
  "Split on runs of whitespace, dropping leading and trailing whitespace."
  [s]
  (let [t (trim-whitespace s)]
    (if (empty? t) [] (vec (remove empty? (str/split t #"\s+"))))))

(defn split-lines-or-empty
  "Split on Unicode line boundaries without adding a line after a final break."
  [s]
  (let [lines (str/split (or s "") line-break -1)]
    (if (= "" (peek lines)) (pop lines) lines)))

(defn first-n
  "First n UTF-16 code units of the value's display text."
  [s n]
  (let [s (state/value-text s)]
    (if (> (count s) n) (subs s 0 n) s)))

(defn pad-right
  "Pad the value's display text on the right with spaces to width."
  [s width]
  (let [s (state/value-text s)
        n (count s)]
    (if (>= n width) s (str s (apply str (repeat (- width n) \space))))))

(defn norm-space
  "Collapse runs of whitespace in the value's display text to single spaces."
  [s]
  (str/join " " (remove str/blank? (str/split (state/value-text s) #"(?U)\s+"))))

(defn printable-text? [s]
  (not (re-find non-printable (or s ""))))

(defn value-repr
  "Quote and escape a string for the CLI's existing diagnostic format."
  [^String s]
  (let [quote (if (and (str/includes? s "'") (not (str/includes? s "\""))) "\"" "'")]
    (str quote
         (str/replace s repr-special
                      (fn [^String c]
                        (cond
                          (or (= c quote) (= c "\\")) (str "\\" c)
                          (= c "'") c
                          (= c "\"") c
                          (= c "\n") "\\n"
                          (= c "\r") "\\r"
                          (= c "\t") "\\t"
                          :else (let [cp (.codePointAt c 0)]
                                  (format (cond
                                            (< cp 0x100) "\\x%02x"
                                            (< cp 0x10000) "\\u%04x"
                                            :else "\\U%08x")
                                          cp)))))
         quote)))

(def ^:private whitespace-class "\\p{javaWhitespace}\\p{javaSpaceChar}\\x1c-\\x1f\\x85")
(def ^:private edge-whitespace
  (let [ws (str "[" whitespace-class "]")]
    (re-pattern (str "\\A" ws "++|(?<!" ws ")" ws "++\\z"))))
(def ^:private word-pattern (re-pattern (str "[^" whitespace-class "]++")))
(def ^:private line-break #"\r\n|[\n\r\x0b\x0c\x1c-\x1e\x85\u2028\u2029]")
(def ^:private non-printable #"[\p{C}\p{Z}&&[^ ]]")
(def ^:private repr-special #"['\x22\\]|[\p{C}\p{Z}&&[^ ]]")
