(ns agent.kit.design
  "The design log shared by all projects, random design constraints, screenshots and
  the design check."
  (:require [agent.kit.browser :as browser]
            [agent.kit.tells :as tells]
            [agent.proc :as proc]
            [agent.spec :as spec]
            [agent.state :as state]
            [agent.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.util Random]))

(def likeness-limit
  "Maximum absolute Pearson correlation (32x32 greyscale) between two pages that are
  still 'different enough'. Measured on real pages: example.com vs example.org
  (same layout, different brand) 1.000; example.com vs iana.org 0.106; two local
  layouts 0.087; a minor text edit 1.000; inverted colours 0.999."
  0.90)

(def recent-limit 6)
(def grid-size 32)
(def desktop-size {:width 1440 :height 900})
(def phone-size {:width 390 :height 844 :mobile? true})

(def axes
  "Design axes; the script, not the model, picks one value per axis."
  [[:layout ["asymmetric split" "single measure" "overlapping bands" "sidebar rail"
             "horizontal sequence" "dense grid" "editorial column" "diagonal flow"]]
   [:type ["grotesk sans" "humanist serif" "transitional serif" "geometric sans"
           "monospace-led" "condensed display" "rounded sans" "slab serif"]]
   [:colour ["warm paper and ink" "high-contrast black and white with one signal"
             "muted earth" "cool neutral with vivid accent" "duotone"
             "monochrome with texture" "low saturation pastel" "dark field"]]
   [:density ["airy" "compact" "dense table" "sparse with large type" "layered"]]
   [:media ["large hero image" "small inline illustrations" "iconographic"
            "no image, texture only" "data visualisation" "motion-led intro"]]])

(defn directory [env]
  (state/join-path (state/data-home env) "agent-designs"))

(defn log-path [env]
  (state/join-path (directory env) "designs.jsonl"))

(defn read-log [env]
  (state/read-journal (log-path env)))

(defn append! [env entry]
  (fs/create-dirs (directory env))
  (state/append-jsonl! (log-path env) entry))

(defn- now [ctx]
  (if (:now-fn ctx) ((:now-fn ctx)) (proc/now-seconds)))

(defn- token [ctx n]
  (if (:token-hex ctx)
    ((:token-hex ctx) n)
    (let [sb (StringBuilder.)
          rng (Random.)]
      (dotimes [_ n] (.append sb (format "%x" (.nextInt rng 16))))
      (str sb))))

(defn project-root [ctx root]
  (str (state/resolve-path* (or root (spec/project-root ctx)))))

;; ---------------------------------------------------------------------------
;; draw

(defn recent-values
  "Per-axis values used by the last `recent-limit` entries that carry values."
  [entries]
  (let [recent (take-last recent-limit (filter #(map? (get % "values")) entries))]
    (into {}
          (for [[axis _] axes]
            [axis (set (keep #(get-in % ["values" (name axis)]) recent))]))))

(defn draw-values
  "Pick one value per axis, excluding recent values when possible.
  `rng` is a java.util.Random."
  [entries rng]
  (let [recent (recent-values entries)]
    (into (array-map)
          (for [[axis choices] axes]
            (let [excluded (get recent axis #{})
                  fresh (vec (remove excluded choices))
                  pool (if (seq fresh) fresh choices)
                  idx (if (instance? Random rng)
                        (.nextInt ^Random rng (count pool))
                        (mod (long (rng)) (count pool)))]
              [axis (nth pool idx)])))))

(defn- values-json [values]
  (into (array-map) (map (fn [[k v]] [(name k) v]) values)))

(defn draw!
  "Draw constraints, record them in the log and print them."
  [ctx]
  (let [entries (read-log (:env ctx))
        values (draw-values entries (Random.))
        entry (state/omap "at" (now ctx)
                          "kind" "draw"
                          "id" (str (long (* 1000 (now ctx))) "-" (token ctx 6))
                          "project" (project-root ctx nil)
                          "run_id" (value/present (get-in ctx [:env "ASK_RUN_ID"]))
                          "values" (values-json values))]
    (append! (:env ctx) entry)
    (println "DESIGN CONSTRAINTS (drawn by the script; do not reroll):")
    (doseq [[axis _] axes]
      (println (str "  " (name axis) ": " (get values axis))))
    (println (str "(excluded values from the last " recent-limit " logged designs)"))
    entry))

;; ---------------------------------------------------------------------------
;; shot and similarity

(defn grayscale-grid
  "32x32 greyscale pixels (0-255) of `png` via magick, or nil on failure."
  [ctx png]
  (let [res (spec/run-bytes ctx ["magick" (str png) "-colorspace" "Gray"
                                 "-resize" (str grid-size "x" grid-size "!")
                                 "-depth" "8" "gray:-"])
        expected (* grid-size grid-size)]
    (when (and (zero? (:exit res))
               (>= (alength ^bytes (:out res)) expected))
      (let [raw ^bytes (:out res)]
        (vec (map #(bit-and (aget raw %) 0xff) (range expected)))))))

(defn correlation
  "Pearson correlation of two equal-length numeric sequences (0.0 for constants)."
  [xs ys]
  (let [n (count xs)
        mx (/ (double (reduce + 0 xs)) n)
        my (/ (double (reduce + 0 ys)) n)
        [sxy sxx syy]
        (reduce (fn [[a b c] [x y]]
                  (let [dx (- x mx) dy (- y my)]
                    [(+ a (* dx dy)) (+ b (* dx dx)) (+ c (* dy dy))]))
                [0.0 0.0 0.0]
                (map vector xs ys))]
    (if (or (zero? sxx) (zero? syy))
      0.0
      (/ sxy (Math/sqrt (* sxx syy))))))

(defn similarity
  "Absolute Pearson correlation (either polarity) of two PNGs, or nil."
  [ctx a b]
  (when (and a b (fs/regular-file? a) (fs/regular-file? b))
    (let [ga (grayscale-grid ctx a)
          gb (grayscale-grid ctx b)]
      (when (and ga gb)
        (Math/abs (double (correlation ga gb)))))))

(defn closest-design
  "Closest logged design of another project to the shot `{:desktop :phone}` (a page may
  look like its own earlier version; `before-problems` covers redesigns), by correlation of
  greyscale 32x32 grids. Returns {:entry :desktop :phone :score} or nil."
  [ctx shot entries]
  (let [candidates (filter #(and (= "design" (get % "kind"))
                                 (not= (get % "project") (get shot "project"))
                                 (not= (get % "desktop") (or (:desktop shot) (get shot "desktop")))
                                 (not= (get % "id") (or (:id shot) (get shot "id"))))
                           entries)]
    (->> candidates
         (map (fn [entry]
                (let [dd (similarity ctx (or (:desktop shot) (get shot "desktop")) (get entry "desktop"))
                      dp (similarity ctx (or (:phone shot) (get shot "phone")) (get entry "phone"))
                      score (apply max (remove nil? [dd dp 0.0]))]
                  {:entry entry :desktop dd :phone dp :score score})))
         (sort-by :score >)
         first)))

(defn- formatter [value]
  (if (number? value) (format "%.3f" (double value)) "n/a"))

(defn closest-line [closest]
  (if closest
    (str "closest: " (or (get-in closest [:entry "id"]) "unknown")
         " desktop=" (formatter (:desktop closest))
         " phone=" (formatter (:phone closest))
         " max=" (formatter (:score closest))
         " (limit " (formatter likeness-limit) ")")
    (str "closest: none logged (limit " (formatter likeness-limit) ")")))

(defn- target-url [ctx target]
  (cond
    (re-find #"^(?:https?|file)://" target) target
    (str/starts-with? target "data:") target
    :else
    (let [p (fs/absolutize (spec/resolve-dir ctx target))]
      (when-not (fs/exists? p)
        (spec/die (str "design shot: no such file or URL: " target)))
      (.toString (.toURI (fs/file p))))))

(defn shot!
  "Take desktop and phone screenshots of target, log the shot and print paths plus
  the closest logged design."
  [ctx root {:keys [before target]}]
  (let [url (target-url ctx target)
        dir (directory (:env ctx))
        _ (fs/create-dirs dir)
        stamp (long (* 1000 (now ctx)))
        suffix (str stamp "-" (token ctx 6) (when before "-before"))
        desktop (str (fs/path dir (str suffix "-desktop.png")))
        phone (str (fs/path dir (str suffix "-phone.png")))]
    (browser/screenshots! ctx url [(assoc desktop-size :png desktop) (assoc phone-size :png phone)])
    (let [root (project-root ctx root)
          shot-entry (cond-> (state/omap "at" (now ctx)
                                         "kind" "shot"
                                         "id" suffix
                                         "before" (boolean before)
                                         "project" root
                                         "run_id" (value/present (get-in ctx [:env "ASK_RUN_ID"]))
                                         "url" url
                                         "desktop" desktop
                                         "phone" phone)
                       before (assoc "tells" (tells/count-tells ctx root)))
          entries (read-log (:env ctx))
          closest (closest-design ctx shot-entry entries)]
      (append! (:env ctx) shot-entry)
      (println (str "desktop: " desktop))
      (println (str "phone: " phone))
      (println (closest-line closest))
      (when before
        (println (str "tells before: " (get shot-entry "tells"))))
      (assoc shot-entry :closest closest))))

;; ---------------------------------------------------------------------------
;; check

(defn- last-ui-edit
  "Seconds of the newest modification among changed UI files (or their parent)."
  [root changed]
  (reduce (fn [latest rel]
            (let [p (fs/path root rel)
                  target (if (fs/exists? p) p (or (fs/parent p) (fs/path root)))
                  ms (try (fs/file-time->millis (fs/last-modified-time target))
                          (catch Exception _ 0))]
              (max latest (/ (double ms) 1000.0))))
          0.0 changed))

(defn- latest-shot [entries project min-time]
  (->> entries
       (filter #(and (= "shot" (get % "kind"))
                     (not (true? (get % "before")))
                     (= project (get % "project"))
                     (>= (double (get % "at" 0)) (double min-time))))
       (sort-by #(get % "at" 0))
       last))

(defn- latest-before [entries project shot]
  (->> entries
       (filter #(and (= "shot" (get % "kind"))
                     (true? (get % "before"))
                     (= (get % "run_id") (get shot "run_id"))
                     (= project (get % "project"))
                     (<= (double (get % "at" 0)) (double (get shot "at" 0)))))
       (sort-by #(get % "at" 0))
       last))

(defn- latest-draw [entries project shot]
  (->> entries
       (filter #(and (= "draw" (get % "kind"))
                     (= (get % "run_id") (get shot "run_id"))
                     (= project (get % "project"))
                     (<= (double (get % "at" 0)) (double (get shot "at" 0)))))
       (sort-by #(get % "at" 0))
       last))

(defn- already-logged? [entries shot]
  (boolean
   (some #(and (= "design" (get % "kind"))
               (= (get % "desktop") (get shot "desktop")))
         entries)))

(defn- before-problems [ctx root shot before]
  (let [problems []
        before-tells (long (or (get before "tells") 0))
        current-tells (tells/count-tells ctx root)
        problems (cond-> problems
                   (>= current-tells before-tells)
                   (conj {:id "design:tells"
                          :where "design"
                          :message (str "redesign must have fewer tells than before (before "
                                        before-tells ", now " current-tells ")")}))
        sim (apply max (remove nil?
                               [(similarity ctx (get shot "desktop") (get before "desktop"))
                                (similarity ctx (get shot "phone") (get before "phone"))
                                0.0]))]
    (cond-> problems
      (>= (double sim) likeness-limit)
      (conj {:id "design:before-likeness"
             :where "design"
             :message (str "still looks like its before shot (correlation "
                           (formatter sim) ", limit " (formatter likeness-limit) ")")}))))

(defn- problems-for [ctx root entries shot]
  (let [project (project-root ctx root)
        before (latest-before entries project shot)
        closest (closest-design ctx shot entries)
        likeness (when (and closest (>= (double (:score closest)) likeness-limit))
                   {:id "design:likeness"
                    :where "design"
                    :message (str "looks too much like logged design "
                                  (get-in closest [:entry "id"])
                                  " (correlation " (formatter (:score closest))
                                  ", limit " (formatter likeness-limit) ")")})
        draw (when (and (nil? before) (nil? (latest-draw entries project shot)))
               {:id "design:draw"
                :where "design"
                :message "new work needs a draw; run `agent-kit design draw` first"})]
    {:before before
     :closest closest
     :problems (vec (concat (when likeness [likeness])
                            (if before (before-problems ctx root shot before) [])
                            (when draw [draw])))}))

(defn check-design
  "Run the design check: a fresh shot below the likeness limit, a redesign with
  fewer tells and a different before shot, or new work with a draw. On passing,
  record the design in the log."
  [ctx {:keys [root changed]}]
  (let [ui-changed (filterv tells/ui-file? changed)]
    (cond
      (empty? ui-changed)
      {:skipped "no UI files changed"}

      (nil? ((:which-fn ctx) "magick"))
      {:skipped "magick not found"}

      :else
      (let [env (:env ctx)
            project (project-root ctx root)
            entries (read-log env)
            edit-time (last-ui-edit root ui-changed)
            shot (latest-shot entries project edit-time)]
        (if (nil? shot)
          [{:id "design:shot"
            :where "design"
            :message (str "no screenshot newer than the last UI edit ("
                          (str/join ", " ui-changed)
                          "); run `agent-kit design shot <url|file.html>`")}]
          (let [{:keys [before closest problems]} (problems-for ctx root entries shot)]
            (if (seq problems)
              problems
              (do
                (when-not (already-logged? entries shot)
                  (let [draw (latest-draw entries project shot)
                        entry (state/omap "at" (now ctx)
                                          "kind" "design"
                                          "id" (get shot "id")
                                          "project" project
                                          "run_id" (get shot "run_id")
                                          "desktop" (get shot "desktop")
                                          "phone" (get shot "phone")
                                          "url" (get shot "url")
                                          "values" (get draw "values")
                                          "before" (when before (get before "id"))
                                          "closest" (when closest
                                                      {"id" (get-in closest [:entry "id"])
                                                       "correlation" (:score closest)}))]
                    (append! env entry)))
                []))))))))

(defn check
  "Check registry entry for 'design'."
  [{:keys [root changed ctx]}]
  (check-design ctx {:root root :changed changed}))

;; ---------------------------------------------------------------------------
;; CLI

(defn usage []
  (str "  agent-kit design draw                    draw layout, type, colour, density and image constraints\n"
       "  agent-kit design shot [--before] <url|file.html>  screenshot at desktop and phone width, compare to the log"))

(defn run-cli
  "Run `agent-kit design <draw|shot ...>`; returns an exit code."
  [ctx root args]
  (let [[cmd & rest-args] args]
    (case cmd
      "draw" (do (draw! (assoc ctx :design-root root)) 0)

      "shot"
      (let [before? (= "--before" (first rest-args))
            target (first (if before? (rest rest-args) rest-args))]
        (when-not target
          (spec/die (str "design shot needs a URL or HTML file\n" (usage)) 2))
        (shot! ctx root {:before before? :target target})
        0)

      ("-h" "--help" nil) (do (println (usage)) 0)

      (spec/die (str "unknown design command '" cmd "'\n" (usage)) 2))))
