(ns dot.tui.state
  "The screen's data and how keys, clicks and results change it. Pure: work to do is returned as
   :effect, a map with a :kind of :options, :doctor, :drift, :install, :next (read the install),
   :password, :aside or :quit."
  (:require [clojure.string :as str]
            [dot.tui.ansi :as ansi]
            [dot.tui.popup :as popup]
            [dot.tui.tree :as tree]
            [dot.tui.view.details :as details]
            [dot.tui.view.report :as report]))

(declare rows ticked-modules press click scroll finished refresh request run-report
         switch-tab activate installed follow popup-result start-install fold go-to scroll-readme
         tree-key log-key type-search to-line
         readme-end panel-step)

(def tabs [:modules :doctor :drift :log :about])

(defn initial
  "The first screen for a model of {:modules [{:name :state}] :listed [name] :error text}."
  [{:keys [modules listed error]} color?]
  {:tab :modules
   :modules modules
   :listed listed
   :ticked (set listed)
   :options []
   :prompts []
   :options-for nil
   :answers {}
   :dry-run? false
   :cursor 0
   :anchor 0
   :folded #{}
   :readmes {}
   :readme-scroll 0
   :reading? false
   :scroll 0
   :follow? true
   :search nil
   :doctor nil
   :drift nil
   :log []
   :busy nil
   :popup nil
   :run nil
   :message (or error "")
   :width 80
   :height 24
   :color? color?
   :truecolor? false
   :info nil})

(defn start
  "The screen with the effect it needs when it opens."
  [screen]
  (if (= :next (get-in screen [:effect :kind]))
    screen
    (refresh (dissoc screen :effect))))

(defn returned
  "The screen once it has the terminal back from the install, which it goes on reading."
  [screen]
  (assoc screen :effect {:kind :next}))

(defn update-state
  "The screen after a terminal event, an effect's result or a message of the install."
  [{:keys [effect] :as screen} {:keys [type] :as message}]
  (if (#{:install :aside :quit} (:kind effect))
    screen
    (let [screen (dissoc screen :effect)]
      (case type
        :key-press (press (assoc screen :message "") message)
        :click (click (assoc screen :message "") (:target message))
        :wheel (if (:details? message)
                 (scroll-readme screen (* 3 (:step message)))
                 (scroll screen (:step message)))
        :window-size (assoc screen :width (:width message) :height (:height message))
        (:options :doctor :drift) (refresh (finished screen message))
        (:progress :password :aside :done) (follow screen message)
        screen))))

(defn installed
  "The screen after an install ended: the new module states, the log and the result."
  [screen exit log {:keys [modules listed]} selection]
  (let [dry-run? (:dry-run? screen)]
    (assoc screen
           :effect nil
           :busy nil
           :popup nil
           :run (assoc (:run screen) :status :done :exit exit)
           :modules modules
           :listed (if dry-run? (:listed screen) listed)
           :ticked (set selection)
           :options-for nil
           :log log
           :scroll 0
           :message (str (if dry-run? "Dry run" "Install")
                         (if (zero? exit) " finished" (str " failed (exit " exit ")"))
                         "; see the Log tab."))))

(defn rows
  "The selectable rows of the Modules tab, as [kind id]: the visible tree, options and buttons."
  [screen]
  (-> (mapv (juxt :kind :id) (tree/nodes screen))
      (into (map (fn [{:keys [id]}] [:option id])) (tree/shown-options screen))
      (conj [:dry-run nil] [:install nil])))

(defn ticked-modules
  "The ticked modules: those of the list in its order, then the others."
  [{:keys [modules listed ticked]}]
  (vec (filter ticked (distinct (concat listed (map :name modules))))))

(defn checked?
  "The option's answer: the choice made here, else the saved answer, else the default."
  [{:keys [answers]} {:keys [id saved default]}]
  (get answers id (if (some? saved) saved default)))

(defn running? [screen]
  (= :running (get-in screen [:run :status])))

(defn- request [screen kind]
  (assoc screen :busy kind :effect {:kind kind :modules (ticked-modules screen)}))

(defn- refresh
  "Ask for the options again when the ticked modules changed and nothing else is running."
  [screen]
  (if (and (nil? (:busy screen)) (not= (:options-for screen) (ticked-modules screen)))
    (request screen :options)
    screen))

(defn- finished [screen {:keys [type modules options lines error]}]
  (let [here (get (rows screen) (:cursor screen))
        screen (assoc screen :busy nil)]
    (if (= type :options)
      (let [unasked? #(and (= :text (:type %)) (nil? (:saved %)) (not (:done %)))
            screen (cond-> (assoc screen
                                  :options (vec (remove unasked? options))
                                  :prompts (filterv unasked? options)
                                  :options-for modules)
                     error (assoc :message error))
            ;; The cursor stays on its row when the options above it change.
            found (.indexOf (rows screen) here)]
        (assoc screen :cursor (if (neg? found) (min (:cursor screen) (dec (count (rows screen)))) found)))
      (assoc screen type lines :scroll 0))))

(defn- follow
  "The screen after a message of the running install."
  [screen {:keys [type] :as message}]
  (case type
    :progress (assoc screen
                     :run (assoc (:run message) :status :running)
                     :log (:log message)
                     :effect {:kind :next})
    :password (assoc screen :popup (popup/password (:retry? message)))
    :aside (assoc screen :effect (assoc message :kind :aside))
    :done (let [{:keys [exit log model modules run]} message]
            (refresh (installed (update screen :run merge run) exit log model modules)))))

(defn- run-report
  "Run doctor or drift, unless something is already running."
  [screen kind]
  (if (:busy screen)
    (assoc screen :message "Still working; try again in a moment.")
    (assoc screen :busy kind :effect {:kind kind})))

(defn- start-install
  "Ask for the install, with the answer of every option and the typed ones."
  [screen typed]
  (assoc screen
         :popup nil
         :busy :install
         :run {:status :running :done 0 :total 0}
         :log []
         :follow? true
         :search nil
         :effect {:kind :install
                  :modules (ticked-modules screen)
                  ;; An untouched saved text is left to the install, which reads it itself.
                  :answers (into (sorted-map)
                                 (concat (for [{:keys [id type] :as option} (:options screen)
                                               :when (and (not (:done option))
                                                          (or (not= :text type) (contains? (:answers screen) id)))]
                                           [id (checked? screen option)])
                                         typed))
                  :dry-run? (:dry-run? screen)}))

(defn- install
  "Install, after the popups for the text questions that have no saved answer. A dry run never asks."
  [{:keys [busy prompts dry-run?] :as screen}]
  (cond
    busy (assoc screen :message "Still working; try again in a moment.")
    (empty? (ticked-modules screen)) (assoc screen :message "Tick a module first.")
    (and (seq prompts) (not dry-run?)) (assoc screen :popup (popup/form prompts))
    :else (start-install screen {})))

(defn- popup-result
  "Apply what the popup gave back."
  [{{:keys [kind]} :popup :as screen} {:keys [popup cancel answers secret]}]
  (cond
    popup (assoc screen :popup popup)
    (and answers (:edit? (:popup screen))) (-> screen (assoc :popup nil) (update :answers merge answers))
    answers (start-install screen answers)
    secret (assoc screen :popup nil :effect {:kind :password :secret secret})
    (and cancel (= kind :password)) (assoc screen :popup nil :effect {:kind :password :secret nil})
    :else (assoc screen :popup nil :message (if (:edit? (:popup screen)) "" "Install cancelled."))))

(defn- press [{:keys [tab popup run search] :as screen} {:keys [key ctrl shift] :as event}]
  (let [result? (and (= tab :modules) (= :done (:status run)))
        tree? (and (= tab :modules) (not run))]
    (cond
      (and ctrl (= key "c")) (assoc screen :effect {:kind :quit})
      popup (popup-result screen (popup/press popup event))
      (and (= tab :log) (:typing search)) (type-search screen event)
      (and (= tab :log) search (= key :escape)) (assoc screen :search nil)
      (and result? (#{:enter :escape :space " "} key)) (assoc screen :run nil)
      (and (#{"q" :escape} key) (running? screen)) (assoc screen :message "Ctrl-C stops the install.")
      (#{"q" :escape} key) (assoc screen :effect {:kind :quit})
      ctrl screen
      (and (= key :tab) shift) (switch-tab screen -1)
      (= key :tab) (switch-tab screen 1)
      (#{"1" "2" "3" "4" "5"} key) (switch-tab screen (- (parse-long key) 1 (.indexOf tabs tab)))
      (#{:up "k"} key) (scroll screen -1)
      (#{:down "j"} key) (scroll screen 1)
      tree? (tree-key screen key)
      (and (#{:doctor :drift} tab) (= key "r")) (run-report screen tab)
      (#{:doctor :drift :log} tab) (log-key screen key)
      :else screen)))

(defn- tree-key
  "Keys of the Modules tab: left and right change panel, f folds a group, enter folds or ticks and
   space ticks."
  [{:keys [cursor anchor] :as screen} key]
  (let [{:keys [kind id group folded?]} (tree/node-at screen)
        group? (= kind :group)
        size (count (tree/nodes screen))
        right? (>= cursor size)]
    (cond
      (= key :enter) (if group? (fold screen id (not folded?)) (activate screen))
      (#{:space " "} key) (activate screen)
      (#{:left "h"} key) (if right? (go-to screen anchor) screen)
      (#{:right "l"} key) (if right?
                            screen
                            (let [moved (go-to screen size)]
                              (assoc moved :reading? (< (:readme-scroll moved) (readme-end moved)))))
      (= key "f") (cond
                    group? (fold screen id (not folded?))
                    group (-> screen
                              (go-to (.indexOf (rows screen) [:group group]))
                              (fold group true))
                    :else screen)
      (#{:page-up :page-down} key) (scroll-readme screen (* (if (= key :page-up) -1 1)
                                                            (max 1 (dec (:window (details/plan screen))))))
      :else screen)))

(defn- log-key
  "Jumps on the report tabs, and the search of the log."
  [{:keys [tab] :as screen} key]
  (cond
    (#{"g" :home} key) (to-line screen 0)
    (#{"G" :end} key) (to-line screen (report/last-top screen))
    (not= tab :log) screen
    (= key "/") (assoc screen :search {:typing true :text ""})
    (#{"n" "N"} key) (let [found (report/matches screen)
                           at (get-in screen [:search :at])]
                       (if (seq found)
                         (let [after (if (= key "n")
                                       (or (first (filter #(> % at) found)) (first found))
                                       (or (last (filter #(< % at) found)) (peek found)))]
                           (-> (assoc-in screen [:search :at] after)
                               (to-line (- after (quot (report/window screen) 2)))))
                         screen))
    :else screen))

(defn- type-search
  "Type the search; enter goes to its first match from the top of the view."
  [{{:keys [text]} :search :as screen} {:keys [key ctrl alt]}]
  (let [typed #(assoc-in screen [:search :text] %)]
    (cond
      (= key :escape) (assoc screen :search nil)
      (= key :enter) (let [from (report/top screen)
                           screen (assoc screen :search (when (seq text) {:query text}))
                           found (report/matches screen)
                           at (or (first (filter #(>= % from) found)) (first found))]
                       (cond
                         (empty? text) screen
                         at (-> (assoc-in screen [:search :at] at)
                                (to-line (- at (quot (report/window screen) 2))))
                         :else (assoc screen :search nil :message (str "Not found: " text))))
      (or ctrl alt) screen
      (= key :backspace) (typed (subs text 0 (max 0 (dec (count text)))))
      (= key :space) (typed (str text " "))
      (string? key) (typed (str text key))
      :else screen)))

(defn- click
  "A click on what the view put there."
  [{:keys [popup tab] :as screen} [kind target]]
  (cond
    popup (if (= kind :button) (popup-result screen (popup/click popup target)) screen)
    (= kind :tab) (switch-tab screen (- (.indexOf tabs target) (.indexOf tabs tab)))
    (#{:row :tick} kind) (let [screen (go-to screen (.indexOf (rows screen) target))
                               {:keys [folded?]} (tree/node-at screen)]
                           (if (and (= kind :row) (= :group (first target)))
                             (fold screen (second target) (not folded?))
                             (activate screen)))
    (and (= kind :button) (= target :close)) (assoc screen :run nil)
    :else screen))

(defn- switch-tab
  "Move by step tabs. A report tab runs on its first visit."
  [{:keys [tab] :as screen} step]
  (let [target (nth tabs (mod (+ (.indexOf tabs tab) step) (count tabs)))
        screen (assoc screen :tab target :scroll 0 :follow? true)]
    (if (and (#{:doctor :drift} target) (nil? (target screen)) (nil? (:busy screen)))
      (run-report screen target)
      screen)))

(defn- to-line
  "Put line n first, as far as the text goes. At the end the log follows again."
  [screen n]
  (let [end (report/last-top screen)
        n (max 0 (min end n))]
    (assoc screen :scroll n :follow? (= n end))))

(defn- go-to
  "Move the cursor, which starts the next README from its top. A row of the tree is remembered for
   the right panel."
  [screen cursor]
  (cond-> (assoc screen :cursor cursor :reading? false)
    (not= cursor (:cursor screen)) (assoc :readme-scroll 0)
    (< cursor (count (tree/nodes screen))) (assoc :anchor cursor)))

(defn- fold
  "Fold or unfold a group, the cursor staying on it."
  [screen group folded?]
  (update screen :folded (if folded? conj disj) group))

(defn- scroll-readme [{:keys [popup run tab] :as screen} step]
  (if (or popup run (not= tab :modules))
    screen
    (let [{:keys [top total window]} (details/plan screen)]
      (assoc screen :readme-scroll (max 0 (min (- total window) (+ top step)))))))

(defn- readme-end
  "The top line that shows the README's last one, 0 without a README to scroll."
  [screen]
  (if (details/wide? screen)
    (let [{:keys [total window]} (details/plan (assoc screen :reading? true))]
      (if (pos? window) (max 0 (- total window)) 0))
    0))

(defn- panel-step
  "Up and down in the right panel go through the README, then through the rows below it."
  [{:keys [cursor readme-scroll reading?] :as screen} size step]
  (let [last-row (dec (count (rows screen)))
        end (readme-end screen)
        top (min readme-scroll end)
        forward? (pos? step)]
    (cond
      (and reading? forward?) (assoc screen :readme-scroll (min end (inc top)) :reading? (< (inc top) end))
      reading? (assoc screen :readme-scroll (max 0 (dec top)))
      (and (not forward?) (= cursor size) (pos? top)) (assoc screen :readme-scroll (dec top) :reading? true)
      (pos? end) (go-to screen (max size (min last-row (+ cursor step))))
      :else (go-to screen (+ size (mod (+ (- cursor size) step) (- (inc last-row) size)))))))

(defn- scroll
  "Move the cursor within its panel on Modules, or the text on a report tab."
  [{:keys [tab popup run cursor] :as screen} step]
  (cond
    (or popup (and (= tab :modules) run)) screen
    (= tab :modules) (let [size (count (tree/nodes screen))]
                       (if (< cursor size)
                         (go-to screen (mod (+ cursor step) size))
                         (panel-step screen size step)))
    (#{:doctor :drift :log} tab) (to-line screen (+ (report/top screen) step))
    :else screen))

(defn- toggle [members member]
  (if (contains? members member) (disj members member) (conj members member)))

(defn- activate [{:keys [cursor options reading?] :as screen}]
  (if reading?
    screen
    (let [[kind id] (nth (rows screen) cursor)]
      (case kind
        :module (refresh (update screen :ticked toggle id))
        :group (refresh (update screen :ticked tree/toggle-members (:members (tree/node-at screen))))
        :option (let [option (first (filter #(= id (:id %)) options))]
                  (cond
                    (:done option) (assoc screen :message "Already done; nothing to set.")
                    (= :text (:type option)) (assoc screen :popup (popup/edit option (checked? screen option)))
                    :else (assoc-in screen [:answers id] (not (checked? screen option)))))
        :dry-run (update screen :dry-run? not)
        :install (install screen)))))

(defn clean-lines
  "Captured output as plain lines: no escape sequences or control characters, tabs widened."
  [text]
  (if (str/blank? text)
    []
    (mapv ansi/strip (str/split-lines text))))
