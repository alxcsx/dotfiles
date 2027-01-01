(ns ai.agents.kit.refs.common
  "Shared design log paths, constants and image similarity helpers."
  (:require [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs])
  (:import [java.util Random]))

(def likeness-limit
  "Maximum absolute Pearson correlation (32x32 greyscale) between two pages that are
  still 'different enough'. Measured on real pages: example.com vs example.org
  (same layout, different brand) 1.000; example.com vs iana.org 0.106; two local
  layouts 0.087; a minor text edit 1.000; inverted colours 0.999."
  0.90)

(def grid-size 32)
(def desktop-size {:width 1440 :height 900})
(def phone-size {:width 390 :height 844 :mobile? true})
(def slides-size {:width 1920 :height 1080})

(def axes
  "Design axes; the script, not the model, picks one value per axis."
  [[:layout ["asymmetric split" "single measure" "overlapping bands" "sidebar rail"
             "horizontal sequence" "dense grid" "editorial column" "diagonal flow"]]
   [:type ["grotesk sans" "humanist serif" "transitional serif" "geometric sans"
           "monospace-led" "condensed display" "rounded sans" "slab serif"]]
   [:colour ["warm paper and ink" "high-contrast black and white with one signal"
             "muted earth" "cool neutral with vivid accent" "duotone"
             "monochrome with texture" "low saturation pastel" "dark field"]]
   [:density ["airy" "compact" "dense table" "sparse with large type" "layered"]]
   [:media ["large hero image" "small inline illustrations" "iconographic"
            "no image, texture only" "data visualisation" "motion-led intro"]]])

(def axis-names
  (set (map (comp name first) axes)))

(defn directory [env]
  (state/join-path (state/data-home env) "agent-designs"))

(defn log-path [env]
  (state/join-path (directory env) "designs.jsonl"))

(defn read-log [env]
  (state/read-journal (log-path env)))

(defn append! [env entry]
  (fs/create-dirs (directory env))
  (state/append-jsonl! (log-path env) entry))

(defn now [ctx]
  (if (:now-fn ctx) ((:now-fn ctx)) (proc/now-seconds)))

(defn token [ctx n]
  (if (:token-hex ctx)
    ((:token-hex ctx) n)
    (let [sb (StringBuilder.)
          rng (Random.)]
      (dotimes [_ n] (.append sb (format "%x" (.nextInt rng 16))))
      (str sb))))

(defn project-root [ctx root]
  (str (state/resolve-path* (or root (spec/project-root ctx)))))

(defn grayscale-grid
  "32x32 greyscale pixels (0-255) of `png` via magick, or nil on failure."
  [ctx png]
  (let [res (spec/run-bytes ctx ["magick" (str png) "-colorspace" "Gray"
                                 "-resize" (str grid-size "x" grid-size "!")
                                 "-depth" "8" "gray:-"])
        expected (* grid-size grid-size)]
    (when (and (zero? (:exit res))
               (>= (alength ^bytes (:out res)) expected))
      (let [raw ^bytes (:out res)]
        (vec (map #(bit-and (aget raw %) 0xff) (range expected)))))))

(defn correlation
  "Pearson correlation of two equal-length numeric sequences (0.0 for constants)."
  [xs ys]
  (let [n (count xs)
        mx (/ (double (reduce + 0 xs)) n)
        my (/ (double (reduce + 0 ys)) n)
        [sxy sxx syy]
        (reduce (fn [[a b c] [x y]]
                  (let [dx (- x mx) dy (- y my)]
                    [(+ a (* dx dy)) (+ b (* dx dx)) (+ c (* dy dy))]))
                [0.0 0.0 0.0]
                (map vector xs ys))]
    (if (or (zero? sxx) (zero? syy))
      0.0
      (/ sxy (Math/sqrt (* sxx syy))))))

(defn similarity
  "Absolute Pearson correlation (either polarity) of two PNGs, or nil."
  [ctx a b]
  (when (and a b (fs/regular-file? a) (fs/regular-file? b))
    (let [ga (grayscale-grid ctx a)
          gb (grayscale-grid ctx b)]
      (when (and ga gb)
        (Math/abs (double (correlation ga gb)))))))

(defn formatter [value]
  (if (number? value) (format "%.3f" (double value)) "n/a"))
