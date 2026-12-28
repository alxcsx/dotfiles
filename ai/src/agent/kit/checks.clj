(ns agent.kit.checks
  "Deterministic kit checks over changed files, added lines and report text."
  (:require [agent.kit.design :as design]
            [agent.kit.proof :as proof]
            [agent.kit.support :as support]
            [agent.kit.tells :as tells]
            [agent.spec :as spec]
            [agent.text :as text]
            [agent.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.net URI UnknownHostException]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util.regex Pattern]))

(declare check-refs check-unused check-deps check-compile check-format unformatted check-test-lint
         check-prose check-blender check-meta check-cites check-render
         strip-report-meta slug-id file-lines test-file? extract-defs skip-symbol?
         symbol-referenced? repo-text-files dep-section-lines extract-dep dep-locked?
         run-checker checker-problems test-block-body has-assertion? prose-non-code-lines
         network-available? default-http-check extract-citations last-nonblank-line)

(def ^:private default-deadline-s 180)
(def ^:private user-agent "Mozilla/5.0 (compatible; LinkCheck/1.0)")

(def registry
  "Check name -> fn of {:root :changed :added :report :ctx} returning problems or {:skipped why}."
  {"refs" #'check-refs
   "unused" #'check-unused
   "deps" #'check-deps
   "compile" #'check-compile
   "format" #'check-format
   "test-lint" #'check-test-lint
   "prose" #'check-prose
   "blender" #'check-blender
   "meta" #'check-meta
   "cites" #'check-cites
   "render" #'check-render
   "proof" #'proof/check
   "design" #'design/check
   "tells" #'tells/check})

(defn parse-waivers
  "Parse `WAIVE <id> <reason>` lines from report text. An empty reason does not count."
  [report]
  (into {}
        (for [[_ id reason] (re-seq #"(?m)^\s*WAIVE\s+(\S+)[ \t]+(\S.*)$" (or report ""))
              :let [clean (text/trim-whitespace reason)]
              :when (not (empty? clean))]
          [id clean])))

(defn run-checks
  "Run named checks under one shared deadline (default 180s).
  Checks that skip, throw, or time out are recorded as :not-run, never :passed."
  [ctx check-names {:keys [root changed added report]}]
  (let [names (vec (distinct check-names))
        waivers (parse-waivers report)
        budget (double (or (:kit-check-seconds ctx) default-deadline-s))
        deadline (+ (spec/mono-now ctx) budget)
        results
        (mapv
         (fn [check-name]
           (let [check-fn (get registry check-name)
                 left (- deadline (spec/mono-now ctx))]
             (cond
               (nil? check-fn)
               {:name check-name :status :not-run :why "unknown check"}

               (<= left 0.0)
               {:name check-name :status :not-run :why "deadline expired"}

               :else
               (let [check-ctx (assoc ctx :check-timeout left :check-deadline deadline)
                     fut (future
                           (try
                             {:ok (check-fn {:root root :changed changed :added added
                                             :report (or report "") :ctx check-ctx})}
                             (catch clojure.lang.ExceptionInfo e
                               (if (= :timeout (:type (ex-data e)))
                                 {:not-run "timed out"}
                                 {:not-run (or (ex-message e) "check error")}))
                             (catch Exception e
                               {:not-run (or (ex-message e) (.getSimpleName (class e)))})))
                     ms (max 1 (long (Math/ceil (* 1000.0 left))))
                     outcome (deref fut ms ::timeout)]
                 (if (= outcome ::timeout)
                   (do
                     (future-cancel fut)
                     {:name check-name :status :not-run :why "timed out"})
                   (if-let [why (:not-run outcome)]
                     {:name check-name :status :not-run :why why}
                     (let [res (:ok outcome)]
                       (if-not (sequential? res)
                         {:name check-name :status :not-run :why (str (or (:skipped res) "check gave no result"))}
                         (let [probs (vec res)
                               waived (vec (keep (fn [p]
                                                   (when-let [r (get waivers (:id p))]
                                                     (assoc p :reason r)))
                                                 probs))
                               open (vec (remove #(contains? waivers (:id %)) probs))]
                           {:name check-name
                            :status (if (empty? open) :passed :failed)
                            :open open
                            :waived waived})))))))))
         names)]
    {:passed (count (filter #(= :passed (:status %)) results))
     :total (count results)
     :results results
     :open (vec (mapcat :open results))
     :waived (vec (mapcat :waived results))
     :not-run (vec (keep (fn [{:keys [name status why]}]
                           (when (= :not-run status) {:check name :why why}))
                         results))}))

;; ---------------------------------------------------------------------------
;; 1. refs

(defn- check-refs [{:keys [root report]}]
  (let [cleaned (-> (strip-report-meta report)
                    (str/replace #"https?://\S+" " ")
                    (str/replace #"file://\S+" " "))
        seen (atom #{})
        problems (atom [])]
    (doseq [[_ raw-path start-s end-s] (support/file-refs cleaned)
            :let [clean-path (str/replace raw-path #"^\./" "")
                  start (parse-long start-s)
                  end (when end-s (parse-long end-s))
                  k [clean-path start end]]
            :when (and (some? start) (not (contains? @seen k)))]
      (swap! seen conj k)
      (let [full (if (str/starts-with? raw-path "/")
                   (fs/path raw-path)
                   (fs/path root clean-path))
            where (str raw-path ":" start-s (when end-s (str "-" end-s)))
            id (str "refs:" clean-path ":" start-s)]
        (if-not (fs/regular-file? full)
          (swap! problems conj {:id id :where where :message (str "file does not exist: " raw-path)})
          (let [n (count (file-lines full))]
            (cond
              (or (< start 1) (> start n))
              (swap! problems conj {:id id :where where
                                    :message (str "line " start " out of range (file has " n " lines)")})
              (and (some? end) (or (< end start) (> end n)))
              (swap! problems conj {:id id :where where
                                    :message (str "line range " start "-" end " out of range (file has " n " lines)")}))))))
    @problems))

;; ---------------------------------------------------------------------------
;; 2. unused

(def ^:private unused-exts
  #{"clj" "cljs" "cljc" "js" "jsx" "ts" "tsx" "mjs" "cjs" "py" "ex" "exs" "gd" "cs" "sh" "bash"})

(def ^:private ignored-symbols
  #{"-main" "main" "Main" "init" "setup" "teardown" "default" "handler" "run" "start" "stop"
    "call" "apply" "new" "constructor" "toString" "valueOf" "dispose" "Dispose"
    "_ready" "_process" "_physics_process" "_input" "_unhandled_input" "_enter_tree"
    "_exit_tree" "_draw" "_notification" "_init" "_get" "_set"
    "Awake" "Start" "Update" "FixedUpdate" "LateUpdate" "OnEnable" "OnDisable" "OnDestroy"
    "OnGUI" "OnValidate" "OnTriggerEnter" "OnTriggerExit" "OnCollisionEnter" "OnCollisionExit"
    "start_link" "child_spec" "handle_call" "handle_cast" "handle_info" "terminate"
    "mount" "render" "handle_event" "handle_params" "changeset" "up" "down" "change"
    "deftest"})

(defn- check-unused [{:keys [root changed added ctx]}]
  (let [problems (atom [])]
    (doseq [rel changed
            :let [ext (some-> (fs/extension rel) str/lower-case)]
            :when (and (contains? unused-exts ext)
                       (not (test-file? rel))
                       (fs/regular-file? (fs/path root rel)))]
      (let [defs (extract-defs ext (get added rel []))]
        (doseq [{:keys [sym line]} defs
                :when (and (not (skip-symbol? sym))
                           (not (symbol-referenced? ctx root rel line ext sym)))]
          (swap! problems conj {:id (str "unused:" sym)
                                :where (str rel ":" line)
                                :message (str "new top-level symbol '" sym "' has no other reference in the repository")}))))
    @problems))

;; ---------------------------------------------------------------------------
;; 3. deps

(def ^:private dep-manifests
  #{"package.json" "pyproject.toml" "mix.exs" "deps.edn" "Cargo.toml" "go.mod"})

(defn- check-deps [{:keys [root changed added]}]
  (let [problems (atom [])]
    (doseq [rel changed
            :let [base (str (fs/file-name rel))
                  full (fs/path root rel)]
            :when (and (contains? dep-manifests base) (fs/regular-file? full))]
      (let [lines (file-lines full)
            dep-lines (dep-section-lines base lines)
            seen (atom #{})]
        (doseq [{:keys [line text]} (get added rel [])
                :when (contains? dep-lines line)
                :let [dep (extract-dep base text)]
                :when (and (some? dep) (not (contains? @seen dep)))]
          (swap! seen conj dep)
          (let [locked? (dep-locked? root (fs/parent full) base dep)]
            (swap! problems conj
                   {:id (str "deps:" (slug-id dep))
                    :where (str rel ":" line)
                    :message (str "new dependency '" dep "' requires WAIVE with reason"
                                  (when-not locked? " (not in lockfile or installed)"))})))))
    @problems))

;; ---------------------------------------------------------------------------
;; 4. compile

(defn- check-compile [{:keys [root changed ctx]}]
  (let [existing (filterv #(fs/regular-file? (fs/path root %)) changed)
        by-ext (fn [exts] (filterv #(contains? exts (some-> (fs/extension %) str/lower-case)) existing))
        which (:which-fn ctx)
        local-tsc (let [p (fs/path root "node_modules" ".bin" "tsc")]
                    (when (fs/executable? p) (str p)))
        checkers (cond-> []
                   (and (seq (by-ext #{"ts" "tsx"})) (fs/regular-file? (fs/path root "tsconfig.json")))
                   (conj {:tool "tsc" :bin (or local-tsc (which "tsc"))
                          :cmd #(vector % "--noEmit") :files (by-ext #{"ts" "tsx"})})

                   (and (seq (by-ext #{"ex" "exs"})) (fs/regular-file? (fs/path root "mix.exs")))
                   (conj {:tool "mix" :bin (which "mix")
                          :cmd #(vector % "compile" "--warnings-as-errors") :files (by-ext #{"ex" "exs"})})

                   (seq (by-ext #{"clj" "cljs" "cljc"}))
                   (conj {:tool "clj-kondo" :bin (which "clj-kondo")
                          :cmd #(into [% "--cache" "false" "--lint"] (by-ext #{"clj" "cljs" "cljc"}))
                          :files (by-ext #{"clj" "cljs" "cljc"})})

                   (seq (by-ext #{"py"}))
                   (conj {:tool "ruff" :bin (which "ruff")
                          :cmd #(into [% "check" "--select" "F821"] (by-ext #{"py"}))
                          :files (by-ext #{"py"})})

                   (and (seq (by-ext #{"rs"})) (fs/regular-file? (fs/path root "Cargo.toml")))
                   (conj {:tool "cargo" :bin (which "cargo")
                          :cmd #(vector % "check" "--message-format=short") :files (by-ext #{"rs"})})

                   (and (seq (by-ext #{"go"})) (fs/regular-file? (fs/path root "go.mod")))
                   (conj {:tool "go" :bin (which "go")
                          :cmd #(vector % "vet" "./...") :files (by-ext #{"go"})}))]
    (if (empty? checkers)
      []
      (let [available (filterv #(some? (:bin %)) checkers)
            missing (mapv :tool (remove #(some? (:bin %)) checkers))]
        (if (empty? available)
          {:skipped (str "missing tool: " (str/join ", " missing))}
          (vec (mapcat #(run-checker ctx root %) available)))))))

;; ---------------------------------------------------------------------------
;; 5. format

(defn- check-format [{:keys [root changed ctx]}]
  (let [of (fn [exts] (filterv #(and (contains? exts (some-> (fs/extension %) str/lower-case))
                                     (fs/regular-file? (fs/path root %)))
                               changed))
        found (for [[tool args exts] [["mix" ["format" "--check-formatted"] #{"ex" "exs"}]
                                      ["cljfmt" ["check"] #{"clj" "cljs" "cljc" "bb"}]]
                    :let [files (of exts)]
                    :when (seq files)]
                (if-let [bin ((:which-fn ctx) tool)]
                  (unformatted ctx root tool (into [bin] args) files)
                  {:skipped (str tool " not installed")}))
        ran (remove :skipped found)]
    (if (and (seq found) (empty? ran))
      (first found)
      (vec (mapcat :problems ran)))))

(defn- unformatted [ctx root tool argv files]
  (let [res (support/run ctx (into argv files)
                         (cond-> {:dir root :merge-stderr? true}
                           (:check-timeout ctx) (assoc :timeout (:check-timeout ctx))))
        hit (filterv #(str/includes? (or (:out res) "") %) files)]
    {:problems (when-not (zero? (:exit res))
                 (for [f (if (seq hit) hit [(first files)])]
                   {:id (str "format:" f)
                    :where (str f ":1")
                    :message (str "file is not formatted (run " (if (= tool "mix") "mix format" "cljfmt fix") ")")}))}))

;; ---------------------------------------------------------------------------
;; 6. test-lint

(def ^:private test-skip-re
  (re-pattern
   (str "\\b(?:it|test|describe)\\.(?:only|skip)\\s*\\(|\\bx(?:it|describe|test)\\s*\\(|"
        "@pytest\\.mark\\.skip\\b|@unittest\\.skip\\b|\\bpytest\\.skip\\s*\\(|\\^:skip\\b|"
        "@tag\\s+:skip\\b|#\\[ignore\\b|\\.Skip(?:f|Now)?\\s*\\(|"
        "\\[(?:Fact|Test|Theory)\\s*\\([^)]*Skip\\s*=|\\[Ignore\\b")))

(def ^:private test-sleep-re
  (re-pattern
   (str "\\bThread/sleep\\b|\\bThread\\.sleep\\b|\\btime\\.sleep\\b|\\basyncio\\.sleep\\b|"
        ":timer\\.sleep\\b|\\bProcess\\.sleep\\b|\\bstd::thread::sleep\\b|\\bTask\\.Delay\\b|"
        "(?:^|[;&|]\\s*)sleep\\s+\\d+")))

(def ^:private test-always-true-re
  (re-pattern
   (str "\\(is\\s+true\\s*\\)|\\(is\\s+\\(=\\s+([^\\s()]+)\\s+\\1\\s*\\)\\)|"
        "\\bassert\\s+True\\b|\\bassert\\s+true\\b|"
        "\\bassert_eq!\\s*\\(\\s*([^,\\s()]+)\\s*,\\s*\\2\\s*\\)|"
        "\\bexpect\\s*\\(\\s*true\\s*\\)\\.(?:toBe|toEqual|toBeTruthy)\\s*\\(\\s*(?:true)?\\s*\\)|"
        "\\bassertEqual\\s*\\(\\s*([^,\\s()]+)\\s*,\\s*\\3\\s*\\)|"
        "\\bAssert\\.(?:True|IsTrue)\\s*\\(\\s*true\\s*\\)")))

(def ^:private test-start-patterns
  [[:clj #"^\s*\(deftest\s+([A-Za-z0-9_?!-]+)"]
   [:py #"^\s*(?:async\s+)?def\s+(test_[A-Za-z0-9_]+)\s*\("]
   [:js #"^\s*(?:it|test)\s*\(\s*['\"`]([^'\"`]+)['\"`]"]
   [:ex #"^\s*test\s+\"([^\"]+)\"\s+.*do\b"]
   [:go #"^\s*func\s+(Test[A-Za-z0-9_]+)\s*\("]
   [:rs #"^\s*#\[test\]"]])

(defn- check-test-lint [{:keys [root changed added]}]
  (let [problems (atom [])]
    (doseq [rel changed
            :let [full (fs/path root rel)
                  added-lines (get added rel [])]
            :when (and (seq added-lines)
                       (fs/regular-file? full)
                       (or (test-file? rel)
                           (some (fn [{:keys [text]}]
                                   (some #(re-find (second %) text) test-start-patterns))
                                 added-lines)))]
      (let [all-lines (file-lines full)]
        (doseq [{:keys [line text]} added-lines]
          (when (re-find test-skip-re text)
            (swap! problems conj {:id (str "test-lint:skip:" rel ":" line)
                                  :where (str rel ":" line)
                                  :message "added test uses .only or skip"}))
          (when (re-find test-sleep-re text)
            (swap! problems conj {:id (str "test-lint:sleep:" rel ":" line)
                                  :where (str rel ":" line)
                                  :message "added test contains a sleep"}))
          (when (re-find test-always-true-re text)
            (swap! problems conj {:id (str "test-lint:always-true:" rel ":" line)
                                  :where (str rel ":" line)
                                  :message "added test has an always-true assertion"}))
          (when-let [[kind name] (some (fn [[k pat]]
                                         (when-let [m (re-find pat text)]
                                           [k (if (vector? m) (second m) (str "line-" line))]))
                                       test-start-patterns)]
            (let [body (test-block-body kind all-lines (dec line))]
              (when-not (has-assertion? body)
                (swap! problems conj {:id (str "test-lint:no-assert:" rel ":" line)
                                      :where (str rel ":" line)
                                      :message (str "added test '" name "' has no assertion")})))))))
    @problems))

;; ---------------------------------------------------------------------------
;; 7. prose

(def ^:private prose-exts #{"md" "txt" "rst"})

(def ^:private ai-word-re
  (re-pattern
   (str "(?i)\\b(?:delve|delves|delving|tapestry|testament|vibrant|pivotal|paramount|"
        "underscores|underscore|multifaceted|intricate|realm|embark|foster|fostering|"
        "leverage|leveraging|nuanced|seamless|seamlessly|streamline|streamlining|"
        "cutting-edge|game-changer|holistic|robust|synergy|elevate|beacon)\\b")))

(def ^:private not-just-re
  #"(?i)\bnot\s+(?:just|only|merely)\b[^.!?\n]{1,80}\bbut\s+(?:also\s+)?\b")

(def ^:private summary-closer-re
  (re-pattern
   (str "(?i)^(?:#+\\s*)?(?:in\\s+conclusion|to\\s+summarize|in\\s+summary|overall,|"
        "to\\s+wrap\\s+up|all\\s+in\\s+all|ultimately,|moving\\s+forward,|the\\s+bottom\\s+line)\\b")))

(def ^:private bold-bullet-re #"^\s*[-*+]\s+\*\*[^*]+\*\*")

(defn- check-prose [{:keys [root changed added]}]
  (let [problems (atom [])]
    (doseq [rel changed
            :let [ext (some-> (fs/extension rel) str/lower-case)
                  full (fs/path root rel)]
            :when (and (contains? prose-exts ext) (fs/regular-file? full))]
      (let [prose-line-nums (prose-non-code-lines ext (file-lines full))
            added-prose (filterv #(contains? prose-line-nums (:line %)) (get added rel []))
            non-empty (count (remove #(str/blank? (:text %)) added-prose))
            dash-count (atom 0)
            first-dash-line (atom nil)
            bullet-run (atom [])
            flush-bullets!
            (fn []
              (when (>= (count @bullet-run) 3)
                (let [start-line (first @bullet-run)]
                  (swap! problems conj {:id (str "prose:bold-bullets:" rel ":" start-line)
                                        :where (str rel ":" start-line)
                                        :message (str "bold-label bullet run (" (count @bullet-run) " items)")})))
              (reset! bullet-run []))]
        (doseq [{:keys [line text]} added-prose]
          (let [plain (str/replace text #"`[^`]+`" " ")]
            (when-let [m (re-find ai-word-re plain)]
              (swap! problems conj {:id (str "prose:ai-word:" rel ":" line)
                                    :where (str rel ":" line)
                                    :message (str "stock AI word '" m "'")}))
            (when (re-find not-just-re plain)
              (swap! problems conj {:id (str "prose:not-just:" rel ":" line)
                                    :where (str rel ":" line)
                                    :message "stock 'not just X but Y' phrasing"}))
            (when (re-find summary-closer-re (str/trim plain))
              (swap! problems conj {:id (str "prose:summary-closer:" rel ":" line)
                                    :where (str rel ":" line)
                                    :message "stock summary closer"}))
            (let [dashes (count (re-seq #"—|\s--\s|\s–\s" plain))]
              (when (pos? dashes)
                (when (nil? @first-dash-line) (reset! first-dash-line line))
                (swap! dash-count + dashes)))
            (if (re-find bold-bullet-re text)
              (swap! bullet-run conj line)
              (when-not (str/blank? text)
                (flush-bullets!)))))
        (flush-bullets!)
        (when (and (>= @dash-count 3)
                   (> (/ (double @dash-count) (max 1 non-empty)) 0.25))
          (swap! problems conj {:id (str "prose:dash-density:" rel)
                                :where (str rel ":" @first-dash-line)
                                :message (str "high dash density (" @dash-count " dashes in "
                                              non-empty " added prose lines)")}))))
    @problems))

;; ---------------------------------------------------------------------------
;; 8. blender

(defn- check-blender [{:keys [root changed ctx]}]
  (let [bpy-files (filterv (fn [rel]
                             (let [full (fs/path root rel)]
                               (and (= "py" (some-> (fs/extension rel) str/lower-case))
                                    (fs/regular-file? full)
                                    (some? (re-find #"(?m)^\s*(?:import\s+bpy\b|from\s+bpy\b)"
                                                    (slurp (str full)))))))
                           changed)]
    (if (empty? bpy-files)
      []
      (if-let [blender ((:which-fn ctx) "blender")]
        (vec (keep (fn [rel]
                     (let [abs (str (fs/path root rel))
                           res (support/run ctx [blender "--background" "--factory-startup"
                                                 "--python-exit-code" "1" "--python" abs]
                                            (cond-> {:dir root :merge-stderr? true}
                                              (:check-timeout ctx) (assoc :timeout (:check-timeout ctx))))]
                       (when-not (zero? (:exit res))
                         {:id (str "blender:" rel)
                          :where (str rel ":1")
                          :message (str "blender exited " (:exit res)
                                        (when-let [line (last-nonblank-line (:out res))]
                                          (str ": " (text/slice-code-points line 0 160))))})))
                   bpy-files))
        {:skipped "blender not installed"}))))

;; ---------------------------------------------------------------------------
;; 9. meta

(defn- check-meta [{:keys [root changed]}]
  (let [asset-changed (filterv #(str/starts-with? % "Assets/") changed)]
    (if (empty? asset-changed)
      []
      (let [problems (atom [])
            changed-set (set asset-changed)
            assets-dir (fs/path root "Assets")
            all-metas (if (fs/directory? assets-dir)
                        (mapv #(str (fs/relativize root %))
                              (filter fs/regular-file? (fs/glob assets-dir "**.meta")))
                        [])]
        (doseq [rel asset-changed
                :let [full (fs/path root rel)]]
          (when (and (not (str/ends-with? rel ".meta")) (fs/exists? full))
            (when-not (fs/regular-file? (fs/path root (str rel ".meta")))
              (swap! problems conj {:id (str "meta:missing:" rel)
                                    :where (str rel ":1")
                                    :message "missing .meta file for asset"}))))
        (let [by-guid (atom {})]
          (doseq [meta-rel all-metas
                  :let [target-rel (subs meta-rel 0 (- (count meta-rel) 5))
                        meta-full (fs/path root meta-rel)]]
            (when-not (fs/exists? (fs/path root target-rel))
              (swap! problems conj {:id (str "meta:orphan:" meta-rel)
                                    :where (str meta-rel ":1")
                                    :message (str "orphan .meta file (missing " target-rel ")")}))
            (when-let [[_ guid] (re-find #"(?m)^guid:\s*([0-9a-fA-F]{32})\b" (slurp (str meta-full)))]
              (swap! by-guid update (str/lower-case guid) (fnil conj []) meta-rel)))
          (doseq [[guid files] @by-guid
                  :when (and (> (count files) 1)
                             (some #(or (contains? changed-set %)
                                        (contains? changed-set (subs % 0 (- (count %) 5))))
                                   files))
                  :let [ordered (sort files)
                        primary (or (first (filter changed-set ordered)) (first ordered))
                        others (remove #{primary} ordered)]]
            (swap! problems conj {:id (str "meta:dup-guid:" guid)
                                  :where (str primary ":1")
                                  :message (str "duplicate guid " guid " also in " (str/join ", " others))})))
        @problems))))

;; ---------------------------------------------------------------------------
;; 10. cites

(defn- check-cites [{:keys [root changed added report ctx]}]
  (let [targets (extract-citations root changed added report)]
    (if (empty? targets)
      []
      (let [http-fn (:http-fn ctx)]
        (if (and (nil? http-fn) (not (network-available?)))
          {:skipped "no network"}
          (let [probe (or http-fn (partial default-http-check (:check-timeout ctx)))
                problems (atom [])]
            (doseq [{:keys [url where]} targets]
              (let [{:keys [status unknown-host]} (probe url)]
                (cond
                  unknown-host
                  (swap! problems conj {:id (str "cites:" (slug-id url))
                                        :where where
                                        :message (str "unknown host: " url)})

                  (contains? #{404 410} status)
                  (swap! problems conj {:id (str "cites:" (slug-id url))
                                        :where where
                                        :message (str "HTTP " status ": " url)}))))
            @problems))))))

;; ---------------------------------------------------------------------------
;; 11. render

(def ^:private doc-exts #{"docx" "pptx" "pdf"})

(defn- check-render [{:keys [root changed ctx]}]
  (let [docs (filterv #(and (contains? doc-exts (some-> (fs/extension %) str/lower-case))
                            (fs/regular-file? (fs/path root %)))
                      changed)]
    (if (empty? docs)
      []
      (let [which (:which-fn ctx)
            needs-soffice? (boolean (some #(contains? #{"docx" "pptx"} (some-> (fs/extension %) str/lower-case)) docs))
            pdftotext (which "pdftotext")
            soffice (when needs-soffice? (which "soffice"))
            missing (cond-> []
                      (nil? pdftotext) (conj "pdftotext")
                      (and needs-soffice? (nil? soffice)) (conj "soffice"))]
        (if (seq missing)
          {:skipped (str (str/join ", " missing) " not installed")}
          (let [problems (atom [])]
            (doseq [rel docs
                    :let [ext (some-> (fs/extension rel) str/lower-case)
                          abs (str (fs/path root rel))]]
              (let [check-pdf!
                    (fn [pdf-path]
                      (let [res (support/run ctx [pdftotext (str pdf-path) "-"]
                                             (cond-> {:dir root}
                                               (:check-timeout ctx) (assoc :timeout (:check-timeout ctx))))
                            out (or (:out res) "")]
                        (when (or (not (zero? (:exit res)))
                                  (and (not (str/includes? out "\f")) (str/blank? out)))
                          (swap! problems conj {:id (str "render:" rel)
                                                :where (str rel ":1")
                                                :message (str "failed to render at least one page"
                                                              (when-let [e (last-nonblank-line (:err res))]
                                                                (str ": " e)))}))))]
                (if (= ext "pdf")
                  (check-pdf! abs)
                  (fs/with-temp-dir [tmp {}]
                    (let [profile (str "file://" (fs/path tmp "profile"))
                          conv (support/run ctx [soffice "--headless"
                                                 (str "-env:UserInstallation=" profile)
                                                 "--convert-to" "pdf"
                                                 "--outdir" (str tmp) abs]
                                            (cond-> {:dir root :merge-stderr? true}
                                              (:check-timeout ctx) (assoc :timeout (:check-timeout ctx))))
                          pdf (first (fs/glob tmp "*.pdf"))]
                      (if (and (zero? (:exit conv)) (some? pdf) (fs/regular-file? pdf))
                        (check-pdf! pdf)
                        (swap! problems conj {:id (str "render:" rel)
                                              :where (str rel ":1")
                                              :message (str "soffice conversion failed (exit " (:exit conv) ")")})))))))
            @problems))))))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- strip-report-meta [report]
  (->> (text/split-lines-or-empty (or report ""))
       (remove #(or (re-find #"^\s*WAIVE\s+" %)
                    (re-find #"^(?:KIT|CHECKS|SCOPE|SIBLING)\b" %)))
       (str/join "\n")))

(defn- slug-id [s]
  (let [clean (-> (str s)
                  (str/replace #"^https?://" "")
                  (str/replace #"[^A-Za-z0-9._/-]+" "_")
                  (str/replace #"^_+|_+$" ""))]
    (text/slice-code-points clean 0 64)))

(defn- file-lines [path]
  (text/split-lines-or-empty (slurp (str path) :encoding "UTF-8")))

(defn- test-file? [rel]
  (support/test-file? rel))

(defn- extract-defs [ext added-lines]
  (let [pat (case ext
              ("clj" "cljs" "cljc")
              #"^\((?:defn-?|defmacro|defmulti|defonce|def)\s+(?:\^[^\s]+\s+)*([A-Za-z][A-Za-z0-9_*!?<>+-]*)"
              ("js" "jsx" "ts" "tsx" "mjs" "cjs")
              #"^(?:export\s+(?:default\s+)?)?(?:async\s+)?(?:function\*?|class|const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)"
              "py"
              #"^(?:(?:async\s+)?(?:def|class)\s+([A-Za-z_][A-Za-z0-9_]*)|([A-Z][A-Z0-9_]{2,})\s*=)"
              ("ex" "exs")
              #"^\s{0,2}(?:def|defp|defmacro|defmacrop|defmodule)\s+([A-Za-z_][A-Za-z0-9_!?]*)"
              "gd"
              #"^(?:static\s+)?(?:func|class|const)\s+([A-Za-z_][A-Za-z0-9_]*)"
              "cs"
              (re-pattern
               (str "^\\s{0,4}(?:(?:public|private|protected|internal|static|async|virtual|"
                    "override|abstract|sealed|readonly|const)\\s+)+"
                    "(?:(?:class|struct|interface|record|enum)\\s+|[\\w<>\\[\\]?]+\\s+)"
                    "([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\(|[{;=<])"))
              ("sh" "bash")
              #"^(?:function\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)"
              nil)]
    (if (nil? pat)
      []
      (vec (keep (fn [{:keys [line text]}]
                   (when-let [m (re-find pat text)]
                     (when-let [sym (some value/present (rest m))]
                       {:sym sym :line line})))
                 added-lines)))))

(defn- skip-symbol? [sym]
  (or (< (count sym) 2)
      (contains? ignored-symbols sym)
      (and (str/starts-with? sym "__") (str/ends-with? sym "__"))))

(defn- word-pattern [ext sym]
  (let [q (Pattern/quote sym)]
    (if (contains? #{"clj" "cljs" "cljc"} ext)
      (re-pattern (str "(?<![A-Za-z0-9_*!?<>+-])" q "(?![A-Za-z0-9_*!?<>+-])"))
      (re-pattern (str "(?<![A-Za-z0-9_$])" q "(?![A-Za-z0-9_$])")))))

(defn- symbol-referenced? [ctx root def-file def-line ext sym]
  (let [pat (word-pattern ext sym)
        clj? (contains? #{"clj" "cljs" "cljc"} ext)
        skip-line? (fn [rel ln text]
                     (or (and (= rel def-file) (= ln def-line))
                         (and clj? (= rel def-file)
                              (some? (re-find #"^\s*\(declare\b" text)))))
        git-res (support/run ctx ["git" "-C" (str root) "grep" "--untracked" "-n" "-I" "-F" "--" sym]
                             {:dir root})]
    (if (contains? #{0 1} (:exit git-res))
      (boolean
       (some (fn [hit]
               (when-let [[_ rel ln-s text] (re-matches #"^([^:]+):(\d+):(.*)$" hit)]
                 (let [ln (parse-long ln-s)]
                   (and (not (skip-line? rel ln text))
                        (some? (re-find pat text))))))
             (text/split-lines-or-empty (:out git-res))))
      (boolean
       (some (fn [file]
               (let [rel (str (fs/relativize root file))]
                 (some (fn [[idx text]]
                         (let [ln (inc idx)]
                           (and (not (skip-line? rel ln text))
                                (some? (re-find pat text)))))
                       (map-indexed vector (try (file-lines file) (catch Exception _ []))))))
             (repo-text-files root))))))

(defn- repo-text-files [root]
  (->> (fs/glob root "**")
       (filter (fn [p]
                 (and (fs/regular-file? p)
                      (not (str/includes? (str (fs/relativize root p)) ".git/"))
                      (< (fs/size p) 512000))))))

(defn- dep-section-lines [base lines]
  (case base
    "package.json"
    (loop [i 0 depth 0 in-dep? false dep-depth nil acc #{}]
      (if (>= i (count lines))
        acc
        (let [line (nth lines i)
              ln (inc i)
              opens (count (re-seq #"\{" line))
              closes (count (re-seq #"\}" line))
              next-depth (+ depth (- opens closes))
              starts-dep? (some? (re-find #"\"(?:dependencies|devDependencies|peerDependencies|optionalDependencies)\"\s*:\s*\{" line))]
          (cond
            starts-dep?
            (recur (inc i) next-depth true depth (if (> next-depth depth) acc (conj acc ln)))

            (and in-dep? (<= next-depth dep-depth))
            (recur (inc i) next-depth false nil acc)

            in-dep?
            (recur (inc i) next-depth true dep-depth (conj acc ln))

            :else
            (recur (inc i) next-depth false nil acc)))))

    "Cargo.toml"
    (loop [i 0 in-dep? false acc #{}]
      (if (>= i (count lines))
        acc
        (let [line (str/trim (nth lines i))
              ln (inc i)]
          (if (str/starts-with? line "[")
            (recur (inc i)
                   (boolean (re-find #"^\[(?:workspace\.)?(?:dev-|build-)?dependencies(?:\.|\])" line))
                   acc)
            (recur (inc i) in-dep? (if in-dep? (conj acc ln) acc))))))

    "pyproject.toml"
    (loop [i 0 in-sec? false in-arr? false acc #{}]
      (if (>= i (count lines))
        acc
        (let [line (str/trim (nth lines i))
              ln (inc i)]
          (cond
            (str/starts-with? line "[")
            (let [sec-re (re-pattern
                          (str "^\\[(?:project(?:\\.optional-dependencies)?|dependency-groups|"
                               "tool\\.poetry(?:\\.group\\.[^.]+)?\\.dependencies)\\]"))
                  sec? (boolean (re-find sec-re line))]
              (recur (inc i) sec? false acc))

            (and in-sec? (re-find #"^(?:dependencies|dev|test|optional)\s*=\s*\[" line))
            (let [closed? (str/includes? (subs line (str/index-of line "[")) "]")]
              (recur (inc i) in-sec? (not closed?) (conj acc ln)))

            in-arr?
            (recur (inc i) in-sec? (not (str/includes? line "]")) (conj acc ln))

            in-sec?
            (recur (inc i) in-sec? false (conj acc ln))

            :else
            (recur (inc i) false false acc)))))

    (set (range 1 (inc (count lines))))))

(defn- extract-dep [base text]
  (let [t (str/trim text)]
    (when-not (or (empty? t) (str/starts-with? t "#") (str/starts-with? t "//"))
      (case base
        "package.json" (second (re-find #"^\"([^\"]+)\"\s*:\s*\"[^\"]+\"" t))
        "pyproject.toml" (or (second (re-find #"^[\"']([A-Za-z0-9][A-Za-z0-9._-]*)(?:[\[<>!=~; @\"']|$)" t))
                             (let [k (second (re-find #"^([A-Za-z0-9][A-Za-z0-9._-]*)\s*=" t))]
                               (when (and k (not (contains? #{"name" "version" "description" "readme"
                                                              "requires-python" "python" "license"} k)))
                                 k)))
        "mix.exs" (second (re-find #"\{:([a-z][a-z0-9_]*)\s*," t))
        "deps.edn" (second (re-find #"^([a-zA-Z0-9._-]+/[a-zA-Z0-9._-]+)\s*\{" t))
        "Cargo.toml" (second (re-find #"^([A-Za-z0-9_-]+)\s*=" t))
        "go.mod" (second (re-find #"^(?:require\s+)?([a-zA-Z0-9.-]+\.[a-zA-Z0-9.-]+/[a-zA-Z0-9._/-]+)\s+v" t))
        nil))))

(defn- dep-locked? [root manifest-dir base dep]
  (let [dirs (distinct [manifest-dir (fs/path root)])
        norm-py #(str/lower-case (str/replace % #"[_.-]+" "-"))
        file-has? (fn [fname pred]
                    (boolean
                     (some (fn [d]
                             (let [p (fs/path d fname)]
                               (when (fs/regular-file? p)
                                 (pred (slurp (str p) :encoding "UTF-8")))))
                           dirs)))]
    (case base
      "package.json"
      (or (boolean (some #(fs/exists? (fs/path % "node_modules" dep)) dirs))
          (some #(file-has? % (fn [s] (str/includes? s dep)))
                ["package-lock.json" "pnpm-lock.yaml" "yarn.lock" "bun.lock"]))

      "pyproject.toml"
      (let [target (norm-py dep)]
        (boolean (some #(file-has? % (fn [s] (str/includes? (norm-py s) target)))
                       ["uv.lock" "poetry.lock" "pdm.lock" "Pipfile.lock" "requirements.lock"])))

      "mix.exs"
      (or (boolean (some #(fs/directory? (fs/path % "deps" dep)) dirs))
          (file-has? "mix.lock" #(str/includes? % (str "\"" dep "\""))))

      "deps.edn"
      (file-has? "deps.lock" #(str/includes? % dep))

      "Cargo.toml"
      (file-has? "Cargo.lock" #(str/includes? % (str "name = \"" dep "\"")))

      "go.mod"
      (file-has? "go.sum" #(str/includes? % dep))

      false)))

(defn- run-checker [ctx root {:keys [bin cmd files]}]
  (let [res (support/run ctx (cmd bin)
                         (cond-> {:dir root :merge-stderr? true}
                           (:check-timeout ctx) (assoc :timeout (:check-timeout ctx))))]
    (if (zero? (:exit res))
      []
      (checker-problems root files (:out res)))))

(defn- checker-problems [root files out]
  (let [root-prefix (str (fs/normalize (fs/absolutize root)) "/")
        file-set (set files)
        by-base (group-by #(str (fs/file-name %)) files)
        resolve-rel (fn [raw]
                      (let [clean (-> raw
                                      (str/replace #"^\./" "")
                                      (str/replace root-prefix ""))]
                        (cond
                          (contains? file-set clean) clean
                          (= 1 (count (get by-base clean))) (first (get by-base clean))
                          :else nil)))
        seen (atom #{})]
    (vec
     (keep (fn [line]
             (when-let [[_ raw ln-s msg]
                        (or (re-matches #"^(.+?):(\d+)(?::\d+)?:\s*(.+)$" line)
                            (re-matches #"^(.+?)\((\d+),\d+\):\s*(.+)$" line))]
               (when-let [rel (resolve-rel (str/trim raw))]
                 (let [k [rel ln-s msg]]
                   (when-not (contains? @seen k)
                     (swap! seen conj k)
                     {:id (str "compile:" rel ":" ln-s)
                      :where (str rel ":" ln-s)
                      :message (text/slice-code-points (str/trim msg) 0 180)})))))
           (text/split-lines-or-empty out)))))

(defn- test-block-body [kind lines start-idx]
  (let [n (count lines)]
    (case kind
      :clj
      (loop [i start-idx depth 0 started? false acc []]
        (if (>= i n)
          (str/join "\n" acc)
          (let [line (nth lines i)
                opens (count (re-seq #"\(" line))
                closes (count (re-seq #"\)" line))
                d (+ depth (- opens closes))
                now-started? (or started? (pos? opens))]
            (if (and now-started? (<= d 0))
              (str/join "\n" (conj acc line))
              (recur (inc i) d now-started? (conj acc line))))))

      :py
      (let [first-line (nth lines start-idx)
            base-indent (count (re-find #"^\s*" first-line))]
        (loop [i (inc start-idx) acc [first-line]]
          (if (>= i n)
            (str/join "\n" acc)
            (let [line (nth lines i)
                  indent (count (re-find #"^\s*" line))]
              (if (and (not (str/blank? line)) (<= indent base-indent))
                (str/join "\n" acc)
                (recur (inc i) (conj acc line)))))))

      :ex
      (loop [i start-idx depth 0 started? false acc []]
        (if (>= i n)
          (str/join "\n" acc)
          (let [line (nth lines i)
                opens (count (re-seq #"\bdo\b" line))
                closes (count (re-seq #"\bend\b" line))
                d (+ depth (- opens closes))
                now-started? (or started? (pos? opens))]
            (if (and now-started? (<= d 0))
              (str/join "\n" (conj acc line))
              (recur (inc i) d now-started? (conj acc line))))))

      ;; :js :go :rs
      (loop [i start-idx depth 0 started? false acc []]
        (if (>= i n)
          (str/join "\n" acc)
          (let [line (nth lines i)
                opens (count (re-seq #"\{" line))
                closes (count (re-seq #"\}" line))
                d (+ depth (- opens closes))
                now-started? (or started? (pos? opens))]
            (if (and now-started? (<= d 0))
              (str/join "\n" (conj acc line))
              (recur (inc i) d now-started? (conj acc line)))))))))

(def ^:private assertion-re
  (re-pattern
   (str "(?:\\((?:is|are|thrown\\?|thrown-with-msg\\?)\\b|"
        "(?<![A-Za-z0-9_-])(?:assert(?:[A-Za-z0-9_]*!?\\s*\\(|\\s+[^\\s])|"
        "expect\\s*\\(|should(?:\\.|_|\\s)|refute\\s+|verify\\s*\\(|must_\\w+|"
        "Assert\\.|Should\\.)|\\.(?:Error|Errorf|Fatal|Fatalf|Fail|FailNow)\\s*\\()")))

(defn- has-assertion? [body]
  (boolean (re-find assertion-re body)))

(defn- prose-non-code-lines [ext lines]
  (loop [i 0 fence nil rst-indent nil acc #{}]
    (if (>= i (count lines))
      acc
      (let [line (nth lines i)
            ln (inc i)]
        (cond
          (some? fence)
          (if (re-find (re-pattern (str "^\\s*" (Pattern/quote fence))) line)
            (recur (inc i) nil nil acc)
            (recur (inc i) fence nil acc))

          (re-find #"^\s*(```|~~~)" line)
          (recur (inc i) (second (re-find #"^\s*(```|~~~)" line)) nil acc)

          (some? rst-indent)
          (let [ind (count (re-find #"^\s*" line))]
            (if (or (str/blank? line) (> ind rst-indent))
              (recur (inc i) nil rst-indent acc)
              (recur (inc i) nil nil (if (re-find #"^\s*>" line) acc (conj acc ln)))))

          (and (= ext "rst") (re-find #"^\s*\.\.\s+code(?:-block)?::" line))
          (recur (inc i) nil (count (re-find #"^\s*" line)) acc)

          (re-find #"^\s*>" line)
          (recur (inc i) nil nil acc)

          :else
          (recur (inc i) nil nil (conj acc ln)))))))

(defn- extract-citations [root changed added report]
  (let [seen (atom #{})
        targets (atom [])
        add! (fn [url where]
               (let [clean (str/replace url #"[.,;:!?)'\"]+$" "")]
                 (when (and (not (empty? clean)) (not (contains? @seen clean)))
                   (swap! seen conj clean)
                   (swap! targets conj {:url clean :where where}))))
        scan-line! (fn [text where]
                     (doseq [m (re-seq #"https?://[^\s<>()\[\]\"']+" text)]
                       (add! m where))
                     (doseq [[_ doi] (re-seq #"(?i)\bdoi:\s*(10\.\d{4,9}/[^\s<>()\[\]\"']+)" text)]
                       (add! (str "https://doi.org/" doi) where))
                     (doseq [[_ arx] (re-seq #"(?i)\barXiv:\s*(\d{4}\.\d{4,5}(?:v\d+)?|[a-z-]+(?:\.[A-Z]{2})?/\d{7}(?:v\d+)?)" text)]
                       (add! (str "https://arxiv.org/abs/" arx) where)))]
    (doseq [[idx line] (map-indexed vector (text/split-lines-or-empty (strip-report-meta report)))]
      (scan-line! line (str "report:" (inc idx))))
    (doseq [rel changed
            :let [ext (some-> (fs/extension rel) str/lower-case)]
            :when (and (contains? #{"md" "txt" "rst" "tex"} ext)
                       (fs/regular-file? (fs/path root rel)))]
      (doseq [{:keys [line text]} (get added rel [])]
        (scan-line! text (str rel ":" line))))
    @targets))

(defn- network-available? []
  (try
    (if (fs/regular-file? "/proc/net/route")
      (> (count (remove str/blank? (text/split-lines-or-empty (slurp "/proc/net/route")))) 1)
      true)
    (catch Exception _ true)))

(defn- default-http-check [timeout-s url]
  (let [t-ms (long (* 1000.0 (min 10.0 (max 1.0 (double (or timeout-s 10.0))))))
        dur (Duration/ofMillis t-ms)
        client (-> (HttpClient/newBuilder)
                   (.followRedirects HttpClient$Redirect/NORMAL)
                   (.connectTimeout dur)
                   (.build))
        req (fn [method]
              (-> (HttpRequest/newBuilder (URI/create url))
                  (.timeout dur)
                  (.header "User-Agent" user-agent)
                  (.method method (HttpRequest$BodyPublishers/noBody))
                  (.build)))]
    (try
      (let [resp (.send client (req "HEAD") (HttpResponse$BodyHandlers/discarding))
            status (.statusCode resp)]
        (if (contains? #{404 405 501} status)
          {:status (.statusCode (.send client (req "GET") (HttpResponse$BodyHandlers/discarding)))}
          {:status status}))
      (catch UnknownHostException _ {:unknown-host true})
      (catch Exception e
        (if (instance? UnknownHostException (.getCause e))
          {:unknown-host true}
          {:error (ex-message e)})))))

(defn- last-nonblank-line [s]
  (first (remove str/blank? (reverse (text/split-lines-or-empty (or s ""))))))
