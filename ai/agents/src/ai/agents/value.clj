(ns ai.agents.value
  "Handle numeric and text values without coercing missing or ill-typed data."
  (:require [clojure.string :as str])
  (:import [java.math BigDecimal RoundingMode]))

(defn round
  "Round a number with HALF_EVEN, optionally to ndigits decimal places."
  ([x]
   (if (integer? x)
     x
     (.longValue (.setScale (BigDecimal. (double x)) 0 RoundingMode/HALF_EVEN))))
  ([x ndigits]
   (let [n (int ndigits)]
     (if (and (integer? x) (>= n 0))
       x
       (let [scaled (.setScale (BigDecimal. (double x)) n RoundingMode/HALF_EVEN)]
         (if (>= n 0)
           (.doubleValue scaled)
           (.longValue scaled)))))))

(defn sum
  "Sum only numeric values; return zero when none are present."
  [values]
  (transduce (filter number?) + values))

(defn div-floor
  "Integer floor division of a by b."
  [a b]
  (let [q (quot a b) r (rem a b)]
    (if (and (neg? r) (pos? b)) (dec q) q)))

(defn present
  "Return a non-blank string unchanged, or nil."
  [v]
  (when (and (string? v) (not (str/blank? v))) v))
