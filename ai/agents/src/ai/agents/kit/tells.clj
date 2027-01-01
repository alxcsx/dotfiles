(ns ai.agents.kit.tells
  "The tells check: generic AI-look patterns in added lines of UI files."
  (:require [ai.agents.kit.support :as support]
            [ai.agents.spec :as spec]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def ui-exts
  #{"html" "htm" "css" "scss" "sass" "less" "vue" "svelte" "jsx" "tsx" "astro" "heex" "leex"})

(def ui-dirs
  #{"components" "pages" "views" "styles" "css" "scss" "ui" "layouts" "templates" "public" "static"})

(def ^:private phoenix-view-re
  "Phoenix files that hold markup: HTML EEx templates, and web-layer modules that embed ~H."
  #"\.html\.eex$|(?:^|/)\w+_web/(?:.*/)?(?:(?:live|components)/.*|\w+_(?:html|live|component))\.ex$")

(defn ui-file?
  "True when `rel` is a UI source file (and not a test file)."
  [rel]
  (let [rel (str rel)
        ext (some-> (fs/extension rel) str/lower-case)]
    (and (not (support/test-file? rel))
         (not (re-find #"(?:^|/)(?:node_modules|vendor)/|\.min\.[a-z]+$" rel))
         (or (contains? ui-exts ext)
             (boolean (re-find phoenix-view-re rel))
             (and (contains? #{"js" "mjs" "cjs" "ts"} ext)
                  (some ui-dirs (str/split rel #"/")))
             (= "svg" ext)))))

(defn ui-files
  "UI files currently in the project under `root` (git listed plus untracked)."
  [ctx root]
  (let [res (spec/run ctx ["git" "-C" (str root) "ls-files" "--cached" "--others" "--exclude-standard"])
        listed (if (zero? (:exit res))
                 (str/split (:out res) #"\n")
                 (mapv str (fs/glob root "**/*")))]
    (vec (sort (filter #(and (ui-file? %)
                             (fs/regular-file? (fs/path root %)))
                       (distinct (remove empty? listed)))))))

(def structure-order
  ["rounded-card-grid" "number-markers" "accented-headline" "eyebrow" "emoji-icon"
   "purple-gradient" "gradient-text" "stock-font" "backdrop-blur" "hover-scale"])

(def ^:private stock-font-re
  (re-pattern (str "(?i)\\b(?:Inter|Roboto|Arial|Helvetica Neue|Helvetica|Segoe UI|Poppins|Montserrat|Open Sans"
                   "|Lato|Nunito|DM Sans|Plus Jakarta Sans|system-ui|-apple-system)\\b")))

(def ^:private generic-family-re
  (re-pattern (str "(?i)^(?:sans-serif|serif|monospace|cursive|fantasy|system-ui|-apple-system"
                   "|BlinkMacSystemFont|ui-sans-serif|ui-serif|ui-monospace)$")))

(def ^:private purple
  (str "(?:purple|indigo|violet|fuchsia|#7c3aed|#6366f1|#4f46e5|#4338ca|#8b5cf6|#a855f7"
       "|#c026d3|#d946ef|#9333ea|#6d28d9)"))

(def ^:private purple-re (re-pattern (str "(?i)" purple)))

(def ^:private purple-gradient-re
  (re-pattern (str "(?i)(?:linear|radial|conic)-gradient\\([^)]*" purple)))

(def ^:private gradient-text-re
  (re-pattern (str "(?i)background-clip\\s*:\\s*text|bg-clip-text"
                   "|-webkit-text-fill-color\\s*:\\s*transparent")))

(def ^:private accented-tag-re
  (re-pattern (str "(?i)<h[1-3][^>]*>[^<]*<(?:span|em|strong)[^>]*"
                   "(?:accent|highlight|gradient|text-(?:primary|accent|brand|purple|indigo|violet)|color)"
                   "[^>]*>[^<]+</(?:span|em|strong)>")))

(def ^:private accented-class-re
  (re-pattern (str "(?i)<h[1-3][^>]*>[^<]*<span[^>]*class=[\"'][^\"']*"
                   "(?:accent|highlight|gradient|primary|purple|indigo|violet)[^\"']*[\"'][^>]*>[^<]+</span>")))

(def ^:private emoji-re
  "Characters shown as emoji; typographic symbols such as ✕ or ★ are not."
  #"\p{IsEmoji_Presentation}|\p{IsEmoji}\x{FE0F}")

(def ^:private rounded-re
  #"border-radius\s*:(?!\s*0\s*[;}])|(?<![-\w$.@])rounded(?!-none)(?:-[\w\[\]./]+)?(?=[\s\"'`]|$)")

(def ^:private shadow-re
  #"box-shadow\s*:(?!\s*(?:none|inset)\b)|(?<![-\w$.@])shadow(?!-none)(?:-[\w\[\]./]+)?(?=[\s\"'`]|$)")

(def ^:private uppercase-re
  #"text-transform\s*:\s*uppercase|(?<![-\w$.@])uppercase(?=[\s\"'`]|$)")

(def ^:private tracked-re
  #"letter-spacing\s*:(?!\s*(?:0|normal)\s*[;}])|(?<![-\w$.@])tracking-")

(def ^:private hover-re #":hover|hover:")

(def ^:private scale-re #"(?<!\w)scale\(|hover:scale-")

(def ^:private gradient-re #"(?i)(?:linear|radial|conic)-gradient\(|bg-gradient")

(defn- tokens [line]
  (set (re-seq #"[A-Za-z0-9:\[\]/_.-]+" line)))

(defn- accent-word? [line]
  (boolean
   (or (re-find accented-tag-re line)
       (re-find accented-class-re line)
       (re-find #"(?i)\b(?:accent|highlight)\w*\s*:\s*[^;]*(?:purple|indigo|violet|#7c3aed|#6366f1|#4f46e5)" line))))

(defn- emoji-icon? [line]
  (and (re-find emoji-re line)
       (boolean (or (re-find #"<[a-zA-Z]" line)
                    (re-find #"class=|className=|icon|aria-label|title=" line)))))

(defn- line-tells
  "Simple single-line tells: [{:kind :detail}]."
  [line]
  (let [toks (tokens line)
        font-decl (re-find #"(?i)font-family\s*:([^;\n]*)" line)
        stock-font (or (when font-decl
                         (let [v (second font-decl)
                               first-family (-> (str/split v #",") first str/trim
                                                (str/replace #"^[\"']+|[\"']+$" ""))]
                           (or (re-find stock-font-re first-family)
                               (when (re-find generic-family-re first-family)
                                 first-family))))
                       (when (str/includes? line "fonts.googleapis.com/css")
                         (some #(re-find stock-font-re (str/replace (second %) "+" " "))
                               (re-seq #"family=([^:&\"']+)" line)))
                       (when (contains? toks "font-sans")
                         "font-sans"))
        purple? (or (re-find purple-gradient-re line)
                    (re-find #"(?i)(?:bg-gradient|from-|to-|via-)(?:purple|indigo|violet|fuchsia)" line)
                    (re-find #"(?i)(?:purple|indigo|violet)[^;\n]*(?:linear|radial)-gradient" line))]
    (cond-> []
      (or (re-find #"(?i)>\s*0[1-3]\s*<" line)
          (re-find #"^\s*0[1-3][.):\s]\s*\S" line)
          (re-find #"(?i)[\"']0[1-3][.:)]?[\"']" line)
          (re-find #"(?i)(?:step|item|number|index)[-_]?(?:number|num|marker)[^0-9]{0,20}0[1-3]\b" line))
      (conj {:kind "number-markers" :detail "01/02/03 marker"})

      (accent-word? line)
      (conj {:kind "accented-headline" :detail "one accented headline word"})

      (emoji-icon? line)
      (conj {:kind "emoji-icon" :detail "emoji used as icon"})

      (boolean purple?)
      (conj {:kind "purple-gradient" :detail "purple/indigo gradient"})

      (boolean (re-find gradient-text-re line))
      (conj {:kind "gradient-text" :detail "gradient text"})

      (boolean stock-font)
      (conj {:kind "stock-font" :detail (str "stock font stack (" stock-font ")")})

      (boolean (re-find #"(?i)backdrop-filter\s*:[^;]*blur|-webkit-backdrop-filter\s*:[^;]*blur|backdrop-blur" line))
      (conj {:kind "backdrop-blur" :detail "backdrop blur"}))))

(defn- runs
  "Split lines into runs of consecutive line numbers."
  [lines]
  (reduce (fn [acc {:keys [line] :as l}]
            (if (and (seq acc) (= line (inc (:line (last (peek acc))))))
              (update acc (dec (count acc)) conj l)
              (conj acc [l])))
          [] (sort-by :line lines)))

(defn- blocks
  "Cut a run of lines into CSS rules and markup tags, each a seq of {:line :text},
  so that a tell never joins properties of unrelated elements."
  [lines]
  (->> lines
       (mapcat (fn [{:keys [line text]}]
                 (map (fn [part] {:line line :text part})
                      (str/split text #"(?<=\})|(?<=[^\s=]>)|(?=<[a-zA-Z])"))))
       (reduce (fn [acc {:keys [text] :as part}]
                 (let [open (if (re-find #"^<[a-zA-Z]" text) (conj acc []) acc)
                       acc (conj (pop open) (conj (peek open) part))]
                   (if (re-find #"\}$|[^\s=]>$" text) (conj acc []) acc)))
               [[]])
       (remove empty?)))

(defn- block-tells
  "Tells made of two properties of one element: a CSS rule or a tag's class list."
  [block]
  (let [line-of (fn [re] (some (fn [{:keys [line text]}] (when (re-find re text) line)) block))]
    (for [[kind detail at with] [["rounded-card-grid" "rounded, shadowed card/block" shadow-re rounded-re]
                                 ["eyebrow" "uppercase tracked eyebrow label" tracked-re uppercase-re]
                                 ["hover-scale" "hover scale" scale-re hover-re]
                                 ["purple-gradient" "purple/indigo gradient" gradient-re purple-re]]
          :let [line (line-of at)]
          :when (and line (line-of with))]
      {:line line :kind kind :detail detail})))

(defn- category [kind]
  (let [r (get (zipmap structure-order (range)) kind 99)]
    (cond (< r 5) "structure" (< r 7) "colour" (= r 7) "font" :else "effect")))

(defn scan-lines
  "Find tells in `lines` (sequence of {:line n :text s}) of file `rel`.
  Returns problems ordered structure first, then colour, font and effects."
  [rel lines]
  (let [raw (vec (mapcat
                  (fn [ls]
                    (concat
                     (for [{:keys [line text]} ls
                           t (line-tells text)]
                       (assoc t :line line))
                     (mapcat block-tells (blocks ls))))
                  (runs lines)))
        rank (zipmap structure-order (range))
        sorted (sort-by (juxt #(get rank (:kind %) 99) :line :kind) raw)]
    (loop [items sorted seen #{} out []]
      (if-let [{:keys [line kind detail]} (first items)]
        (if (contains? seen [line kind])
          (recur (rest items) seen out)
          (recur (rest items) (conj seen [line kind])
                 (conj out (support/problem "tells" kind rel line (str (category kind) ": " detail)))))
        out))))

(defn check-tells
  "Run the tells check over added lines of UI files."
  [{:keys [changed added]}]
  (vec
   (mapcat (fn [[rel ls]]
             (scan-lines rel ls))
           (group-by :file (for [rel changed
                                 :when (ui-file? rel)
                                 {:keys [line text]} (get added rel)]
                             {:file rel :line line :text text})))))

(defn count-tells
  "Count tells over every line of all UI files in the project under `root`."
  [ctx root]
  (reduce
   (fn [total rel]
     (let [p (fs/path root rel)
           ls (when (fs/regular-file? p)
                (try
                  (vec (map-indexed (fn [i text] {:line (inc i) :text text})
                                    (str/split-lines (slurp (str p) :encoding "UTF-8"))))
                  (catch Exception _ [])))]
       (+ total (count (scan-lines rel ls)))))
   0 (ui-files ctx root)))

(defn check
  "Check registry entry for 'tells'."
  [args]
  (check-tells args))
