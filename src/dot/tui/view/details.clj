(ns dot.tui.view.details
  "The panel beside the module list: what the cursor is on, its README.md and where the options go.
   Pure. Its geometry is public so that reading, scrolling and the mouse agree with the drawing."
  (:require [clojure.string :as str]
            [dot.tui.boxes :as boxes]
            [dot.tui.tree :as tree]))

(declare heading)

(def ^:private wide 76)

(def dots
  {"installed" ["●" :ok] "changed" ["◐" :warn] "missing" ["✗" :error] "dependency" ["◆" :info]
   "extra" ["◇" :info] "broken" ["!" :error]})

(defn mark [module-state]
  (get dots module-state ["○" :dim]))

(defn wide? [{:keys [width] :as screen}]
  (and (>= width wide) (boxes/boxed? (boxes/body-height screen))))

(defn widths
  "[list details] widths of the side by side layout."
  [{:keys [width] :as screen}]
  (let [longest (apply max 14 (for [{:keys [kind id label depth]} (tree/nodes (assoc screen :folded #{}))]
                                (if (= kind :group) (boxes/text-width id) (+ (* 2 depth) (boxes/text-width label)))))
        left (min (+ longest 24) (quot width 2))]
    [left (- width left 1)]))

(defn plan
  "The parts of the panel's content, above the actions: :header lines, then :shown README lines of
   :total from :top, in :window rows, then :option-rows rows of options."
  [{:keys [readmes readme-scroll] :as screen}]
  (let [options (tree/shown-options screen)
        [_ right] (widths screen)
        room (- right 4)
        subject (tree/subject screen)
        above (max 0 (- (boxes/body-height screen) 2 4))
        header (heading screen room subject)
        option-rows (if (seq options) (min (inc (count options)) (max 3 (quot above 2))) 0)
        window (max 0 (- above (count header) option-rows))
        text (when subject (get readmes [subject room]))
        top (min (or readme-scroll 0) (max 0 (- (count text) window)))]
    {:subject subject
     :room room
     :above above
     :header header
     :window window
     :option-rows option-rows
     :top top
     :total (count text)
     :shown (vec (take window (drop top text)))}))

(defn readme-request
  "[name width] of a README the screen shows and does not have yet, else nil."
  [{:keys [tab popup run readmes] :as screen}]
  (when (and (= tab :modules) (not popup) (not run) (wide? screen))
    (let [{:keys [subject room window]} (plan screen)
          wanted [subject room]]
      (when (and subject (pos? window) (not (contains? readmes wanted)))
        wanted))))

(defn over?
  "Whether the cell at column x of row y, counted from 0, is in the panel."
  [{:keys [tab popup run] :as screen} x y]
  (boolean (and (= tab :modules) (not popup) (not run) (wide? screen)
                (> x (first (widths screen)))
                (< 1 y (+ 2 (boxes/body-height screen))))))

(defn- heading
  "What is known about the subject, and in full the question of the option under the cursor."
  [{:keys [modules options prompts ticked listed cursor] :as screen} room subject]
  (let [current (first (filter #(= subject (:name %)) modules))
        group (first (filter #(and (= :group (:kind %)) (= subject (:id %))) (tree/nodes screen)))
        option (when-not (:reading? screen)
                 (get (tree/shown-options screen) (- cursor (count (tree/nodes screen)))))
        asked (count (filter #(= subject (:module %)) (concat options prompts)))
        lines (cond
                current (let [[dot style] (mark (:state current))]
                          [[(boxes/seg subject :brand)]
                           [(boxes/seg (str dot " " (:state current)) style)]
                           [(boxes/seg (str (if (contains? ticked subject) "ticked" "not ticked")
                                            (if (some #{subject} listed) " · in the host list" " · not in the host list"))
                                       :sub)]
                           [(boxes/seg (case asked 0 "no options" 1 "1 option" (str asked " options")) :sub)]
                           []])
                group [[(boxes/seg (str subject "/") :brand)]
                       [(boxes/seg (str (count (filter ticked (:members group))) " of " (count (:members group)) " ticked")
                                   :sub)]
                       []]
                :else [[(boxes/seg (str (count ticked) " modules ticked") :brand)] []])]
    (cond-> lines
      (:error current) (-> (into (map (fn [line] [(boxes/seg line :error)])) (boxes/wrap room (:error current)))
                           (conj []))
      option (-> (into (map (fn [line] [(boxes/seg line)])) (boxes/wrap room (str/trim (str (:text option)))))
                 (conj [])))))
