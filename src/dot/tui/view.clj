(ns dot.tui.view
  "Renders the screen to a string. Pure."
  (:require [clojure.string :as str]
            [dot.tui.state :as state]
            [dot.ui :as ui]))

(declare tab-bar body module-lines report-lines hint fit box paint)

(def ^:private titles {:modules "Modules" :doctor "Doctor" :drift "Drift" :log "Log"})

(def ^:private state-colors {"installed" :green "changed" :yellow "missing" :red "dependency" :blue})

(defn view [{:keys [busy message] :as screen}]
  (let [lines (body screen)
        padding (repeat (- (state/body-height screen) (count lines)) "")]
    (str/join "\n" (concat [(tab-bar screen) ""]
                           lines
                           padding
                           [(fit screen (if busy (str "Working: " (name busy) "…") message))
                            (paint screen :blue (fit screen (hint screen)))]))))

(defn- tab-bar [{:keys [tab] :as screen}]
  (str/join "  " (for [[n id] (map-indexed vector state/tabs)
                       :let [label (str (inc n) " " (titles id))]]
                   (if (= id tab)
                     (paint screen :bold (str "[" label "]"))
                     (str " " label " ")))))

(defn- body [{:keys [tab] :as screen}]
  (if (= tab :modules)
    (module-lines screen)
    (report-lines screen)))

(defn- module-lines
  "The Modules tab, scrolled so that the cursor's line shows."
  [{:keys [modules options ticked cursor dry-run?] :as screen}]
  (let [width (apply max 14 (map (comp count :name) modules))
        marker (fn [row] (if (= row cursor) "> " "  "))
        module-count (count modules)
        after (+ module-count (count options))
        lines (concat
               (map-indexed (fn [row {:keys [name] module-state :state}]
                              [row (str (paint screen (when (= row cursor) :bold)
                                               (fit screen (str (marker row) (box (contains? ticked name)) " "
                                                                (format (str "%-" width "s") name))))
                                        "  " (paint screen (state-colors module-state) module-state))])
                            modules)
               (when (seq options) [[nil ""] [nil "Options"]])
               (map-indexed (fn [n {:keys [id module text] :as option}]
                              (let [row (+ module-count n)]
                                [row (fit screen (str (marker row) (box (state/checked? screen option)) " "
                                                      id ": " text " (" module ")"))]))
                            options)
               [[nil ""]
                [after (str (marker after) (box dry-run?) " Dry run")]
                [(+ after 1) (str (marker (+ after 1)) "[ Install ]")]
                [(+ after 2) (str (marker (+ after 2)) "[ Doctor ]")]])
        height (state/body-height screen)
        at (count (take-while (fn [[row]] (not= row cursor)) lines))
        top (max 0 (- (inc at) height))]
    (->> lines (drop top) (take height) (map second))))

(defn- report-lines [{:keys [tab scroll] :as screen}]
  (let [lines (tab screen)]
    (cond
      (seq lines) (->> lines (drop scroll) (take (state/body-height screen)) (map #(fit screen %)))
      (= tab :log) ["No install has run yet."]
      (nil? lines) ["Press r to run."]
      :else ["No output."])))

(defn- hint [{:keys [tab]}]
  (str (case tab
         :modules "↑↓ move  space/enter toggle or press  "
         (:doctor :drift) "↑↓ scroll  r run again  "
         :log "↑↓ scroll  ")
       "tab/←→/1-4 tabs  q quit"))

(defn- box [on?]
  (if on? "[x]" "[ ]"))

(defn- paint [screen color text]
  (if color (ui/paint screen color text) text))

(defn fit
  "Cut text to the screen's width."
  [{:keys [width]} text]
  (if (> (count text) width)
    (str (subs text 0 (max 0 (dec width))) "…")
    text))
