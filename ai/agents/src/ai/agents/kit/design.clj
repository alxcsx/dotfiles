(ns ai.agents.kit.design
  "The design log shared by all projects, random design constraints, screenshots and
  the design check."
  (:require [ai.agents.kit.browser :as browser]
            [ai.agents.kit.refs :as refs]
            [ai.agents.kit.refs.common :as common]
            [ai.agents.kit.tells :as tells]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.util Random]))

(def likeness-limit common/likeness-limit)
(def recent-limit 6)
(def grid-size common/grid-size)
(def desktop-size common/desktop-size)
(def phone-size common/phone-size)
(def axes common/axes)

(defn directory [env] (common/directory env))
(defn log-path [env] (common/log-path env))
(defn read-log [env] (common/read-log env))
(defn append! [env entry] (common/append! env entry))
(defn project-root [ctx root] (common/project-root ctx root))
(defn grayscale-grid [ctx png] (common/grayscale-grid ctx png))
(defn correlation [xs ys] (common/correlation xs ys))
(defn similarity [ctx a b] (common/similarity ctx a b))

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
  "Pick one value per axis not in `taken`, excluding recent values when possible.
  `rng` is a java.util.Random."
  ([entries rng] (draw-values entries rng {}))
  ([entries rng taken]
   (let [recent (recent-values entries)]
     (into (array-map)
           (for [[axis choices] axes
                 :when (not (contains? taken axis))]
             (let [excluded (get recent axis #{})
                   fresh (vec (remove excluded choices))
                   pool (if (seq fresh) fresh choices)
                   idx (if (instance? Random rng)
                         (.nextInt ^Random rng (count pool))
                         (mod (long (rng)) (count pool)))]
               [axis (nth pool idx)]))))))

(defn- values-json [values]
  (into (array-map) (map (fn [[k v]] [(name k) v]) values)))

(defn draw!
  "Draw constraints (skipping axes taken by uses of this project and run),
  record them in the log and print them."
  [ctx]
  (let [entries (read-log (:env ctx))
        project (project-root ctx (:design-root ctx))
        run-id (value/present (get-in ctx [:env "ASK_RUN_ID"]))
        taken (refs/taken-axes entries project run-id)
        values (draw-values entries (Random.) taken)
        entry (cond-> (state/omap "at" (common/now ctx)
                                  "kind" "draw"
                                  "id" (str (long (* 1000 (common/now ctx))) "-" (common/token ctx 6))
                                  "project" project
                                  "run_id" run-id
                                  "values" (values-json values))
                (seq taken) (assoc "from" (values-json taken)))]
    (append! (:env ctx) entry)
    (println "DESIGN CONSTRAINTS (drawn by the script; do not reroll):")
    (doseq [[axis _] axes]
      (if-let [ref-id (get taken axis)]
        (println (str "  " (name axis) ": from " ref-id))
        (println (str "  " (name axis) ": " (get values axis)))))
    (println (str "(excluded values from the last " recent-limit " logged designs)"))
    entry))

;; ---------------------------------------------------------------------------
;; shot and similarity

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

(defn closest-line [closest]
  (if closest
    (str "closest: " (or (get-in closest [:entry "id"]) "unknown")
         " desktop=" (common/formatter (:desktop closest))
         " phone=" (common/formatter (:phone closest))
         " max=" (common/formatter (:score closest))
         " (limit " (common/formatter likeness-limit) ")")
    (str "closest: none logged (limit " (common/formatter likeness-limit) ")")))

(defn- target-url [ctx target]
  (cond
    (re-find #"^(?:https?|file)://" target) target
    (str/starts-with? target "data:") target
    :else
    (let [p (fs/absolutize (spec/resolve-dir ctx target))]
      (when-not (fs/exists? p)
        (spec/die (str "design shot: no such file or URL: " target)))
      (.toString (.toURI (fs/file p))))))

(defn- shot-files
  "The {:engine :desktop :phone} files of each engine; only the first goes unnamed."
  [dir suffix engines]
  (map-indexed (fn [i engine]
                 (let [stem (str suffix (when (pos? i) (str "-" engine)))]
                   {:engine engine
                    :desktop (str (fs/path dir (str stem "-desktop.png")))
                    :phone (str (fs/path dir (str stem "-phone.png")))}))
               engines))

(defn shot!
  "Take desktop and phone screenshots of target in every engine of the project, log
  the shot of the first and print paths plus the closest logged design."
  [ctx root {:keys [before target setup]}]
  (let [url (target-url ctx target)
        setup-file (when setup (fs/absolutize (spec/resolve-dir ctx setup)))
        _ (when (and setup-file (not (fs/regular-file? setup-file)))
            (spec/die (str "design shot: no such setup script: " setup)))
        setup-js (some-> setup-file str slurp)
        engines (browser/project-engines (project-root ctx root))
        dir (directory (:env ctx))
        _ (fs/create-dirs dir)
        stamp (long (* 1000 (common/now ctx)))
        suffix (str stamp "-" (common/token ctx 6) (when before "-before"))
        [{:keys [desktop phone]} & others :as files] (shot-files dir suffix engines)]
    (doseq [{:keys [engine desktop phone]} files]
      (browser/screenshots! ctx engine url [(assoc desktop-size :png desktop) (assoc phone-size :png phone)] setup-js))
    (let [root (project-root ctx root)
          shot-entry (cond-> (state/omap "at" (common/now ctx)
                                         "kind" "shot"
                                         "id" suffix
                                         "before" (boolean before)
                                         "project" root
                                         "run_id" (value/present (get-in ctx [:env "ASK_RUN_ID"]))
                                         "url" url
                                         "desktop" desktop
                                         "phone" phone)
                       setup-file (assoc "setup" (str setup-file))
                       before (assoc "tells" (tells/count-tells ctx root)))
          entries (read-log (:env ctx))
          closest (closest-design ctx shot-entry entries)]
      (append! (:env ctx) shot-entry)
      (println (str "desktop: " desktop))
      (println (str "phone: " phone))
      (doseq [{:keys [engine desktop phone]} others]
        (println (str engine " desktop: " desktop))
        (println (str engine " phone: " phone)))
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
                   (and (>= current-tells before-tells) (pos? current-tells))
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
                           (common/formatter sim) ", limit " (common/formatter likeness-limit) ")")}))))

(defn- problems-for [ctx root entries shot]
  (let [project (project-root ctx root)
        before (latest-before entries project shot)
        closest (closest-design ctx shot entries)
        likeness (when (and closest (>= (double (:score closest)) likeness-limit))
                   {:id "design:likeness"
                    :where "design"
                    :message (str "looks too much like logged design "
                                  (get-in closest [:entry "id"])
                                  " (correlation " (common/formatter (:score closest))
                                  ", limit " (common/formatter likeness-limit) ")")})
        draw (when (and (nil? before) (nil? (latest-draw entries project shot)))
               {:id "design:draw"
                :where "design"
                :message "new work needs a draw; run `agent-kit design draw` first"})
        ref-problems (refs/check-problems ctx project entries shot before)]
    {:before before
     :closest closest
     :problems (vec (concat (when likeness [likeness])
                            (if before (before-problems ctx root shot before) [])
                            (when draw [draw])
                            ref-problems))}))

(defn check-design
  "Run the design check: a fresh shot below the likeness limit, a redesign with
  fewer tells and a different before shot, or new work with a draw and references.
  On passing, record the design in the log."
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
                          "); run `agent-kit design shot [--setup script.js] <url|file.html>`")}]
          (let [{:keys [before closest problems]} (problems-for ctx root entries shot)]
            (if (seq problems)
              problems
              (do
                (when-not (already-logged? entries shot)
                  (let [draw (latest-draw entries project shot)
                        entry (state/omap "at" (common/now ctx)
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
       "  agent-kit design shot [--before] <url|file.html>  screenshot at desktop and phone width, compare to the log\n"
       "                                           --setup <script.js> runs in the loaded page first (may await):\n"
       "                                           open popups, expand rows, fill forms\n"
       "                                           (browsers from .agents/browsers: firefox, chromium)\n"
       (refs/usage)))

(defn- shot-options [args]
  (loop [[arg & more] args
         opts {}]
    (case arg
      nil opts
      "--before" (recur more (assoc opts :before true))
      "--setup" (if-let [file (first more)]
                  (recur (rest more) (assoc opts :setup file))
                  (spec/die (str "design shot: --setup needs a script\n" (usage)) 2))
      (recur more (assoc opts :target arg)))))

(defn run-cli
  "Run `agent-kit design <draw|shot|ref|refs|use ...>`; returns an exit code."
  [ctx root args]
  (let [[cmd & rest-args] args]
    (case cmd
      "draw" (do (draw! (assoc ctx :design-root root)) 0)

      "shot"
      (let [{:keys [target] :as opts} (shot-options rest-args)]
        (when-not target
          (spec/die (str "design shot needs a URL or HTML file\n" (usage)) 2))
        (shot! ctx root opts)
        0)

      "ref" (refs/run-ref ctx rest-args)
      "refs" (refs/run-refs ctx rest-args)
      "use" (refs/run-use ctx root rest-args)

      ("-h" "--help" nil) (do (println (usage)) 0)

      (spec/die (str "unknown design command '" cmd "'\n" (usage)) 2))))
