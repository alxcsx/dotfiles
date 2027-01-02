(ns ai.agents.handoff
  "Handoff notes under .agents/handoff: discovery, parsing, marking and cleanup."
  (:require [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.channels FileChannel]
           [java.nio.file OpenOption StandardOpenOption]
           [java.util Arrays Locale]))

(declare lower sanitize-printable normalize-abs path-label folder-scope relative-to relpath
         stem path-name random-hex mkdirs! note-status-fields-equal? parse-note parent-bases
         first-line-bytes format-marked-date note-eligible? tty? project-lock note-equal?
         refresh-index!)

(def ^:private source-file *file*)

(def ^:private retention (* 7 24 3600))

(def ^:private mark-re
  (re-pattern "\n\nHandoff status: (done|stale|invalid) ([0-9]{10})(?: ([^\r\n]+))?\n\\z"))

(defn die
  ([msg] (die msg 1))
  ([msg code]
   (binding [*out* *err*] (println msg) (flush))
   (System/exit code)))

(defn project-root [cwd]
  (or (proc/git-root cwd)
      (str cwd)))

(defn notes [cwd root]
  (let [bases (parent-bases (relative-to cwd root))
        ;; `dir` is resolved below, so the root must be too: macOS /var is a symlink.
        root-abs (state/resolve-path* root)]
    (vec
     (mapcat
      (fn [base]
        (let [dir (if (= base ".")
                    (str (fs/path root ".agents" "handoff"))
                    (str (fs/path root base ".agents" "handoff")))
              resolved (state/resolve-path* dir)]
          (when (fs/starts-with? resolved root-abs)
            (if (and (fs/exists? dir) (fs/directory? dir))
              (->> (fs/list-dir dir)
                   (sort-by str)
                   (filter (fn [p]
                             (let [name (str (fs/file-name p))]
                               (and (str/ends-with? name ".md")
                                    (not (fs/sym-link? p))
                                    (fs/regular-file? p)))))
                   (keep (fn [p] (parse-note (str p) base))))
              []))))
      bases))))

(defn note-title [note]
  (let [first (text/trim-whitespace (String. (first-line-bytes (:body note)) StandardCharsets/UTF_8))]
    (if (str/starts-with? first "# ")
      (text/slice-code-points first 2 102)
      (stem (path-name (:path note))))))

(defn note-label [note cwd]
  (str (relpath (:path note) cwd) " — " (note-title note)))

(defn note-summary [note cwd]
  (let [date (format-marked-date (:marked note))
        reason (if (not= "" (:reason note)) (str " — " (:reason note)) "")
        line (str "[" (:status note) date "] " (note-label note cwd) reason)]
    (sanitize-printable line)))

(defn handoffs [cwd terms]
  (let [root (project-root cwd)
        folder (path-label (relative-to cwd root))]
    (for [note (notes cwd root)
          :when (= "pending" (:status note))
          :let [text (text/trim-whitespace (String. ^bytes (:body note) StandardCharsets/UTF_8))
                stem-str (stem (path-name (:path note)))
                haystack (lower (str stem-str "\n" text))]
          :when (or (empty? terms)
                    (every? #(str/includes? haystack %) terms))
          :let [last-line (let [idx (.lastIndexOf ^String text "\n")]
                            (if (neg? idx) text (subs text (inc idx))))
                [scope scope-depth] (folder-scope (if (str/starts-with? last-line "Folder: ")
                                                    (subs last-line 8)
                                                    (:base note)))
                depth (if (or (= folder scope) (str/starts-with? folder (str scope "/")))
                        scope-depth
                        0)]]
      [depth (str (note-label note cwd) " [" scope "]")])))

(defn describe-handoffs
  ([cwd terms] (describe-handoffs cwd terms false))
  ([cwd terms hook?]
   (let [matches (vec (sort-by (fn [[d _]] (- d)) (handoffs cwd terms)))]
     (if (empty? matches)
       (if hook? "" "No matching pending handoffs in this project.")
       (let [count (count matches)
             unique (or (= count 1) (> (first (first matches)) (first (second matches))))
             shown (if hook? (take 5 matches) matches)
             heading (cond-> [(str "Pending handoffs: " count ". Paths relative to current folder.")]
                       hook? (conj "Only resume if requested. For a named task, search with `agent-context handoff [terms...]`.")
                       (and hook? (not unique)) (conj "For an ambiguous continuation, ask which task by title before reading a note."))
             lines (into heading (map-indexed (fn [idx [_ row]]
                                                (str "- " (when (and unique (zero? idx))
                                                            "Default for an unspecified continuation: ") row))) shown)]
         (str/join "\n" (cond-> lines
                          (and hook? (> count 5))
                          (conj "Run `agent-context handoff` for all matches before choosing by topic."))))))))

(defn save-handoff [cwd topic]
  (when-not (re-matches #"[a-z0-9]+(?:-[a-z0-9]+)*" topic)
    (die "Use a lowercase task slug, e.g. frontend-login"))
  (let [text (text/trim-whitespace (slurp *in*))]
    (when (empty? text)
      (die "Empty handoff"))
    (let [root (project-root cwd)
          dir (str (fs/path root ".agents" "handoff"))
          resolved-dir (state/resolve-path* dir)]
      (when-not (fs/starts-with? resolved-dir (state/resolve-path* root))
        (die "Handoff directory outside project"))
      (mkdirs! dir)
      (let [path (str (fs/path dir (str topic "-" (random-hex 6) ".md")))
            folder (path-label (relative-to cwd root))
            content (str text "\n\nFolder: " folder "\n")
            tmp (str (fs/create-temp-file {:dir dir :prefix ".tmp-"}))]
        (try
          (fs/set-posix-file-permissions tmp "rw-------")
          (fs/write-bytes tmp (.getBytes content StandardCharsets/UTF_8))
          (fs/create-link path tmp)
          (refresh-index! root)
          (println (relpath path cwd))
          (finally
            (fs/delete-if-exists tmp)))))))

(defn mark-note [cwd root key status reason]
  (when-not (contains? #{"pending" "done" "stale" "invalid"} status)
    (die "Expected pending, done, stale or invalid"))
  (when (and (contains? #{"stale" "invalid"} status) (empty? reason))
    (die (str "A reason is required for " status)))
  (when (and (= status "pending") (seq reason))
    (die "Restoring a note clears its reason"))
  (let [target (normalize-abs key)
        matches (vec
                 (filter
                  (fn [note]
                    (let [path (:path note)
                          name (path-name path)
                          st (stem name)
                          by-id (and (re-matches #"[0-9a-f]{12}" key)
                                     (str/ends-with? st (str "-" key)))]
                      (or (= target (normalize-abs path))
                          (contains? #{name st} key)
                          by-id)))
                  (notes cwd root)))]
    (when (not= 1 (count matches))
      (die "Expected exactly one handoff; use the path from `agent-context review`"))
    (let [note (first matches)
          path (:path note)]
      (when-not (note-status-fields-equal? note status reason)
        (let [tmp (str (fs/create-temp-file {:dir (str (fs/parent path)) :prefix ".tmp-"}))]
          (try
            (fs/set-posix-file-permissions tmp "rw-------")
            (with-open [os (java.io.FileOutputStream. tmp true)]
              (.write os ^bytes (:body note))
              (when (not= status "pending")
                (let [suffix (if (seq reason) (str " " reason) "")
                      marker (str "\n\nHandoff status: " status " " (quot (System/currentTimeMillis) 1000) suffix "\n")]
                  (.write os (.getBytes marker StandardCharsets/UTF_8)))))
            (fs/move tmp path {:replace-existing true :atomic-move true})
            (finally
              (fs/delete-if-exists tmp))))
        (refresh-index! root))
      (println (str status ": " (relpath path cwd))))))

(defn review [cwd root cleanup]
  (if-not cleanup
    (let [ns (notes cwd root)]
      (if (empty? ns)
        (println "No handoffs in this project.")
        (doseq [n ns] (println (note-summary n cwd)))))
    (let [now (/ (System/currentTimeMillis) 1000.0)
          selected (vec (filter #(note-eligible? % now) (notes cwd root)))]
      (if (empty? selected)
        (println "Nothing eligible for deletion.")
        (do
          (doseq [n selected] (println (note-summary n cwd)))
          (if-not (and (tty? 0) (tty? 1))
            (println "Preview only. Run `agent-context cleanup` in a terminal to confirm deletion.")
            (do
              (print (str "Type DELETE to permanently remove these " (count selected) " handoff(s): "))
              (flush)
              (let [line (read-line)
                    answer (text/trim-whitespace (if (nil? line) "" line))]
                (if (not= answer "DELETE")
                  (println "Cancelled.")
                  (let [remaining (atom (into {} (map (fn [n] [(:path n) n]) selected)))]
                    (project-lock root
                                  (fn []
                                    (doseq [note (notes cwd root)]
                                      (let [path (:path note)
                                            sel (get @remaining path)]
                                        (when (and sel (note-equal? sel note))
                                          (fs/delete path)
                                          (println (str "Deleted " (path-name path)))
                                          (swap! remaining dissoc path))))))
                    (when (seq @remaining)
                      (println (str "Skipped " (count @remaining) " changed or missing handoff(s).")))))))))))))

(defn- printable-code-point? [cp]
  (or (= cp 0x20)
      (let [t (Character/getType (int cp))]
        (not (contains? #{0 12 13 14 15 16 18 19} t)))))

(defn- sanitize-printable [^String s]
  (let [sb (StringBuilder.)]
    (doseq [cp (.toArray (.codePoints s))]
      (.appendCodePoint sb (if (printable-code-point? cp) cp 63)))
    (str sb)))

(defn- lower [^String s]
  (.toLowerCase s Locale/ROOT))

(defn- normalize-abs [s]
  (fs/normalize (fs/absolutize (str s))))

(defn- path-label [path]
  (let [s (str path)]
    (if (empty? s) "." s)))

(defn- folder-scope [s]
  ;; Folder metadata is lexical: preserve ".." rather than resolving it.
  (let [parts (remove #{"" "."} (str/split s #"/"))]
    [(path-label (str (when (str/starts-with? s "/") "/") (str/join "/" parts)))
     (count parts)]))

(defn- relative-to [path root]
  (let [path-abs (normalize-abs path)
        root-abs (normalize-abs root)]
    (if (fs/starts-with? path-abs root-abs)
      (fs/relativize root-abs path-abs)
      (throw (ex-info (str "not relative to root: " root) {:path path :root root})))))

(defn- relpath [path cwd]
  (path-label (fs/relativize (normalize-abs cwd) (normalize-abs path))))

(defn- stem [^String filename]
  (str (fs/strip-ext filename)))

(defn- path-name [path]
  (str (fs/file-name (str path))))

(defn- random-hex [nbytes]
  (let [b (byte-array nbytes)
        rnd (java.security.SecureRandom.)]
    (.nextBytes rnd b)
    (let [sb (StringBuilder.)]
      (doseq [x b]
        (.append sb (format "%02x" (bit-and (int x) 0xff))))
      (str sb))))

(defn- mkdirs! [dir]
  (fs/create-dirs (str dir)))

(defn- refresh-index!
  "Best effort: a stale index must never fail a save or a mark."
  [root]
  (try
    (proc/run-capture {:cmd [(str (fs/path (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path source-file)))))
                                           "bin" "agents-index"))
                             (str root)]} 5000)
    (catch Exception _ nil)))

(defn- note-status-fields-equal? [n status reason]
  (and (= (:status n) status) (= (:reason n) reason)))

(defn- parse-note [path base]
  (let [bytes (try
                (fs/read-all-bytes (str path))
                (catch java.nio.file.NoSuchFileException _ ::missing))]
    (when-not (= ::missing bytes)
      (let [iso (String. bytes StandardCharsets/ISO_8859_1)]
        (when-not (re-find #"\A\s*(?:\z|# Report from )" iso)
          (let [m (re-matcher mark-re iso)]
            (if (.find m)
              (let [start (.start m)
                    body (Arrays/copyOfRange bytes 0 start)
                    status (.group m 1)
                    marked (Long/parseLong (.group m 2))
                    reason (if-let [r (.group m 3)]
                             (String. (.getBytes ^String r StandardCharsets/ISO_8859_1) StandardCharsets/UTF_8)
                             "")]
                {:path (str path) :body body :status status :marked marked :reason reason :base base})
              {:path (str path) :body bytes :status "pending" :marked 0 :reason "" :base base})))))))

(defn- parent-bases [folder]
  (concat (->> (iterate fs/parent folder)
               (take-while #(seq (str %)))
               (map str))
          ["."]))

(defn- first-line-bytes [^bytes bs]
  (let [n (alength bs)]
    (loop [i 0]
      (cond
        (>= i n) bs
        (= (bit-and (int (aget bs i)) 0xff) 10) (Arrays/copyOfRange bs 0 i)
        :else (recur (inc i))))))

(defn- format-marked-date [marked]
  (if (pos? marked)
    (let [inst (java.time.Instant/ofEpochSecond (long marked))
          zdt (java.time.ZonedDateTime/ofInstant inst (java.time.ZoneId/systemDefault))]
      (str " " (.format zdt (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd"))))
    ""))

(defn- note-eligible? [note now]
  (or (= "invalid" (:status note))
      (and (= "done" (:status note)) (>= (- now (:marked note)) retention))))

(defn- tty? [fd]
  (try
    (let [cmd (str "test -t " fd)]
      (zero? (:exit (proc/run-process {:cmd ["/bin/sh" "-c" cmd] :inherit true} nil))))
    (catch Exception _ false)))

(defn project-lock [root f]
  (let [tmp (or (System/getProperty "java.io.tmpdir") "/tmp")
        lock-path (fs/path tmp (str "agent-context-" (state/sha1-hex (str root)) ".lock"))]
    (with-open [ch (FileChannel/open lock-path
                                     (into-array OpenOption [StandardOpenOption/CREATE
                                                             StandardOpenOption/READ
                                                             StandardOpenOption/WRITE]))]
      (.lock ch)
      (f))))

(defn- note-equal? [a b]
  (and (= (:path a) (:path b))
       (= (:status a) (:status b))
       (= (:marked a) (:marked b))
       (= (:reason a) (:reason b))
       (Arrays/equals ^bytes (:body a) ^bytes (:body b))))
