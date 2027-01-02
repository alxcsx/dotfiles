(ns ai.agents.kit.refs.capture
  "Capture web pages, local images and PDFs into validated reference cards."
  (:require [ai.agents.kit.browser :as browser]
            [ai.agents.kit.refs.common :as common]
            [ai.agents.kit.refs.library :as library]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.util.regex Pattern]))

(def max-pdf-pages 12)
(def pdf-timeout-s 60)
(def pdf-page-width 1600)
(def max-wait-s 60)
(def web-settle-ms
  "Third-party sites often open with a loader or intro animation."
  5000)

(def ^:private image-formats
  {"png" "png"
   "jpg" "jpeg"
   "jpeg" "jpeg"
   "webp" "webp"})

(def ^:private max-title-chars 200)
(def ^:private max-font-chars 80)
(def ^:private max-template-chars 80)
(def ^:private max-fonts 12)
(def ^:private max-scale 16)
(def ^:private max-palette 12)
(def ^:private max-spacing 16)
(def ^:private max-radii 12)
(def ^:private max-sections 24)
(def ^:private max-why-chars 500)
(def ^:private max-by-chars 200)

(declare measure-script declutter-script classify-source validate-source-url
         check-robots! capture-page! capture-image! capture-pdf! validate-fonts
         validate-palette validate-int-list validate-grid validate-sections
         validate-motion validate-counts finite-number? pattern->regex)

(defn derive-density
  "Map visible text elements per viewport to airy, medium, or dense."
  [score]
  (cond
    (< (double score) 15.0) "airy"
    (< (double score) 45.0) "medium"
    :else "dense"))

(defn robots-allowed?
  "True when `robots-txt` allows `path` for User-agent `*` (RFC 9309 longest-match)."
  [robots-txt path]
  (let [lines (str/split-lines (or robots-txt ""))
        groups
        (loop [rem lines
               in-rules? false
               cur-agents []
               cur-rules []
               acc []]
          (if-let [raw (first rem)]
            (let [line (str/trim (str/replace raw #"#.*$" ""))]
              (if (str/blank? line)
                (recur (rest rem) in-rules? cur-agents cur-rules acc)
                (let [[field val] (str/split line #":" 2)
                      k (some-> field str/trim str/lower-case)
                      v (some-> val str/trim)]
                  (cond
                    (and (= k "user-agent") (some? v))
                    (if in-rules?
                      (recur (rest rem) false [(str/lower-case v)] []
                             (conj acc {:agents cur-agents :rules cur-rules}))
                      (recur (rest rem) false (conj cur-agents (str/lower-case v)) cur-rules acc))

                    (and (contains? #{"allow" "disallow"} k) (some? v) (seq cur-agents))
                    (let [rules (if (and (= k "disallow") (empty? v))
                                  cur-rules
                                  (conj cur-rules {:kind (keyword k) :pattern v}))]
                      (recur (rest rem) true cur-agents rules acc))

                    :else
                    (recur (rest rem) in-rules? cur-agents cur-rules acc)))))
            (if (seq cur-agents)
              (conj acc {:agents cur-agents :rules cur-rules})
              acc)))
        star-rules (mapcat :rules (filter #(some #{"*"} (:agents %)) groups))
        matching (filter #(re-find (pattern->regex (:pattern %)) path) star-rules)
        best (first (sort-by (fn [{:keys [kind pattern]}]
                               [(- (count pattern)) (if (= kind :allow) 0 1)])
                             matching))]
    (or (nil? best) (= :allow (:kind best)))))

(defn validate-measurements
  "Validate and bound measurements returned by the page's JS; rejects hostile shapes."
  [raw]
  (when-not (map? raw)
    (spec/die "design ref add: invalid page measurement payload (expected JSON object)"))
  (let [density-score (get raw "density_score")
        title (get raw "title")]
    (when-not (and (finite-number? density-score) (<= 0.0 (double density-score) 100000.0))
      (spec/die "design ref add: invalid density_score in page measurement"))
    (when (and (some? title) (not (string? title)))
      (spec/die "design ref add: invalid title in page measurement"))
    (state/omap
     "title" (library/sanitize-text (or title "") max-title-chars)
     "fonts" (validate-fonts (get raw "fonts"))
     "type_scale" (validate-int-list "type_scale" (get raw "type_scale") 6 240 max-scale)
     "palette" (validate-palette (get raw "palette"))
     "spacing" (validate-int-list "spacing" (get raw "spacing") 1 256 max-spacing)
     "radii" (validate-int-list "radii" (get raw "radii") 0 256 max-radii)
     "grid" (validate-grid (get raw "grid"))
     "sections" (validate-sections (get raw "sections"))
     "motion" (validate-motion (get raw "motion"))
     "counts" (validate-counts (get raw "counts"))
     "density_score" (/ (Math/round (* (double density-score) 100.0)) 100.0))))

(defn add!
  "Capture `target` (URL, local HTML, image, or PDF) into the reference library.
  Requires `:by` on new cards. Atomic write: failures leave no folder.
  Re-adding refreshes captures and measurements while keeping existing by, why,
  description, source_url (unless replaced), and described density."
  [ctx {:keys [target type by why wait source]}]
  (when (and (some? type) (not (contains? library/page-types type)))
    (spec/die (str "design ref add: invalid --type '" type "' (expected app, slides, or landing)") 2))
  (let [env (:env ctx)
        src (classify-source ctx target)
        clean-source-url (when (some? source)
                           (when (= :url (:kind src))
                             (spec/die "design ref add: --source cannot be used with a URL target" 2))
                           (validate-source-url source))
        id (library/make-id (:label src) (:canonical src))
        existing (library/read-card env id)
        clean-by (or (value/present (get existing "by"))
                     (value/present (library/sanitize-text (or by "") max-by-chars)))
        _ (when-not clean-by
            (spec/die "design ref add requires --by \"<designer, studio or team, and year if known>\"" 2))
        page-type (or type (get existing "type") (:default-type src))
        clean-why (or (value/present (get existing "why"))
                      (value/present (library/sanitize-text (or why "") max-why-chars)))
        source-url (or clean-source-url (value/present (get existing "source_url")))
        refs-root (library/refs-dir env)
        _ (fs/create-dirs refs-root)
        tmp-dir (str (fs/create-temp-dir {:dir refs-root :prefix (str ".tmp-" id "-")}))]
    (try
      (let [{:keys [title captures measured density]}
            (case (:kind src)
              :url (do (check-robots! ctx (:canonical src))
                       (capture-page! ctx (:canonical src) page-type tmp-dir true wait))
              :html (capture-page! ctx (:file-url src) page-type tmp-dir false wait)
              :image (capture-image! ctx (:path src) (:magick-format src) tmp-dir)
              :pdf (capture-pdf! ctx (:path src) tmp-dir))
            final-density (or density (value/present (get existing "density")))
            card (cond-> (state/omap "id" id
                                     "at" (common/now ctx)
                                     "source" (:canonical src)
                                     "source_kind" (name (:kind src))
                                     "type" page-type
                                     "by" clean-by
                                     "title" (library/sanitize-text (or (value/present title) (:label src))
                                                                    max-title-chars)
                                     "captures" captures)
                   source-url (assoc "source_url" source-url)
                   clean-why (assoc "why" clean-why)
                   final-density (assoc "density" final-density)
                   measured (assoc "measured" measured)
                   (map? (get existing "description")) (assoc "description" (get existing "description")))]
        (library/commit-dir! env id tmp-dir card))
      (finally
        (when (fs/exists? tmp-dir)
          (try (fs/delete-tree tmp-dir) (catch Exception _ nil)))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- measure-script []
  (if-let [res (io/resource "ai/agents/kit/refs/measure.js")]
    (slurp res :encoding "UTF-8")
    (spec/die "design ref add: missing measure.js resource")))

(defn- declutter-script []
  (if-let [res (io/resource "ai/agents/kit/refs/declutter.js")]
    (slurp res :encoding "UTF-8")
    (spec/die "design ref add: missing declutter.js resource")))

(defn- validate-source-url [raw]
  (let [s (str/trim (if (string? raw) raw ""))]
    (when-not (re-find #"(?i)^https?://" s)
      (spec/die (str "design ref add: --source must be an http or https URL (got '" s "')") 2))
    (let [uri (try (URI. s) (catch Exception _ nil))
          host (some-> uri .getHost str/lower-case)]
      (when-not (and uri (value/present host))
        (spec/die (str "design ref add: invalid --source URL '" s "'") 2))
      (when (or (.getUserInfo uri) (.getRawUserInfo uri))
        (spec/die "design ref add: --source URL must not contain user info" 2))
      s)))

(defn- classify-source [ctx target]
  (when-not (value/present target)
    (spec/die "design ref add needs a URL, image (png/jpg/webp), HTML file, or PDF" 2))
  (let [t (str/trim target)]
    (cond
      (re-find #"(?i)^https?://" t)
      (let [uri (try (URI. t) (catch Exception _ nil))
            host (some-> uri .getHost str/lower-case)]
        (when-not (and uri (value/present host))
          (spec/die (str "design ref add: invalid URL '" t "'") 2))
        (let [canonical (first (str/split t #"#" 2))
              clean-host (str/replace host #"^www\." "")
              first-seg (some-> (.getPath uri)
                                (str/replace #"^/+" "")
                                (str/split #"/")
                                first
                                value/present)
              label (if (and first-seg (<= (count first-seg) 16))
                      (str clean-host "-" first-seg)
                      clean-host)]
          {:kind :url :canonical canonical :label label :default-type "app"}))

      (re-find #"(?i)^file://" t)
      (let [p (try (str (fs/path (URI. t)))
                   (catch Exception _
                     (spec/die (str "design ref add: invalid file URL '" t "'") 2)))]
        (classify-source ctx p))

      (re-find #"^[A-Za-z][A-Za-z0-9+.-]*:" t)
      (spec/die (str "design ref add: only http, https and local files are supported (got '" t "')") 2)

      :else
      (let [p (fs/absolutize (spec/resolve-dir ctx t))]
        (when-not (fs/regular-file? p)
          (spec/die (str "design ref add: file not found: " t) 2))
        (let [canonical (state/resolve-path* p)
              ext (some-> (fs/extension canonical) str/lower-case)
              label (spec/path-stem canonical)]
          (cond
            (contains? image-formats ext)
            {:kind :image :path canonical :canonical canonical :label label
             :magick-format (get image-formats ext) :default-type "app"}

            (= ext "pdf")
            {:kind :pdf :path canonical :canonical canonical :label label :default-type "slides"}

            (contains? #{"html" "htm"} ext)
            {:kind :html :path canonical :canonical canonical :label label
             :file-url (.toString (.toURI (fs/file canonical))) :default-type "app"}

            :else
            (spec/die (str "design ref add: unsupported format '" (if ext (str "." ext) "(none)")
                           "'; supported formats are http/https URLs, local HTML (.html), "
                           "images (png, jpg, webp), and PDF (.pdf). "
                           "Export slides or documents (such as pptx) to PDF first.") 2)))))))

(defn- check-robots! [ctx url]
  (let [uri (URI. url)
        scheme (.getScheme uri)
        authority (.getRawAuthority uri)
        path (str (or (not-empty (.getRawPath uri)) "/")
                  (when-let [q (.getRawQuery uri)] (str "?" q)))
        robots-url (str scheme "://" authority "/robots.txt")
        resp (try
               (if-let [f (:http-get-fn ctx)]
                 (f robots-url)
                 (http/get robots-url {:throw false
                                       :connect-timeout 5000
                                       :timeout 5000
                                       :headers {"User-Agent" "agent-kit-refs/1.0"}}))
               (catch Exception _ nil))]
    (when (and (map? resp)
               (integer? (:status resp))
               (<= 200 (:status resp) 299)
               (string? (:body resp))
               (not (robots-allowed? (:body resp) path)))
      (spec/die (str "design ref add: robots.txt disallows " path " for *; "
                     "add a screenshot instead (agent-kit design ref add <image.png>)")))))

(defn- capture-page! [ctx url page-type tmp-dir http? wait]
  (let [shots (if (= page-type "slides")
                [(assoc common/slides-size :png (str (fs/path tmp-dir "slides.png")))]
                [(assoc common/desktop-size :png (str (fs/path tmp-dir "desktop.png")))
                 (assoc common/phone-size :png (str (fs/path tmp-dir "phone.png")))])
        {:keys [status measured]} (browser/browse! ctx url shots
                                                   {:engine "firefox" ; third-party pages, whatever the project lists
                                                    :check-status? true
                                                    :settle (cond wait (* 1000 wait) http? web-settle-ms :else browser/settle-ms)
                                                    :declutter-js (when http? (declutter-script))
                                                    :measure-js (measure-script)
                                                    :label "design ref add"})]
    (when (and http? (integer? status) (>= status 400))
      (spec/die (str "design ref add: HTTP " status " for " url
                     "; add a screenshot instead (agent-kit design ref add <image.png>)")))
    (when (and (map? measured) (true? (get measured "has_password")))
      (spec/die (str "design ref add: page has a visible password field; "
                     "add a screenshot instead (agent-kit design ref add <image.png>)")))
    (let [clean (validate-measurements measured)
          density (derive-density (get clean "density_score"))
          captures (if (= page-type "slides")
                     (state/omap "slides" "slides.png")
                     (state/omap "desktop" "desktop.png" "phone" "phone.png"))]
      {:title (get clean "title")
       :captures captures
       :measured clean
       :density density})))

(defn- capture-image! [ctx path magick-format tmp-dir]
  (when-not ((:which-fn ctx) "magick")
    (spec/die "design ref add: magick is required to normalise images"))
  (let [out (str (fs/path tmp-dir "image.png"))
        argv (into (into ["magick"] library/magick-limits)
                   [(str magick-format ":" path "[0]") "-auto-orient" "-strip" (str "png:" out)])
        res (spec/run ctx argv {:timeout 30})]
    (when-not (and (zero? (:exit res)) (fs/regular-file? out))
      (spec/die (str "design ref add: failed to normalise image '" path "': "
                     (str/trim (or (not-empty (:err res)) (:out res) "magick error")))))
    {:title (spec/path-stem path)
     :captures (state/omap "image" "image.png")
     :measured nil
     :density nil}))

(defn- page-number [path]
  (or (some-> (re-find #"-(\d+)\.png$" (str (fs/file-name path))) second parse-long)
      0))

(defn sample-pages
  "Up to `max-pdf-pages` page numbers spread evenly over a deck of `total` pages, first and last included."
  [total]
  (if (<= total max-pdf-pages)
    (vec (range 1 (inc total)))
    (mapv #(inc (Math/round (/ (* % (dec total)) (double (dec max-pdf-pages))))) (range max-pdf-pages))))

(defn- pdf-page-count [ctx path]
  (let [res (spec/run ctx ["pdfinfo" path] {:timeout 10})]
    (or (when (zero? (:exit res))
          (some-> (re-find #"(?m)^Pages:\s+(\d+)" (:out res)) second parse-long))
        (spec/die (str "design ref add: cannot read PDF '" path "': " (str/trim (or (:err res) "")))))))

(defn- render-page
  "Render one page at a fixed width (decks have huge pages); nil, or why it failed."
  [ctx path prefix page]
  (try
    (let [{:keys [exit err]} (spec/run ctx ["pdftoppm" "-png" "-scale-to-x" (str pdf-page-width) "-scale-to-y" "-1"
                                            "-f" (str page) "-l" (str page) "-forcenum" path prefix]
                                       {:timeout pdf-timeout-s})]
      (when-not (zero? exit)
        (str "page " page ": " (str/trim (or err "")))))
    (catch clojure.lang.ExceptionInfo e
      (if (= :timeout (:type (ex-data e)))
        (str "page " page " timed out after " pdf-timeout-s "s")
        (throw e)))))

(defn- capture-pdf! [ctx path tmp-dir]
  (when-not ((:which-fn ctx) "pdftoppm")
    (spec/die "design ref add: pdftoppm is required to capture PDFs"))
  (when-not ((:which-fn ctx) "magick")
    (spec/die "design ref add: magick is required to build PDF contact sheets"))
  (let [prefix (str (fs/path tmp-dir "page"))
        failures (->> (sample-pages (pdf-page-count ctx path))
                      (pmap #(render-page ctx path prefix %))
                      (keep identity)
                      vec)]
    (when-let [failure (first failures)]
      (spec/die (str "design ref add: pdftoppm failed on '" path "': " failure)))
    (let [pages (->> (fs/list-dir tmp-dir)
                     (filter #(and (fs/regular-file? %)
                                   (re-find #"^page-\d+\.png$" (str (fs/file-name %)))))
                     (sort-by page-number)
                     (take max-pdf-pages)
                     vec)]
      (when (empty? pages)
        (spec/die (str "design ref add: PDF produced no pages: " path)))
      (let [contact (str (fs/path tmp-dir "contact.png"))
            montage-args (into (into ["magick" "montage"] (concat library/magick-limits library/montage-font))
                               (concat (mapcat (fn [p]
                                                 ["-label" (str "p" (page-number p)) (str "png:" p)])
                                               pages)
                                       ["-tile" "4x" "-geometry" "400x260+10+10"
                                        "-background" "#f5f5f5" (str "png:" contact)]))
            mres (spec/run ctx montage-args {:timeout 30})]
        (when-not (and (zero? (:exit mres)) (fs/regular-file? contact))
          (spec/die (str "design ref add: failed to build PDF contact sheet: "
                         (str/trim (or (not-empty (:err mres)) (:out mres) "magick montage error")))))
        {:title (spec/path-stem path)
         :captures (state/omap "contact" "contact.png"
                               "pages" (mapv #(str (fs/file-name %)) pages))
         :measured nil
         :density nil}))))

(defn- finite-number? [x]
  (and (number? x) (not (Double/isNaN (double x))) (not (Double/isInfinite (double x)))))

(defn- validate-fonts [raw]
  (when-not (sequential? raw)
    (spec/die "design ref add: invalid fonts list in page measurement"))
  (vec
   (for [item (take max-fonts raw)]
     (do
       (when-not (and (map? item)
                      (string? (get item "family"))
                      (finite-number? (get item "share"))
                      (<= 0.0 (double (get item "share")) 1.001))
         (spec/die "design ref add: invalid font entry in page measurement"))
       (state/omap "family" (library/sanitize-text (get item "family") max-font-chars)
                   "share" (min 1.0 (max 0.0 (double (get item "share")))))))))

(defn- validate-palette [raw]
  (when-not (sequential? raw)
    (spec/die "design ref add: invalid palette list in page measurement"))
  (vec
   (for [item (take max-palette raw)]
     (let [color (some-> (when (map? item) (get item "color")) str/lower-case)
           share (when (map? item) (get item "share"))]
       (when-not (and (string? color)
                      (re-matches #"#[0-9a-f]{6}" color)
                      (finite-number? share)
                      (<= 0.0 (double share) 1.001))
         (spec/die "design ref add: invalid palette entry in page measurement"))
       (state/omap "color" color
                   "share" (min 1.0 (max 0.0 (double share))))))))

(defn- validate-int-list [label raw min-v max-v limit]
  (when-not (sequential? raw)
    (spec/die (str "design ref add: invalid " label " list in page measurement")))
  (->> (take limit raw)
       (map (fn [v]
              (when-not (and (finite-number? v) (<= min-v (double v) max-v))
                (spec/die (str "design ref add: invalid value in " label)))
              (Math/round (double v))))
       distinct
       sort
       vec))

(defn- validate-grid [raw]
  (when-not (map? raw)
    (spec/die "design ref add: invalid grid object in page measurement"))
  (let [cols (get raw "columns")
        layout (get raw "layout")
        tpl (or (get raw "template") "")]
    (when-not (and (finite-number? cols) (<= 1 (double cols) 24))
      (spec/die "design ref add: invalid grid.columns in page measurement"))
    (when-not (contains? #{"grid" "flex" "block"} layout)
      (spec/die "design ref add: invalid grid.layout in page measurement"))
    (when-not (string? tpl)
      (spec/die "design ref add: invalid grid.template in page measurement"))
    (state/omap "columns" (long (Math/round (double cols)))
                "layout" layout
                "template" (library/sanitize-text tpl max-template-chars))))

(defn- validate-sections [raw]
  (when-not (sequential? raw)
    (spec/die "design ref add: invalid sections list in page measurement"))
  (vec
   (for [item (take max-sections raw)]
     (do
       (when-not (map? item)
         (spec/die "design ref add: invalid section entry in page measurement"))
       (let [tag (some-> (when (string? (get item "tag")) (get item "tag")) str/lower-case str/trim)
             role (get item "role")
             clean-role (when (and (string? role) (not (str/blank? role)))
                          (-> role str/lower-case str/trim))]
         (when-not (and (string? tag) (re-matches #"[a-z0-9-]{1,32}" tag))
           (spec/die "design ref add: invalid section tag in page measurement"))
         (when (and (some? role) (not (string? role)))
           (spec/die "design ref add: invalid section role in page measurement"))
         (when (and clean-role (not (re-matches #"[a-z0-9-]{1,32}" clean-role)))
           (spec/die "design ref add: invalid section role in page measurement"))
         (doseq [k ["x" "y" "w" "h"]]
           (let [v (get item k)]
             (when-not (and (finite-number? v) (<= -100000 (double v) 100000))
               (spec/die (str "design ref add: invalid section." k " in page measurement")))))
         (cond-> (state/omap "tag" tag)
           clean-role (assoc "role" clean-role)
           true (assoc "x" (long (Math/round (double (get item "x"))))
                       "y" (long (Math/round (double (get item "y"))))
                       "w" (max 0 (long (Math/round (double (get item "w")))))
                       "h" (max 0 (long (Math/round (double (get item "h"))))))))))))

(defn- validate-motion [raw]
  (when-not (map? raw)
    (spec/die "design ref add: invalid motion object in page measurement"))
  (when-not (and (boolean? (get raw "animations"))
                 (boolean? (get raw "transitions")))
    (spec/die "design ref add: invalid motion flags in page measurement"))
  (state/omap "animations" (get raw "animations")
              "transitions" (get raw "transitions")))

(defn- validate-counts [raw]
  (when-not (map? raw)
    (spec/die "design ref add: invalid counts object in page measurement"))
  (into (state/omap)
        (for [k ["tables" "charts" "forms" "navs"]]
          (let [v (get raw k)]
            (when-not (and (finite-number? v) (<= 0 (double v) 100000))
              (spec/die (str "design ref add: invalid counts." k " in page measurement")))
            [k (long (Math/round (double v)))]))))

(defn- pattern->regex [pat]
  (let [anchored? (str/ends-with? pat "$")
        body (if anchored? (subs pat 0 (dec (count pat))) pat)
        parts (str/split body #"\*" -1)
        re-body (str/join ".*" (map #(Pattern/quote %) parts))]
    (re-pattern (str "^" re-body (when anchored? "$")))))
