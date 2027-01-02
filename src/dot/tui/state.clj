(ns dot.tui.state
  "The screen's data and how keys, clicks and results change it. Pure: work to do is returned as
   :effect, a map with a :kind of :options, :doctor, :drift, :install, :next (read the install),
   :password, :aside or :quit."
  (:require [clojure.string :as str]
            [dot.tui.popup :as popup]))

(declare rows ticked-modules body-height press click scroll finished refresh request run-report
         switch-tab activate installed follow popup-result start-install)

(def tabs [:modules :doctor :drift :log])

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
   :scroll 0
   :doctor nil
   :drift nil
   :log []
   :busy nil
   :popup nil
   :run nil
   :message (or error "")
   :width 80
   :height 24
   :color? color?})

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
        :wheel (scroll screen (:step message))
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

(defn running? [screen]
  (= :running (get-in screen [:run :status])))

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
      (let [text? #(= :text (:type %))
            screen (cond-> (assoc screen
                                  :options (vec (remove text? options))
                                  :prompts (filterv #(and (text? %) (nil? (:saved %))) options)
                                  :options-for modules)
                     error (assoc :message error))]
        (update screen :cursor min (dec (count (rows screen)))))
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
    :done (let [{:keys [exit log model modules]} message]
            (refresh (installed screen exit log model modules)))))

(defn- run-report
  "Run doctor or drift, unless something is already running. Doctor covers the given modules, or
   this host when there are none."
  ([screen kind] (run-report screen kind nil))
  ([screen kind modules]
   (if (:busy screen)
     (assoc screen :message "Still working; try again in a moment.")
     (assoc screen :busy kind :effect (cond-> {:kind kind} modules (assoc :modules modules))))))

(defn- start-install
  "Ask for the install, with the answer of every option and the typed ones."
  [screen typed]
  (assoc screen
         :popup nil
         :busy :install
         :run {:status :running :done 0 :total 0}
         :log []
         :effect {:kind :install
                  :modules (ticked-modules screen)
                  :answers (into (sorted-map)
                                 (concat (for [option (:options screen)]
                                           [(:id option) (checked? screen option)])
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
    answers (start-install screen answers)
    secret (assoc screen :popup nil :effect {:kind :password :secret secret})
    (and cancel (= kind :password)) (assoc screen :popup nil :effect {:kind :password :secret nil})
    :else (assoc screen :popup nil :message "Install cancelled.")))

(defn- press [{:keys [tab popup run] :as screen} {:keys [key ctrl shift] :as event}]
  (let [result? (and (= tab :modules) (= :done (:status run)))]
    (cond
      (and ctrl (= key "c")) (assoc screen :effect {:kind :quit})
      popup (popup-result screen (popup/press popup event))
      (and result? (#{:enter :escape :space " "} key)) (assoc screen :run nil)
      (and (#{"q" :escape} key) (running? screen)) (assoc screen :message "Ctrl-C stops the install.")
      (#{"q" :escape} key) (assoc screen :effect {:kind :quit})
      ctrl screen
      (and (= key :tab) shift) (switch-tab screen -1)
      (#{:tab :right "l"} key) (switch-tab screen 1)
      (#{:left "h"} key) (switch-tab screen -1)
      (#{"1" "2" "3" "4"} key) (switch-tab screen (- (parse-long key) 1 (.indexOf tabs tab)))
      (#{:up "k"} key) (scroll screen -1)
      (#{:down "j"} key) (scroll screen 1)
      (and (= tab :modules) (not run) (#{:enter :space " "} key)) (activate screen)
      (and (#{:doctor :drift} tab) (= key "r")) (run-report screen tab)
      :else screen)))

(defn- click
  "A click on what the view put there."
  [{:keys [popup tab] :as screen} [kind target]]
  (cond
    popup (if (= kind :button) (popup-result screen (popup/click popup target)) screen)
    (= kind :tab) (switch-tab screen (- (.indexOf tabs target) (.indexOf tabs tab)))
    (= kind :row) (activate (assoc screen :cursor (.indexOf (rows screen) target)))
    (and (= kind :button) (= target :close)) (assoc screen :run nil)
    :else screen))

(defn- switch-tab
  "Move by step tabs. A report tab runs on its first visit."
  [{:keys [tab] :as screen} step]
  (let [target (nth tabs (mod (+ (.indexOf tabs tab) step) (count tabs)))
        screen (assoc screen :tab target :scroll 0)]
    (if (and (#{:doctor :drift} target) (nil? (target screen)) (nil? (:busy screen)))
      (run-report screen target)
      screen)))

(defn- scroll
  "Move the cursor on the Modules tab, or the text elsewhere. Popups stay put."
  [{:keys [tab popup run] :as screen} step]
  (cond
    (or popup (and (= tab :modules) run)) screen
    (= tab :modules) (update screen :cursor #(mod (+ % step) (count (rows screen))))
    :else (let [last-top (max 0 (- (count (tab screen)) (body-height screen)))]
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
      :doctor (if (empty? (ticked-modules screen))
                (assoc screen :message "Tick a module first.")
                (run-report (assoc screen :tab :doctor :scroll 0) :doctor (ticked-modules screen))))))

(defn clean-lines
  "Captured output as plain lines: no escape sequences or control characters, tabs widened."
  [text]
  (if (str/blank? text)
    []
    (-> text
        (str/replace #"\u001b\][^\u0007\u001b]*(\u0007|\u001b\\)" "")
        (str/replace #"\u001b\[[0-9;?<>=]*[ -/]*[@-~]" "")
        (str/replace "\t" "    ")
        (str/replace #"[\u0000-\u0009\u000b-\u001f\u007f]" "")
        (str/split-lines))))
