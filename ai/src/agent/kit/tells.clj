(ns agent.kit.tells
  "The tells check: generic AI-look patterns in added lines of UI files."
  (:require [agent.kit.support :as support]
            [agent.spec :as spec]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def ui-exts
  #{"html" "htm" "css" "scss" "sass" "less" "vue" "svelte" "jsx" "tsx" "astro"})

(def ui-dirs
  #{"components" "pages" "views" "styles" "css" "scss" "ui" "layouts" "templates" "public" "static"})

(defn ui-file?
  "True when `rel` is a UI source file (and not a test file)."
  [rel]
  (let [rel (str rel)
        ext (some-> (fs/extension rel) str/lower-case)]
    (and (not (support/test-file? rel))
         (not (str/includes? rel "node_modules/"))
         (or (contains? ui-exts ext)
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
  #"[\x{1F000}-\x{1FAFF}\x{2600}-\x{27BF}\x{2B50}\x{2B55}]")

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
        rounded? (or (boolean (re-find #"(?i)border-radius\s*:" line))
                     (boolean (some #(str/starts-with? % "rounded") toks)))
        shadow? (or (boolean (re-find #"(?i)box-shadow\s*:" line))
                    (boolean (some #(str/starts-with? % "shadow") toks)))
        uppercase? (or (boolean (re-find #"(?i)text-transform\s*:\s*uppercase" line))
                       (contains? toks "uppercase"))
        tracked? (or (boolean (re-find #"(?i)letter-spacing\s*:" line))
                     (boolean (some #(str/starts-with? % "tracking-") toks)))
        font-decl (re-find #"(?i)font-family\s*:([^;\n]*)" line)
        stock-font (or (when font-decl
                         (let [v (second font-decl)
                               first-family (-> (str/split v #",") first str/trim
                                                (str/replace #"^[\"']+|[\"']+$" ""))]
                           (or (re-find stock-font-re first-family)
                               (when (re-find generic-family-re first-family)
                                 first-family))))
                       (when (re-find #"(?i)fonts\.googleapis\.com/css2\?family=" line)
                         (second (re-find #"(?i)family=([^&\"']+)" line)))
                       (when (contains? toks "font-sans")
                         "font-sans"))
        purple? (or (re-find purple-gradient-re line)
                    (re-find #"(?i)(?:bg-gradient|from-|to-|via-)(?:purple|indigo|violet|fuchsia)" line)
                    (re-find #"(?i)(?:purple|indigo|violet)[^;\n]*(?:linear|radial)-gradient" line))]
    (cond-> []
      (and rounded? shadow?)
      (conj {:kind "rounded-card-grid" :detail "rounded, shadowed card/block"})

      (or (re-find #"(?i)>\s*0[1-3]\s*<" line)
          (re-find #"^\s*0[1-3][.):\s]\s*\S" line)
          (re-find #"(?i)[\"']0[1-3][.:)]?[\"']" line)
          (re-find #"(?i)(?:step|item|number|index)[-_]?(?:number|num|marker)[^0-9]{0,20}0[1-3]\b" line))
      (conj {:kind "number-markers" :detail "01/02/03 marker"})

      (accent-word? line)
      (conj {:kind "accented-headline" :detail "one accented headline word"})

      (and uppercase? tracked?)
      (conj {:kind "eyebrow" :detail "uppercase tracked eyebrow label"})

      (emoji-icon? line)
      (conj {:kind "emoji-icon" :detail "emoji used as icon"})

      (boolean purple?)
      (conj {:kind "purple-gradient" :detail "purple/indigo gradient"})

      (boolean (re-find gradient-text-re line))
      (conj {:kind "gradient-text" :detail "gradient text"})

      (boolean stock-font)
      (conj {:kind "stock-font" :detail (str "stock font stack (" stock-font ")")})

      (boolean (re-find #"(?i)backdrop-filter\s*:[^;]*blur|-webkit-backdrop-filter\s*:[^;]*blur|backdrop-blur" line))
      (conj {:kind "backdrop-blur" :detail "backdrop blur"})

      (or (and (re-find #"(?i)scale\(" line) (re-find #"(?i)hover|transform" line))
          (re-find #"(?i)hover:scale-" line)
          (and (re-find #"(?i):hover" line) (re-find #"(?i)scale\(" line)))
      (conj {:kind "hover-scale" :detail "hover scale"}))))

(defn- runs
  "Split lines into runs of consecutive line numbers."
  [lines]
  (reduce (fn [acc {:keys [line] :as l}]
            (if (and (seq acc) (= line (inc (:line (last (peek acc))))))
              (update acc (dec (count acc)) conj l)
              (conj acc [l])))
          [] (sort-by :line lines)))

(defn- block-tells
  "Tells that span consecutive added lines (a CSS rule, a class list)."
  [lines]
  (let [combined (str/join "\n" lines)
        first-line (fn [re]
                     (some (fn [{:keys [line text]}] (when (re-find re text) line)) lines))]
    (cond-> []
      (and (re-find #"(?i)border-radius\s*:|\brounded-" combined)
           (re-find #"(?i)box-shadow\s*:|\bshadow-" combined))
      (conj {:line (or (first-line #"(?i)box-shadow\s*:|\bshadow-")
                       (first-line #"(?i)border-radius\s*:|\brounded-"))
             :kind "rounded-card-grid"
             :detail "rounded, shadowed card/block"})

      (and (re-find #"(?i)text-transform\s*:\s*uppercase" combined)
           (re-find #"(?i)letter-spacing\s*:" combined))
      (conj {:line (or (first-line #"(?i)letter-spacing\s*:") (first-line #"(?i)text-transform\s*:\s*uppercase"))
             :kind "eyebrow"
             :detail "uppercase tracked eyebrow label"})

      (and (re-find #"(?i):hover" combined)
           (re-find #"(?i)scale\(" combined))
      (conj {:line (or (first-line #"(?i)scale\(") (first-line #"(?i):hover"))
             :kind "hover-scale"
             :detail "hover scale"})

      (and (re-find #"(?i)(?:linear|radial|conic)-gradient\(|bg-gradient" combined)
           (re-find purple-re combined))
      (conj {:line (or (first-line #"(?i)(?:linear|radial|conic)-gradient\(|bg-gradient")
                       (first-line #"(?i)(?:purple|indigo|violet|fuchsia)"))
             :kind "purple-gradient"
             :detail "purple/indigo gradient"}))))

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
                     (for [t (block-tells ls) :when t]
                       t)))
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
