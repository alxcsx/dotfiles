(ns dot.tui.view.run
  "The running or finished install, after nala: a table of the modules, the progress bar with the
   current step, and a summary. Pure."
  (:require [clojure.string :as str]
            [dot.tui.boxes :as boxes]
            [dot.tui.state :as state]
            [dot.tui.theme :as theme]))

(declare module-states table progress-bar clock summary)

(def ^:private words
  {:running ["▶ running" :warn]
   :done ["✓ done" :ok]
   :failed ["✗ failed" :error]
   :pending ["○ pending" :dim]
   :skipped ["– skipped" :sub]})

(defn lines
  "The table takes the room left over; progress, the summary and Close are never pushed out."
  [{{:keys [status exit done total module step line elapsed] :or {done 0 total 0}} :run
    :keys [width dry-run?] :as screen}]
  (let [height (boxes/body-height screen)
        finished? (= status :done)
        total (max done total)
        ;; The step counted last is still running.
        completed (cond
                    (not finished?) (max 0 (dec done))
                    (zero? exit) total
                    :else done)
        title (cond
                (not finished?) (if dry-run? "Dry run…" "Installing…")
                (zero? exit) "Finished"
                :else (str "Failed (exit " exit ")"))
        states (module-states screen)
        room (if (boxes/boxed? height) (- width 4) width)
        progress [(conj (progress-bar screen room completed total)
                        (boxes/seg (if elapsed (str "  " (clock elapsed)) "") :dim))
                  [(boxes/seg (if step (str module ": " step) "Preparing…") :bold)]
                  [(boxes/seg (str "  " line) :dim)]]
        bottom (if finished?
                 (conj (vec (take 1 progress))
                       (summary states elapsed)
                       (boxes/pill screen :button "Close" [:button :close]))
                 progress)
        style (cond (not finished?) :warn (zero? exit) :ok :else :error)
        boxed-bottom (if (boxes/boxed? height)
                       (boxes/box screen {:title title :width width :height 5 :active? true} bottom)
                       (into [[(boxes/seg title style)]] bottom))
        left (- height (count boxed-bottom))]
    (vec (concat (when (and (>= left 4) (seq states))
                   (table screen states (min left (+ 3 (count states)))))
                 boxed-bottom))))

(defn- module-states
  "Each module being installed with where it stands. Modules run in order, so the one named last
   splits the done from the pending."
  [{{:keys [status exit module order]} :run :as screen}]
  (let [order (vec (or (seq order) (state/ticked-modules screen)))
        at (.indexOf order module)
        finished? (= status :done)]
    (vec (map-indexed (fn [n name]
                        [name (cond
                                (and finished? (zero? exit)) :done
                                (< n at) :done
                                (= n at) (if finished? :failed :running)
                                finished? :skipped
                                :else :pending)])
                      order))))

(defn- table [{:keys [width] :as screen} states height]
  (let [inner (- height 2)
        column (max 1 (- width 4 12))
        row (fn [name [word style]]
              (let [shown (boxes/fit column name)]
                [(boxes/seg (str shown (str/join (repeat (- (+ column 2) (boxes/text-width shown)) " "))))
                 (boxes/seg word style)]))
        ;; Keep the module at work in view.
        at (max 0 (count (take-while (fn [[_ state]] (#{:done} state)) states)))]
    (boxes/box screen {:title (str "Modules · " (count states)) :width width :height height}
               (cons [(boxes/seg "module" :title)
                      (boxes/seg (str/join (repeat (max 1 (- (+ column 2) 6)) " ")))
                      (boxes/seg "state" :title)]
                     (boxes/window (dec inner) at (map (fn [[name state]] (row name (words state))) states))))))

(defn- progress-bar
  "A bar by step count, its filled cells in a gradient."
  [{:keys [color?] :as screen} width done total]
  (let [size (max 10 (min 60 (- width 20)))
        filled (if (pos? total) (quot (* size (min done total)) total) 0)
        [full empty] (if color? ["█" "░"] ["#" "-"])]
    (-> [(boxes/seg "[" :dim)]
        (into (map (fn [i] (boxes/seg full (theme/gradient screen i size)))) (range filled))
        (conj (boxes/seg (str/join (repeat (- size filled) empty)) :dim)
              (boxes/seg "]" :dim)
              (boxes/seg (str " " done "/" total) :bold)))))

(defn- clock [seconds]
  (format "%d:%02d" (quot seconds 60) (rem seconds 60)))

(defn- summary [states elapsed]
  (let [n (frequencies (map second states))
        part (fn [state mark]
               (let [[_ style] (words state)]
                 (boxes/seg (str mark " " (get n state 0) " " (name state) "  ") style)))]
    [(part :done "✓") (part :failed "✗") (part :skipped "–")
     (boxes/seg (if elapsed (str "in " (clock elapsed)) "") :dim)]))
