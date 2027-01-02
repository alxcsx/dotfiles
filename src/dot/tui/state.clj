(ns dot.tui.state
  "The screen's data and how keys and results change it. Pure: work to do is returned as :effect,
   a map with a :kind of :options, :doctor, :drift, :install or :quit."
  (:require [clojure.string :as str]))

(declare rows ticked-modules body-height press finished refresh request switch-tab activate move)

(def tabs [:modules :doctor :drift :log])

(defn initial
  "The first screen for a model of {:modules [{:name :state}] :listed [name] :error text}."
  [{:keys [modules listed error]} color?]
  {:tab :modules
   :modules modules
   :listed listed
   :ticked (set listed)
   :options []
   :options-for nil
   :answers {}
   :dry-run? false
   :cursor 0
   :scroll 0
   :doctor nil
   :drift nil
   :log []
   :busy nil
   :message (or error "")
   :width 80
   :height 24
   :color? color?})

(defn start
  "The screen with the effect it needs when it opens."
  [screen]
  (refresh (dissoc screen :effect)))

(defn update-state
  "The screen after a terminal event or an effect's result."
  [{:keys [effect] :as screen} {:keys [type] :as message}]
  (if (#{:install :quit} (:kind effect))
    screen
    (let [screen (dissoc screen :effect)]
      (case type
        :key-press (press (assoc screen :message "") message)
        :window-size (assoc screen :width (:width message) :height (:height message))
        (:options :doctor :drift) (refresh (finished screen message))
        screen))))

(defn installed
  "The screen after an install left it: the new module states, the log and the result."
  [screen exit log {:keys [modules listed]} selection]
  (let [dry-run? (:dry-run? screen)]
    (assoc screen
           :effect nil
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
  "The selectable rows of the Modules tab, as [kind id]."
  [{:keys [modules options]}]
  (-> (mapv (fn [{:keys [name]}] [:module name]) modules)
      (into (map (fn [{:keys [id]}] [:option id])) options)
      (conj [:dry-run nil] [:install nil] [:doctor nil])))

(defn ticked-modules
  "The ticked modules: those of the list in its order, then the others."
  [{:keys [modules listed ticked]}]
  (vec (filter ticked (distinct (concat listed (map :name modules))))))

(defn checked?
  "Whether the option is ticked: the choice made here, else the saved answer, else the default."
  [{:keys [answers]} {:keys [id saved default]}]
  (get answers id (if (some? saved) saved default)))

(defn body-height
  "The lines left for a tab's content under the tabs and above the message and hints."
  [{:keys [height]}]
  (max 1 (- height 4)))

(defn- request [screen kind]
  (assoc screen :busy kind :effect {:kind kind :modules (ticked-modules screen)}))

(defn- refresh
  "Ask for the options again when the ticked modules changed and nothing else is running."
  [screen]
  (if (and (nil? (:busy screen)) (not= (:options-for screen) (ticked-modules screen)))
    (request screen :options)
    screen))

(defn- finished [screen {:keys [type modules options lines error]}]
  (let [screen (assoc screen :busy nil)]
    (if (= type :options)
      (let [screen (cond-> (assoc screen :options options :options-for modules)
                     error (assoc :message error))]
        (update screen :cursor min (dec (count (rows screen)))))
      (assoc screen type lines :scroll 0))))

(defn- run-report
  "Run doctor or drift, unless something is already running."
  [screen kind]
  (cond
    (:busy screen) (assoc screen :message "Still working; try again in a moment.")
    (and (= kind :doctor) (empty? (ticked-modules screen))) (assoc screen :message "Tick a module first.")
    :else (request screen kind)))

(defn- install [screen]
  (cond
    (:busy screen) (assoc screen :message "Still working; try again in a moment.")
    (empty? (ticked-modules screen)) (assoc screen :message "Tick a module first.")
    :else (assoc screen :effect {:kind :install
                                 :modules (ticked-modules screen)
                                 :answers (into (sorted-map)
                                                (map (fn [option] [(:id option) (checked? screen option)]))
                                                (:options screen))
                                 :dry-run? (:dry-run? screen)})))

(defn- press [{:keys [tab] :as screen} {:keys [key ctrl shift]}]
  (cond
    (or (and ctrl (= key "c")) (= key "q") (= key :escape)) (assoc screen :effect {:kind :quit})
    ctrl screen
    (and (= key :tab) shift) (switch-tab screen -1)
    (#{:tab :right "l"} key) (switch-tab screen 1)
    (#{:left "h"} key) (switch-tab screen -1)
    (#{"1" "2" "3" "4"} key) (switch-tab screen (- (parse-long key) 1 (.indexOf tabs tab)))
    (#{:up "k"} key) (move screen -1)
    (#{:down "j"} key) (move screen 1)
    (and (= tab :modules) (#{:enter :space " "} key)) (activate screen)
    (and (#{:doctor :drift} tab) (= key "r")) (run-report screen tab)
    :else screen))

(defn- switch-tab
  "Move by step tabs. A report tab runs on its first visit."
  [{:keys [tab] :as screen} step]
  (let [target (nth tabs (mod (+ (.indexOf tabs tab) step) (count tabs)))
        screen (assoc screen :tab target :scroll 0)]
    (if (and (#{:doctor :drift} target) (nil? (target screen)) (nil? (:busy screen)))
      (run-report screen target)
      screen)))

(defn- move [{:keys [tab] :as screen} step]
  (if (= tab :modules)
    (update screen :cursor #(mod (+ % step) (count (rows screen))))
    (let [last-top (max 0 (- (count (tab screen)) (body-height screen)))]
      (update screen :scroll #(max 0 (min last-top (+ % step)))))))

(defn- toggle [members member]
  (if (contains? members member) (disj members member) (conj members member)))

(defn- activate [{:keys [cursor options] :as screen}]
  (let [[kind id] (nth (rows screen) cursor)]
    (case kind
      :module (refresh (update screen :ticked toggle id))
      :option (let [option (first (filter #(= id (:id %)) options))]
                (assoc-in screen [:answers id] (not (checked? screen option))))
      :dry-run (update screen :dry-run? not)
      :install (install screen)
      :doctor (run-report (assoc screen :tab :doctor :scroll 0) :doctor))))

(defn clean-lines
  "Captured output as plain lines: no escape sequences, tabs widened."
  [text]
  (if (str/blank? text)
    []
    (-> text
        (str/replace #"\u001b\[[0-9;?]*[A-Za-z]" "")
        (str/replace "\t" "    ")
        (str/replace "\r" "")
        (str/split-lines))))
