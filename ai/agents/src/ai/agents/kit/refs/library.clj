(ns ai.agents.kit.refs.library
  "Reference library store, validation, accent-folded search and contact sheets."
  (:require [ai.agents.kit.refs.common :as common]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.file CopyOption Files StandardCopyOption]
           [java.text Normalizer Normalizer$Form]
           [java.util Locale]))

(def page-types #{"app" "slides" "landing"})
(def density-levels #{"airy" "medium" "dense"})
(def default-limit 6)
(def max-limit 50)

(def ^:private describe-keys #{"mood" "structure" "distinctive" "tags" "type" "density"})
(def ^:private max-field-chars 400)
(def ^:private max-tags 20)
(def ^:private max-tag-chars 40)

(def magick-limits
  ["-limit" "memory" "256MiB"
   "-limit" "map" "512MiB"
   "-limit" "disk" "512MiB"
   "-limit" "area" "64MP"
   "-limit" "width" "16384"
   "-limit" "height" "16384"
   "-limit" "time" "30"])

(def ^:private stop-words
  "Folded English and Portuguese words that say nothing about a design."
  (set (str/split (str "an and are as at be by can do does for from how in into is it its of on or our that the "
                       "their this to we what when where which who why with you your "
                       "ao aos as com como da das de do dos em entre esta este isso na nas no nos os ou para pela "
                       "pelo por qual quando que se sem seu sua um uma umas uns "
                       "design interface page screen site website work works "
                       "funciona pagina tela")
                  #" ")))

(declare move-dir! delete-dir-no-follow! card-tokens brief-tokens check-filters!)

(defn refs-dir [env]
  (state/join-path (common/directory env) "refs"))

(defn valid-id?
  "True for a safe ref id: lowercase ASCII letters, digits and hyphens, 2-64 chars."
  [id]
  (and (string? id)
       (boolean (re-matches #"[a-z0-9][a-z0-9-]{1,63}" id))))

(defn ref-dir
  "Return the validated directory path for `id` inside the refs store, or die."
  [env id]
  (when-not (valid-id? id)
    (spec/die (str "invalid ref id '" id "' (must match [a-z0-9][a-z0-9-]{1,63})") 2))
  (let [base (fs/normalize (fs/absolutize (refs-dir env)))
        target (fs/normalize (fs/absolutize (fs/path base id)))]
    (when-not (= base (fs/parent target))
      (spec/die (str "invalid ref id '" id "': escapes store") 2))
    (str target)))

(defn fold-text
  "Lowercase and strip diacritics (Portuguese and English)."
  [s]
  (if (string? s)
    (-> (Normalizer/normalize s Normalizer$Form/NFD)
        (str/replace #"\p{M}+" "")
        (.toLowerCase Locale/ROOT))
    ""))

(defn fold-tokens
  "Folded alphanumeric word tokens (length >= 2)."
  [s]
  (->> (str/split (fold-text s) #"[^a-z0-9]+")
       (filter #(>= (count %) 2))
       vec))

(defn sanitize-text
  "Strip control characters and collapse whitespace for safe terminal display."
  ([s] (sanitize-text s nil))
  ([s max-len]
   (let [clean (-> (if (string? s) s "")
                   (str/replace #"[\p{Cntrl}]" " ")
                   (str/replace #"\s+" " ")
                   str/trim)]
     (if (and (integer? max-len) (> (count clean) max-len))
       (str (subs clean 0 (max 0 (- max-len 1))) "…")
       clean))))

(defn make-id
  "Readable slug of host or file name plus an 8-hex SHA-1 suffix of `canonical-source`."
  [label canonical-source]
  (let [raw-slug (-> (fold-text label)
                     (str/replace #"[^a-z0-9]+" "-")
                     (str/replace #"^-+|-+$" ""))
        trimmed (if (> (count raw-slug) 28)
                  (str/replace (subs raw-slug 0 28) #"-+$" "")
                  raw-slug)
        slug (if (empty? trimmed) "ref" trimmed)
        digest (subs (state/sha1-hex canonical-source) 0 8)]
    (str slug "-" digest)))

(defn card-path [env id]
  (state/join-path (ref-dir env id) "card.json"))

(defn read-card [env id]
  (let [p (card-path env id)
        card (when (fs/regular-file? p) (state/read-json p))]
    (when (map? card) card)))

(defn list-cards
  "All valid cards in the library, newest first."
  [env]
  (let [base (refs-dir env)]
    (if-not (fs/directory? base)
      []
      (->> (fs/list-dir base)
           (keep (fn [entry]
                   (let [id (str (fs/file-name entry))]
                     (when (and (not (str/starts-with? id "."))
                                (valid-id? id)
                                (fs/directory? entry))
                       (let [card (state/read-json (fs/path entry "card.json"))]
                         (when (map? card) card))))))
           (sort-by #(double (or (get % "at") 0.0)) >)
           vec))))

(defn commit-dir!
  "Write `card` into `tmp-dir` and atomically place `tmp-dir` at `<refs-dir>/<id>`.
  Replaces an existing card directory safely (restoring backup on failure)."
  [env id tmp-dir card]
  (let [dest (ref-dir env id)
        parent (refs-dir env)]
    (fs/create-dirs parent)
    (state/write-json! (fs/path tmp-dir "card.json") card)
    (if (fs/exists? dest)
      (let [backup (str (fs/path parent (str ".old-" id "-" (System/nanoTime))))]
        (try
          (move-dir! dest backup false)
          (move-dir! tmp-dir dest false)
          (try (fs/delete-tree backup) (catch Exception _ nil))
          card
          (catch Exception e
            (when (and (fs/exists? backup) (not (fs/exists? dest)))
              (try (move-dir! backup dest false) (catch Exception _ nil)))
            (throw e))))
      (do
        (move-dir! tmp-dir dest true)
        card))))

(defn card-png-paths
  "Existing absolute PNG paths of `card` in display order."
  [env card]
  (let [id (get card "id")]
    (when (valid-id? id)
      (let [dir (ref-dir env id)
            caps (get card "captures")
            rels (when (map? caps)
                   (concat (keep #(get caps %) ["desktop" "phone" "slides" "image" "contact"])
                           (when (sequential? (get caps "pages")) (get caps "pages"))))]
        (->> rels
             (filter string?)
             distinct
             (map #(str (fs/path dir %)))
             (filter fs/regular-file?)
             vec)))))

(defn likeness-png-paths
  "Existing content PNG paths of `card` used for likeness comparison."
  [env card]
  (let [id (get card "id")]
    (when (valid-id? id)
      (let [dir (ref-dir env id)
            caps (get card "captures")
            pages (when (and (map? caps) (sequential? (get caps "pages")))
                    (filter string? (get caps "pages")))
            single (when (map? caps)
                     (keep #(get caps %) ["desktop" "phone" "slides" "image"]))
            rels (cond
                   (seq single) single
                   (seq pages) pages
                   (and (map? caps) (string? (get caps "contact"))) [(get caps "contact")]
                   :else [])]
        (->> rels
             distinct
             (map #(str (fs/path dir %)))
             (filter fs/regular-file?)
             vec)))))

(defn primary-image-path
  "Best single PNG representing `card` on a contact sheet, or nil."
  [env card]
  (let [id (get card "id")]
    (when (valid-id? id)
      (let [dir (ref-dir env id)
            caps (get card "captures")
            candidates (when (map? caps)
                         (concat (keep #(get caps %) ["desktop" "slides" "image" "contact"])
                                 (when (sequential? (get caps "pages")) (get caps "pages"))
                                 (keep #(get caps %) ["phone"])))]
        (->> candidates
             (filter string?)
             (map #(str (fs/path dir %)))
             (filter fs/regular-file?)
             first)))))

(defn validate-description
  "Validate and normalize a `design ref describe` JSON object. Dies on unknown keys
  or out-of-bounds values."
  [raw]
  (when-not (map? raw)
    (spec/die "design ref describe: input must be a JSON object" 2))
  (let [unknown (remove describe-keys (keys raw))]
    (when (seq unknown)
      (spec/die (str "design ref describe: unknown key(s): " (str/join ", " (sort unknown))
                     " (allowed: mood, structure, distinctive, tags, type, density)") 2)))
  (let [check-str (fn [k]
                    (when (contains? raw k)
                      (let [v (get raw k)]
                        (when-not (string? v)
                          (spec/die (str "design ref describe: '" k "' must be a string") 2))
                        (when (> (count v) max-field-chars)
                          (spec/die (str "design ref describe: '" k "' exceeds " max-field-chars " characters") 2))
                        (sanitize-text v))))
        mood (check-str "mood")
        structure (check-str "structure")
        distinctive (check-str "distinctive")
        tags (when (contains? raw "tags")
               (let [v (get raw "tags")]
                 (when-not (sequential? v)
                   (spec/die "design ref describe: 'tags' must be a list of strings" 2))
                 (when (> (count v) max-tags)
                   (spec/die (str "design ref describe: 'tags' exceeds " max-tags " items") 2))
                 (vec (distinct
                       (keep (fn [item]
                               (when-not (string? item)
                                 (spec/die "design ref describe: each tag must be a string" 2))
                               (when (> (count item) max-tag-chars)
                                 (spec/die (str "design ref describe: tag exceeds " max-tag-chars " characters") 2))
                               (value/present (str/lower-case (sanitize-text item))))
                             v)))))
        page-type (when (contains? raw "type")
                    (let [v (get raw "type")]
                      (when-not (contains? page-types v)
                        (spec/die (str "design ref describe: 'type' must be one of: "
                                       (str/join ", " (sort page-types))) 2))
                      v))
        density (when (contains? raw "density")
                  (let [v (get raw "density")]
                    (when-not (contains? density-levels v)
                      (spec/die (str "design ref describe: 'density' must be one of: "
                                     (str/join ", " (sort density-levels))) 2))
                    v))]
    {:description (cond-> (state/omap)
                    (some? mood) (assoc "mood" mood)
                    (some? structure) (assoc "structure" structure)
                    (some? distinctive) (assoc "distinctive" distinctive)
                    (some? tags) (assoc "tags" tags))
     :type page-type
     :density density}))

(defn describe!
  "Merge validated judgement into `card.json` of `id` and return the updated card."
  [env id raw]
  (let [card (or (read-card env id)
                 (spec/die (str "design ref describe: unknown ref '" id "'") 2))
        {:keys [description type density]} (validate-description raw)
        _ (when (and (some? density) (some? (get-in card ["measured" "density_score"])))
            (spec/die "design ref describe: cannot override measured density" 2))
        existing (let [d (get card "description")] (if (map? d) d (state/omap)))
        merged (merge existing description)
        updated (cond-> (assoc card "description" merged)
                  (some? type) (assoc "type" type)
                  (some? density) (assoc "density" density))]
    (state/write-json! (card-path env id) updated)
    updated))

(defn remove!
  "Delete the single card folder for `id`, refusing unknown ids and symlinks.
  Returns the removed card map."
  [env id]
  (let [dir (ref-dir env id)
        p (fs/path dir)]
    (when (fs/sym-link? p)
      (spec/die (str "design ref rm: refusing symlink for ref '" id "'") 2))
    (when-not (fs/directory? p {:nofollow-links true})
      (spec/die (str "design ref rm: unknown ref '" id "'") 2))
    (let [card (or (read-card env id)
                   (spec/die (str "design ref rm: unknown ref '" id "'") 2))]
      (delete-dir-no-follow! p)
      card)))

(defn search
  "Rank cards by rarity-weighted word overlap over title, why, description, tags,
  fonts and type, with accent folding and optional type/density/limit filters.
  Returns {:cards [...] :fallback? bool :total int}."
  [env {:keys [brief type density limit]}]
  (check-filters! type density)
  (let [lim (cond
              (nil? limit) default-limit
              (and (integer? limit) (<= 1 limit max-limit)) limit
              :else (spec/die (str "design refs: --limit must be an integer between 1 and " max-limit) 2))
        all-cards (list-cards env)
        by-type (if type (filterv #(= type (get % "type")) all-cards) all-cards)
        filtered (if density (filterv #(= density (get % "density")) by-type) by-type)
        q-tokens (brief-tokens brief)]
    (if (empty? q-tokens)
      {:cards (vec (take lim filtered)) :fallback? false :total (count filtered)}
      (let [n (count all-cards)
            card-toks (into {} (map (fn [c] [(get c "id") (card-tokens c)]) all-cards))
            df (reduce (fn [acc toks]
                         (reduce (fn [m t] (update m t (fnil inc 0))) acc toks))
                       {} (vals card-toks))
            idf (fn [t] (+ 1.0 (Math/log (/ (double (inc n)) (double (inc (get df t 0)))))))
            scored (->> filtered
                        (keep (fn [card]
                                (let [toks (get card-toks (get card "id") #{})
                                      score (reduce (fn [s t]
                                                      (if (contains? toks t) (+ s (idf t)) s))
                                                    0.0 q-tokens)]
                                  (when (pos? score)
                                    {:card card :score score :at (double (or (get card "at") 0.0))}))))
                        (sort-by (fn [{:keys [score at]}] [(- score) (- at)])))]
        (if (seq scored)
          {:cards (vec (take lim (map :card scored))) :fallback? false :total (count scored)}
          (let [pool (if (seq filtered) filtered by-type)]
            {:cards (vec (take lim pool)) :fallback? true :total 0}))))))

(defn catalog
  "Every card matching the optional type/density filters, grouped by type, then by id."
  [env {:keys [type density]}]
  (check-filters! type density)
  (->> (list-cards env)
       (filter #(and (or (nil? type) (= type (get % "type")))
                     (or (nil? density) (= density (get % "density")))))
       (sort-by (juxt #(str (get % "type")) #(str (get % "id"))))
       vec))

(def montage-font
  "Homebrew ImageMagick finds no default font for labels, so name one that macOS ships."
  (let [font "/System/Library/Fonts/Geneva.ttf"]
    (if (fs/exists? font) ["-font" font] [])))

(defn build-contact-sheet!
  "Render one labelled contact sheet PNG for `cards` via magick montage.
  Returns the absolute PNG path, or nil when no images or magick are available."
  [ctx env cards]
  (let [items (vec (keep (fn [card]
                           (let [id (get card "id")
                                 img (primary-image-path env card)]
                             (when (and (valid-id? id) img)
                               [id img])))
                         cards))]
    (when (and (seq items) ((:which-fn ctx) "magick"))
      (let [sheets-dir (state/join-path (refs-dir env) ".sheets")
            _ (fs/create-dirs sheets-dir)
            sig (subs (state/sha1-hex
                       (str/join "\n" (map (fn [[id img]]
                                             (str id ":" img ":"
                                                  (try (fs/file-time->millis (fs/last-modified-time img))
                                                       (catch Exception _ 0))))
                                           items)))
                      0 12)
            out-path (state/join-path sheets-dir (str "sheet-" sig ".png"))
            tmp-path (str (fs/create-temp-file {:dir sheets-dir :prefix ".sheet-" :suffix ".png"}))
            args (into (into ["magick" "montage"] (concat magick-limits montage-font))
                       (concat (mapcat (fn [[id img]] ["-label" id (str "png:" img)]) items)
                               ["-tile" "3x" "-geometry" "400x260+12+12"
                                "-background" "#f5f5f5" (str "png:" tmp-path)]))]
        (try
          (let [res (spec/run ctx args {:timeout 30})]
            (when (and (zero? (:exit res)) (fs/regular-file? tmp-path))
              (fs/move tmp-path out-path {:replace-existing true :atomic-move true})
              out-path))
          (finally
            (fs/delete-if-exists tmp-path)))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- move-dir! [from to atomic?]
  (let [opts (if atomic?
               [StandardCopyOption/ATOMIC_MOVE]
               [StandardCopyOption/REPLACE_EXISTING])]
    (try
      (Files/move (fs/path from) (fs/path to) (into-array CopyOption opts))
      (catch java.io.IOException e
        (if atomic?
          (Files/move (fs/path from) (fs/path to) (into-array CopyOption []))
          (throw e))))))

(defn- delete-dir-no-follow! [root-path]
  (doseq [entry (fs/list-dir root-path)]
    (if (and (not (fs/sym-link? entry))
             (fs/directory? entry {:nofollow-links true}))
      (delete-dir-no-follow! entry)
      (fs/delete entry)))
  (fs/delete root-path))

(defn- check-filters! [type density]
  (when (and (some? type) (not (contains? page-types type)))
    (spec/die (str "design refs: invalid --type '" type "' (expected app, slides, or landing)") 2))
  (when (and (some? density) (not (contains? density-levels density)))
    (spec/die (str "design refs: invalid --density '" density "' (expected airy, medium, or dense)") 2)))

(defn- brief-tokens
  "Distinct search words of `brief` without stop words, unless nothing else is left."
  [brief]
  (let [tokens (vec (distinct (fold-tokens brief)))]
    (or (not-empty (vec (remove stop-words tokens))) tokens)))

(defn- card-tokens [card]
  (let [desc (let [d (get card "description")] (if (map? d) d {}))
        fonts (get-in card ["measured" "fonts"])
        font-names (when (sequential? fonts) (keep #(when (map? %) (get % "family")) fonts))
        tags (when (sequential? (get desc "tags")) (filter string? (get desc "tags")))
        parts (concat [(get card "title")
                       (get card "by")
                       (get card "why")
                       (get card "type")
                       (get desc "mood")
                       (get desc "structure")
                       (get desc "distinctive")]
                      tags
                      font-names)]
    (into #{} (mapcat fold-tokens) (filter string? parts))))
