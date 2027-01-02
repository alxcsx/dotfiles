(ns dot.tui.fixtures-test
  "Screens and helpers shared by the dotsh suites; holds no tests."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.os :as os]
            [dot.tui.boxes :as boxes]
            [dot.tui.state :as state]
            [dot.tui.view :as view]))

(declare opened grouped type-keys logged plain widest press on-row toggle-row click env put!)

(def model
  {:modules [{:name "a" :state "installed"} {:name "b" :state "missing"} {:name "c" :state "not installed"}]
   :listed ["b" "a"]})

(defn opened
  "The screen once the first options have arrived."
  []
  (state/update-state (state/start (state/initial model false)) {:type :options :modules ["b" "a"] :options []}))

(defn grouped
  "Two modules of a group, one of them ticked, and one on its own."
  []
  (-> (state/initial {:modules (for [name ["dev/a" "dev/b" "solo"]] {:name name :state "installed"}) :listed ["dev/a"]}
                     false)
      (assoc :options-for ["dev/a"])))

(defn type-keys [screen keys]
  (reduce press screen keys))

(defn logged [lines]
  (assoc (opened) :tab :log :log lines :height 12))

(defn plain [text]
  (str/replace text #"\u001b\[[0-9;]*m" ""))

(defn widest [lines]
  (apply max 0 (map (comp boxes/text-width plain) lines)))

(defn press [screen key]
  (state/update-state screen {:type :key-press :key key}))

(defn on-row
  "screen with the cursor on the row; for an option, with its module selected first."
  [screen [kind id :as row]]
  (let [module (when (= kind :option) (:module (first (filter #(= id (:id %)) (:options screen)))))
        screen (cond-> screen
                 module (assoc :cursor (.indexOf (state/rows screen) [:module module]))
                 module (as-> s (assoc s :anchor (:cursor s))))]
    (assoc screen :cursor (.indexOf (state/rows screen) row))))

(defn toggle-row [screen row]
  (press (on-row screen row) :enter))

(defn click
  "Click on the text, found on the screen drawn without colors."
  ([screen text] (click screen text screen))
  ([screen text drawn]
   (let [[y x] (first (keep-indexed (fn [y line] (when-let [x (str/index-of line text)] [y x]))
                                    (str/split-lines (view/view (assoc drawn :color? false)))))]
     (state/update-state screen {:type :click :target (view/hit screen x y)}))))

(defn env [root]
  (let [repo (str (fs/path root "repo"))]
    (assoc (os/platform {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch"})
           :repo repo :host "testhost" :env {} :color? false
           :requested [] :halt? true :dry-run false :verbose false)))

(defn put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))
