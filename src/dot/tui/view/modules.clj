(ns dot.tui.view.modules
  "The Modules tab: the module tree beside the details, README and options of the row under the
   cursor, or one column on a narrow terminal. Pure."
  (:require [clojure.string :as str]
            [dot.tui.boxes :as boxes]
            [dot.tui.state :as state]
            [dot.tui.tree :as tree]
            [dot.tui.view.details :as details]))

(declare side-by-side stacked tree-rows tree-row option-lines action-rows tick-box)

(defn lines [screen]
  (if (details/wide? screen)
    (side-by-side screen)
    (stacked screen)))

(defn- side-by-side
  "Each panel scrolls to keep the cursor in view; dry run and the buttons stay at the bottom."
  [{:keys [modules cursor ticked] :as screen}]
  (let [options (tree/shown-options screen)
        height (boxes/body-height screen)
        inner (- height 2)
        [left-width right-width] (details/widths screen)
        room (- right-width 4)
        list-rows (tree-rows screen (- left-width 4))
        node-count (count list-rows)
        left? (< cursor node-count)
        actions (action-rows screen room (+ node-count (count options)))
        {:keys [header shown window above option-rows top total subject]} (details/plan screen)
        chosen (- cursor node-count)
        on-option? (< -1 chosen (count options))
        asked (when (seq options)
                (boxes/window option-rows (if on-option? (inc chosen) 0)
                              (option-lines screen room node-count)))
        upper (vec (concat header shown (repeat (if (seq options) (- window (count shown)) 0) []) asked))
        at (if on-option? (+ (count header) window (min (dec option-rows) (inc chosen))) 0)
        upper (boxes/window above at upper)
        right-content (concat upper (repeat (- above (count upper)) []) [[]] actions)]
    (boxes/beside
     (boxes/box screen {:title (str "Modules · " (count ticked) " of " (count modules) " ticked")
                        :footer (when (> node-count inner) (str (inc (min cursor (dec node-count))) "/" node-count))
                        :width left-width :height height :active? left?}
                (boxes/window inner (if left? cursor 0) list-rows))
     (boxes/box screen {:title (if subject "Details" "Install")
                        :footer (when (and (pos? window) (> total window))
                                  (str "README " (inc top) "-" (+ top (count shown)) " of " total " · PgUp/PgDn"))
                        :width right-width :height height :active? (not left?)}
                (if (< inner (+ (count actions) 2))
                  (boxes/window inner (max 0 (- cursor node-count (count options))) actions)
                  right-content)))))

(defn- stacked
  "Everything in one scrolling column."
  [{:keys [cursor width] :as screen}]
  (let [options (tree/shown-options screen)
        height (boxes/body-height screen)
        room (if (boxes/boxed? height) (- width 4) width)
        tree (tree-rows screen room)
        node-count (count tree)
        rows (vec (concat tree
                          (when (seq options) (cons [] (option-lines screen room node-count)))
                          [[]]
                          (action-rows screen room (+ node-count (count options)))))
        ;; Blank and heading lines before the cursor's row shift it down.
        at (+ cursor
              (if (and (seq options) (>= cursor node-count)) 2 0)
              (if (>= cursor (+ node-count (count options))) 1 0))]
    (boxes/box screen {:title "Modules" :width width :height height :active? true}
               (boxes/window (boxes/inner-height height) at rows))))

(defn- selectable
  "A row the cursor can be on: a marker, and the whole row highlighted when it is. A part with its
   own target keeps it."
  [screen width n parts]
  (let [target [:row (nth (state/rows screen) n)]
        here? (and (= n (:cursor screen)) (not (:reading? screen)))
        line (into [(boxes/seg (if here? "> " "  ") nil target)]
                   (map #(update % :hit (fn [own] (or own target))))
                   parts)]
    (if here?
      (boxes/highlight width line)
      (boxes/pad width line nil target))))

(defn- tree-rows [screen width]
  (vec (map-indexed (fn [n node] (tree-row screen width n node)) (tree/nodes screen))))

(defn- tree-row
  "A group with its tick and how many of its modules are ticked, or a module with its state."
  [{:keys [ticked modules] :as screen} width n {:keys [kind id label depth members folded?]}]
  (let [group? (= kind :group)
        found (first (filter #(= id (:name %)) modules))
        [dot style] (details/mark (:state found))
        on (count (filter ticked members))
        box (if group?
              (assoc (cond
                       (= on (count members)) (tick-box true)
                       (pos? on) (boxes/seg "[-]" :warn)
                       :else (tick-box false))
                     :hit [:tick [:group id]])
              (tick-box (contains? ticked id)))
        indent (str/join (repeat (* 2 (or depth 0)) " "))
        column (max 1 (- width 6 16 (count indent)))
        shown (boxes/fit column (if group? (str (if folded? "▸ " "▾ ") id) label))]
    (selectable screen width n
                [(boxes/seg indent)
                 box
                 (boxes/seg (str " " shown (str/join (repeat (- column (boxes/text-width shown)) " ")) " ")
                            (when group? :title))
                 (if group?
                   (boxes/seg (str on "/" (count members) " ticked") (if (pos? on) :sub :dim))
                   (boxes/seg (str dot " " (:state found)) style))])))

(defn- option-lines [screen width first-row]
  (when-let [options (seq (tree/shown-options screen))]
    (into [[(boxes/seg "Options" :title)]]
          (map-indexed (fn [n {:keys [id module text type done] :as option}]
                         (selectable screen width (+ first-row n)
                                     [(cond
                                        done (boxes/seg "[✓]" :dim)
                                        (= :text type) (boxes/seg (str "= " (state/checked? screen option)) :ok)
                                        :else (tick-box (state/checked? screen option)))
                                      (boxes/seg (str " " id ": " text) (when done :dim))
                                      (boxes/seg (str " (" module ")" (when done " done")) :dim)])))
          options)))

(defn- action-rows
  "Dry run and Install."
  [screen width first-row]
  (let [button (fn [n label]
                 (if (and (= n (:cursor screen)) (not (:reading? screen)))
                   ;; The highlighted row stands in for the pill.
                   (selectable screen width n [(boxes/seg (str "[ " label " ]"))])
                   (let [target [:row (nth (state/rows screen) n)]]
                     (into [(boxes/seg "  " nil target)] (boxes/pill screen :button label target)))))]
    [(selectable screen width first-row [(tick-box (:dry-run? screen)) (boxes/seg " Dry run")])
     (button (inc first-row) "Install")]))

(defn- tick-box [on?]
  (if on? (boxes/seg "[x]" :ok) (boxes/seg "[ ]" :dim)))
