(ns dot.tui.view
  "Renders the screen. Pure. Each line is a vector of segments {:text :color :hit}, so that what is
   drawn and what a click reaches come from the same layout."
  (:require [clojure.string :as str]
            [dot.tui.popup :as popup]
            [dot.tui.state :as state]
            [dot.ui :as ui]))

(declare layout tab-bar body module-lines run-lines popup-lines report-lines hint fit box paint seg button)

(def ^:private titles {:modules "Modules" :doctor "Doctor" :drift "Drift" :log "Log"})

(def ^:private state-colors {"installed" :green "changed" :yellow "missing" :red "dependency" :blue})

(defn view [screen]
  (str/join "\n" (for [line (layout screen)]
                   (apply str (map (fn [{:keys [text color]}] (paint screen color text)) line)))))

(defn hit
  "What is at column x of row y, both counted from 0, or nil."
  [screen x y]
  (loop [[{:keys [text] :as segment} & more] (nth (layout screen) y nil)
         left 0]
    (when segment
      (let [right (+ left (count text))]
        (if (and (<= left x) (< x right))
          (:hit segment)
          (recur more right))))))

(defn fit
  "Cut text to the screen's width."
  [{:keys [width]} text]
  (if (> (count text) width)
    (str (subs text 0 (max 0 (dec width))) "…")
    text))

(defn- layout
  "Every line of the screen."
  [{:keys [busy message] :as screen}]
  (let [height (state/body-height screen)
        lines (vec (take height (body screen)))
        status (if (and busy (not= busy :install)) (str "Working: " (name busy) "…") message)]
    (vec (concat [(tab-bar screen) [(seg "")]]
                 lines
                 (repeat (- height (count lines)) [(seg "")])
                 [[(seg (fit screen status))]
                  [(seg (fit screen (hint screen)) :blue)]]))))

(defn- seg
  ([text] {:text text})
  ([text color] {:text text :color color})
  ([text color target] {:text text :color color :hit target}))

(defn- tab-bar [{:keys [tab]}]
  (vec (interpose (seg "  ")
                  (for [[n id] (map-indexed vector state/tabs)
                        :let [label (str (inc n) " " (titles id))]]
                    (if (= id tab)
                      (seg (str "[" label "]") :bold [:tab id])
                      (seg (str " " label " ") nil [:tab id]))))))

(defn- body [{:keys [tab popup run] :as screen}]
  (cond
    popup (popup-lines screen)
    (not= tab :modules) (report-lines screen)
    run (run-lines screen)
    :else (module-lines screen)))

(defn- module-lines
  "The Modules tab, scrolled so that the cursor's line shows."
  [{:keys [modules options ticked cursor dry-run?] :as screen}]
  (let [width (apply max 14 (map (comp count :name) modules))
        rows (state/rows screen)
        line (fn [row text & tail]
               [row (into [(seg (fit screen (str (if (= row cursor) "> " "  ") text))
                                (when (= row cursor) :bold)
                                [:row (rows row)])]
                          tail)])
        blank [nil [(seg "")]]
        module-count (count modules)
        after (+ module-count (count options))
        lines (concat
               (map-indexed (fn [row {:keys [name] module-state :state}]
                              (line row (str (box (contains? ticked name)) " " (format (str "%-" width "s") name))
                                    (seg "  ")
                                    (seg module-state (state-colors module-state) [:row (rows row)])))
                            modules)
               (when (seq options) [blank [nil [(seg "Options")]]])
               (map-indexed (fn [n {:keys [id module text] :as option}]
                              (line (+ module-count n)
                                    (str (box (state/checked? screen option)) " " id ": " text " (" module ")")))
                            options)
               [blank
                (line after (str (box dry-run?) " Dry run"))
                (line (+ after 1) "[ Install ]")
                (line (+ after 2) "[ Doctor ]")])
        height (state/body-height screen)
        at (count (take-while (fn [[row]] (not= row cursor)) lines))
        top (max 0 (- (inc at) height))]
    (->> lines (drop top) (take height) (map second))))

(defn- button [label target]
  (seg (str "[ " label " ]") :bold [:button target]))

(defn- bar
  "A progress bar by step count."
  [{:keys [width]} done total]
  (let [size (max 10 (min 40 (- width 20)))
        filled (if (pos? total) (quot (* size (min done total)) total) 0)]
    (str "[" (apply str (repeat filled "#")) (apply str (repeat (- size filled) "-")) "] " done "/" total)))

(defn- run-lines
  "The running or finished install: the bar, the current step and its last output line."
  [{{:keys [status exit done total module step line] :or {done 0 total 0}} :run :as screen}]
  (let [finished? (= status :done)
        total (max done total)
        ;; The step counted last is still running.
        completed (cond
                    (not finished?) (max 0 (dec done))
                    (zero? exit) total
                    :else done)]
    (cond-> [[(cond
                (not finished?) (seg (if (:dry-run? screen) "Dry run…" "Installing…") :bold)
                (zero? exit) (seg "Finished" :green)
                :else (seg (str "Failed (exit " exit ")") :red))]
             [(seg (bar screen completed total))]
             [(seg "")]
             [(seg (fit screen (if step (str module ": " step) "Preparing…")))]
             [(seg (fit screen (str "  " line)))]]
      finished? (conj [(seg "")] [(button "Close" :close)]))))

(defn- popup-lines
  "The field being asked, with its buttons. The password is masked."
  [{:keys [popup width] :as screen}]
  (let [{:keys [kind value retry?]} popup
        {:keys [text module]} (when (= kind :form) (popup/question popup))
        title (if (= kind :password) "Admin password (sudo)" (str text " (" module ")"))
        shown (if (= kind :password) (apply str (repeat (count value) "•")) value)
        tail (subs shown (max 0 (- (count shown) (max 1 (- width 6)))))]
    [[(seg (fit screen title) :bold)]
     [(seg (if retry? "Wrong password; try again." "") :red)]
     [(seg (str "  > " tail "_"))]
     [(seg "")]
     [(seg "  ") (button "OK" :ok) (seg "  ") (button "Cancel" :cancel)]]))

(defn- report-lines [{:keys [tab scroll] :as screen}]
  (let [lines (tab screen)
        height (state/body-height screen)
        ;; The log follows a running install.
        top (if (and (= tab :log) (state/running? screen)) (max 0 (- (count lines) height)) scroll)]
    (cond
      (seq lines) (->> lines (drop top) (take height) (map (fn [line] [(seg (fit screen line))])))
      (= tab :log) [[(seg (if (state/running? screen) "Nothing printed yet." "No install has run yet."))]]
      (nil? lines) [[(seg "Press r to run.")]]
      :else [[(seg "No output.")]])))

(defn- hint [{:keys [tab popup run] :as screen}]
  (cond
    popup "type  enter accept  ctrl-u clear  esc cancel"
    (state/running? screen) "tab/←→/1-4 tabs  ctrl-c stop"
    :else (str (case tab
                 :modules (if run "enter close  " "↑↓ move  space/enter toggle or press  ")
                 (:doctor :drift) "↑↓ scroll  r run again  "
                 :log "↑↓ scroll  ")
               "tab/←→/1-4 tabs  q quit")))

(defn- box [on?]
  (if on? "[x]" "[ ]"))

(defn- paint [screen color text]
  (if color (ui/paint screen color text) text))
