(ns dot.tui.view.report
  "The Doctor, Drift and Log tabs. Pure. Their content and window are public so that scrolling stops
   where the drawing does."
  (:require [clojure.string :as str]
            [dot.tui.ansi :as ansi]
            [dot.tui.boxes :as boxes]))

(declare doctor-title empty-text doctor-lines drift-lines group-of row-style log-line engine-style box-title)

(defn content
  "Every line of the Doctor or Drift tab that can scroll."
  [{:keys [tab width] :as screen}]
  (let [lines (tab screen)
        boxed? (boxes/boxed? (boxes/body-height screen))]
    (cond
      (empty? lines) [[(boxes/seg (empty-text screen) :dim)]]
      (= tab :doctor) (into [[(boxes/seg (doctor-title screen) :bold)]]
                            (doctor-lines screen lines boxed? width))
      :else (drift-lines (if boxed? (- width 4) width) lines))))

(defn total
  "How many lines the tab has. The log is not laid out to be counted."
  [{:keys [tab log] :as screen}]
  (if (= tab :log)
    (max 1 (count log))
    (count (content screen))))

(defn window
  "How many of those lines show at once. Doctor scrolls its stack of boxes; Drift and Log scroll
   inside their one box."
  [{:keys [tab] :as screen}]
  (let [height (boxes/body-height screen)]
    (if (and (= tab :doctor) (seq (:doctor screen))) height (boxes/inner-height height))))

(defn last-top [screen]
  (max 0 (- (total screen) (window screen))))

(defn top
  "The first line shown. The log follows a running install until it is scrolled up."
  [{:keys [tab scroll run follow?] :as screen}]
  (if (and (= tab :log) (= :running (:status run)) follow?)
    (last-top screen)
    (min scroll (last-top screen))))

(defn matches
  "The numbers of the log lines that contain the search."
  [{:keys [log search]}]
  (if-let [query (not-empty (:query search))]
    (let [needle (str/lower-case query)]
      (vec (keep-indexed (fn [n line] (when (str/includes? (str/lower-case (ansi/strip line)) needle) n)) log)))
    []))

(defn lines
  [{:keys [tab width] :as screen}]
  (let [size (window screen)
        from (top screen)
        all (total screen)
        shown (if (and (= tab :log) (seq (:log screen)))
                (mapv (partial log-line screen) (range from (min all (+ from size))))
                (vec (take size (drop from (content screen)))))]
    (if (and (= tab :doctor) (seq (:doctor screen)))
      shown
      (boxes/box screen
                 {:title (box-title screen)
                  :footer (not-empty
                           (str/join " · " (remove nil?
                                                   [(when-let [query (get-in screen [:search :query])]
                                                      (let [found (matches screen)]
                                                        (when (= tab :log)
                                                          (str "/" query " "
                                                               (inc (.indexOf found (get-in screen [:search :at])))
                                                               " of " (count found)))))
                                                    (when (> all size)
                                                      (str (inc from) "-" (+ from (count shown)) " of " all))])))
                  :width width
                  :height (boxes/body-height screen)
                  :active? true}
                 shown))))

(defn- box-title [{:keys [tab drift] :as screen}]
  (case tab
    :doctor (doctor-title screen)
    :log "Log"
    :drift (if-let [n (some->> drift (remove #(str/starts-with? % "[")) seq count)]
             (str "Drift · " n " undeclared")
             "Drift")))

(defn- doctor-title
  "Doctor with what the last run covered."
  [{:keys [doctor-scope]}]
  (str "Doctor · " (if-let [n (some-> doctor-scope count)]
                     (str n (if (= n 1) " module" " modules"))
                     "host")))

(def ^:private drift-intro
  [["Packages installed by hand that no module declares, so a fresh install would not have them." :bold]
   [(str "To keep one, add it to :packages in a module's module.clj. To drop it, uninstall it with your"
         " package manager. Press r to check again.") :sub]])

(defn- drift-lines
  "The explanation, then what drift printed."
  [width lines]
  (vec (concat (for [[text style] drift-intro
                     line (boxes/wrap width text)]
                 [(boxes/seg line style)])
               [[]]
               (for [line lines]
                 [(boxes/seg line (row-style line))]))))

(defn- log-line
  "Line n in the colours it was printed in, else in the engine's for its tag, with the matches of
   the search marked."
  [{:keys [log search]} n]
  (let [[segments] (ansi/runs (nth log n))
        plain (str/join (map :text segments))
        segments (if (some :style segments)
                   segments
                   (mapv #(assoc % :style (engine-style plain)) segments))
        query (not-empty (:query search))
        found (when query
                (let [matcher (re-matcher (re-pattern (str "(?iu)" (java.util.regex.Pattern/quote query))) plain)]
                  (loop [out []]
                    (if (.find matcher)
                      (recur (conj out [(.start matcher) (.end matcher)]))
                      out))))]
    (if (seq found)
      (ansi/mark segments found (if (= n (:at search)) :current :match))
      segments)))

(defn- engine-style
  "The colour of a line the engine printed, by its tag."
  [line]
  (condp re-find line
    #"^\s*(\[(WARNING|NOOP|DRY-RUN)\]|\[!\] DRY RUN)" :warn
    #"^\s*\[!\]" :error
    #"^\s*\[(OK|SKIP)\]" :ok
    #"^\s*(\[i\]|=== \[)" :info
    #"^\[[^\]]+:\d+\]\[\|>\]" :bold
    nil))

(def ^:private groups
  [[:errors "Errors"] [:services "Services"] [:links "Links"] [:pending "Pending steps"]
   [:notes "Notes"] [:result "Result"]])

(def ^:private severities
  {:error ["✗ error" :error] :warn ["● warn " :warn] :ok ["✓ ok   " :ok] :note ["· note " :sub]})

(defn- doctor-lines
  "One titled box for each kind of finding that has any."
  [screen lines boxed? width]
  (let [found (group-by first (map group-of lines))]
    (vec (for [[id title] groups
               :let [items (found id)]
               :when items
               :let [rows (for [[_ severity text] items
                                :let [[word style] (severities severity)]]
                            [(boxes/seg word style) (boxes/seg (str "  " text))])]
               line (if boxed?
                      (boxes/box screen {:title (str title " · " (count items))
                                         :width width
                                         :height (+ 2 (count rows))
                                         :stacked? true}
                                 rows)
                      rows)]
           line))))

(defn- group-of
  "A line doctor printed, as [group severity text]."
  [line]
  (if-let [[_ tag text] (re-matches #"\[(!|OK|WARNING)\] (.*)" line)]
    (cond
      (= tag "OK") [:result :ok text]
      (str/starts-with? text "dangling link") [:links :warn text]
      (str/starts-with? text "unit ") [:services :error text]
      (str/starts-with? text "cannot check user units") [:services :warn text]
      (str/includes? text ": pending: ") [:pending :warn text]
      (= tag "WARNING") [:errors :warn text]
      :else [:errors :error text])
    [:notes :note line]))

(defn- empty-text [{:keys [tab run] :as screen}]
  (cond
    (= tab :log) (if (= :running (:status run)) "Nothing printed yet." "No install has run yet.")
    (nil? (tab screen)) "Press r to run."
    :else "No output."))

(defn- row-style [line]
  (cond
    (str/starts-with? line "[!]") :error
    (str/starts-with? line "[WARNING]") :warn
    (str/starts-with? line "[OK]") :ok))
