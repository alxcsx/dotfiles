(ns dot.tui.view
  "Renders the screen: header, tabs, the tab's own view, message and hints. Pure."
  (:require [clojure.string :as str]
            [dot.tui.boxes :as boxes]
            [dot.tui.state :as state]
            [dot.tui.theme :as theme]
            [dot.tui.view.modules :as modules]
            [dot.tui.view.popup :as popup-view]
            [dot.tui.view.report :as report]
            [dot.tui.view.run :as run-view]))

(declare layout header tab-bar body hint)

(def ^:private titles {:modules "Modules" :doctor "Doctor" :drift "Drift" :log "Log"})

(defn view [screen]
  (str/join "\n" (for [line (layout screen)]
                   (apply str (map (fn [{:keys [text style]}] (theme/paint screen style text)) line)))))

(defn hit
  "What is at column x of row y, both counted from 0, or nil."
  [screen x y]
  (loop [[{:keys [text] :as segment} & more] (nth (layout screen) y nil)
         left 0]
    (when segment
      (let [right (+ left (boxes/text-width text))]
        (if (and (<= left x) (< x right))
          (:hit segment)
          (recur more right))))))

(defn fit
  "Cut text to the screen's width."
  [{:keys [width]} text]
  (boxes/fit width text))

(defn- layout
  "Every line of the screen, none wider or taller than the terminal."
  [{:keys [busy message width height tab search] :as screen}]
  (let [room (boxes/body-height screen)
        lines (vec (take room (body screen)))
        typing? (and (= tab :log) (:typing search))
        status (cond
                 typing? (str "/" (:text search) "_")
                 (and busy (not= busy :install)) (str "Working: " (name busy) "…")
                 :else message)]
    (->> (concat [(header screen) (tab-bar screen)]
                 lines
                 (repeat (- room (count lines)) [])
                 [[(boxes/seg status (cond typing? :key busy :warn :else :sub))]
                  (hint screen)])
         (take height)
         (mapv #(boxes/clip width %)))))

(defn- header
  "The program, the host and its system, and how much is ticked."
  [{:keys [info dry-run?] :as screen}]
  (let [{:keys [host system]} info]
    (vec (concat [(boxes/seg "◆ dotsh" :brand)]
                 (when host [(boxes/seg "  host " :dim) (boxes/seg host :bold)])
                 (when system [(boxes/seg "  os " :dim) (boxes/seg system :sub)])
                 [(boxes/seg (str "  ticked " (count (state/ticked-modules screen))) :dim)]
                 (when dry-run? (cons (boxes/seg "  ") (boxes/pill screen :chip "dry run" nil)))))))

(defn- tab-bar
  "Pills; a narrow terminal keeps the names of the chosen tab only."
  [{:keys [tab width] :as screen}]
  (let [bar (fn [short?]
              (vec (apply concat (interpose [(boxes/seg " ")]
                                            (for [[n id] (map-indexed vector state/tabs)
                                                  :let [chosen? (= id tab)
                                                        label (if (and short? (not chosen?))
                                                                (str (inc n))
                                                                (str (inc n) " " (titles id)))]]
                                              (boxes/pill screen (if chosen? :tab-on :tab-off) label [:tab id]))))))
        full (bar false)]
    (if (<= (boxes/line-width full) width) full (bar true))))

(defn- body [{:keys [tab popup run] :as screen}]
  (cond
    popup (popup-view/lines screen)
    (not= tab :modules) (report/lines screen)
    run (run-view/lines screen)
    :else (modules/lines screen)))

(defn- hint
  "The controls, written as key then action."
  [{:keys [tab popup run search] :as screen}]
  (let [keys-of (cond
                  popup [["type" ""] ["enter" "accept"] ["ctrl-u" "clear"] ["esc" "cancel"]]
                  (and (= tab :log) (:typing search)) [["type" ""] ["enter" "search"] ["esc" "cancel"]]
                  :else (concat (case tab
                                  :modules (cond
                                             (state/running? screen) []
                                             run [["enter" "close"]]
                                             :else [["↑↓" "move"] ["←→" "fold"] ["space" "tick"] ["enter" "open"]
                                                    ["pgup/dn" "readme"]])
                                  (:doctor :drift) [["↑↓" "scroll"] ["r" "run again"]]
                                  :log (concat [["↑↓" "scroll"] ["g/G" "top/end"] ["/" "search"]]
                                               (when search [["n/N" "next"] ["esc" "clear"]])))
                                [["tab/1-4" "tabs"] (if (state/running? screen) ["ctrl-c" "stop"] ["q" "quit"])]))]
    (vec (apply concat (interpose [(boxes/seg "  ")]
                                  (for [[k action] keys-of]
                                    [(boxes/seg k :key)
                                     (boxes/seg (if (seq action) (str " " action) "") :dim)]))))))
