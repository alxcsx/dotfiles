(ns ai.agents.kit
  "Agent kits: skill sync, spawn resolution, diff base and deterministic stop checks."
  (:require [ai.agents.kit.checks :as checks]
            [ai.agents.kit.design :as design]
            [ai.agents.kit.map :as repo-map]
            [ai.agents.kit.mutate :as mutate]
            [ai.agents.kit.support :as support]
            [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io OutputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files OpenOption StandardCopyOption]
           [java.security DigestInputStream MessageDigest]
           [java.util HexFormat]))

(declare parse-skill-id file-stamp git-out parse-unified-diff binary-file?
         sync-repo! move-dir! check-cli list-kits sync-kits! usage
         accept-failed? relayed-result skill-index skill-name kit-skill-entries normalize-pair normalize-ids
         write-bounce! digest-string! digest-file! auto-kits tracked-under)

(def max-bounces 2)
(def check-seconds 180)
(def ^:private max-printed-problems 20)
(def ^:private max-bounce-count 1000000)
(def ^:private max-kit-ids 1000)
(def ^:private max-kit-id-length 500)
(def ^:private max-diffed-bytes (* 2 1024 1024))
(def ^:private ^HexFormat hex (HexFormat/of))

(defn kits-path [ctx]
  (str (fs/path (fs/parent (fs/absolutize (:bin-dir ctx))) "config" "kits.json")))

(defn kits-data [ctx]
  (state/parse-json! (fs/slurp (kits-path ctx))))

(defn skills-dir [env]
  (state/join-path (state/data-home env) "agent-kits"))

(defn own-skills-dir [ctx]
  (str (fs/path (fs/parent (fs/absolutize (:bin-dir ctx))) "skills")))

(defn parse-kit-names
  "Normalize a comma-separated string or collection of kit names to a deduplicated vector."
  [raw]
  (let [items (cond
                (nil? raw) []
                (string? raw) (str/split raw #",")
                (sequential? raw) (mapcat #(if (string? %) (str/split % #",") []) raw)
                :else [])]
    (vec (distinct (keep value/present (map str/trim items))))))

(defn resolve-kits
  "Choose kits with precedence flag > spec > role; die listing known kits on unknown names."
  [ctx flag-kits spec-kits role-kits]
  (let [chosen (or (not-empty (parse-kit-names flag-kits))
                   (not-empty (parse-kit-names spec-kits))
                   (not-empty (parse-kit-names role-kits))
                   [])]
    (when (seq chosen)
      (let [known (kits-data ctx)
            unknown (remove #(contains? known %) chosen)]
        (when (seq unknown)
          (spec/die (str "unknown kit " (str/join ", " (map #(str "'" % "'") unknown))
                         " (known: " (str/join ", " (sort (keys known))) ")")))))
    chosen))

(defn choose-kits
  "[kits chosen-by] for a launch. A flag or spec wins and \"none\" there means no kit;
  otherwise the role's kits plus those whose `auto` rule fits the files the task may write."
  [ctx {:keys [flag spec role files auto?]}]
  (let [[asked by] (some (fn [[raw by]] (when-let [names (not-empty (parse-kit-names raw))] [names by]))
                         [[flag "flag"] [spec "spec"]])]
    (cond
      (= ["none"] asked) [[] "off"]
      asked [(resolve-kits ctx asked nil nil) by]
      :else (let [role-kits (resolve-kits ctx nil nil role)
                  found (when (and auto? (seq files)) (remove (set role-kits) (auto-kits ctx files)))]
              [(into role-kits found)
               (cond (seq found) "auto" (seq role-kits) "role" :else "none")]))))

(defn skill-path
  "Resolve a skill id ('own/<name>' or 'owner/repo/path/in/repo') to its local directory."
  [ctx skill-id]
  (let [{:keys [kind name owner repo subpath]} (parse-skill-id skill-id)]
    (case kind
      :own (state/join-path (own-skills-dir ctx) name)
      :upstream (state/join-path (skills-dir (:env ctx)) owner repo subpath)
      (spec/die (str "invalid skill id '" skill-id "'")))))

(defn resolve-kit-bundle
  "Resolve skill paths, missing skills, briefs and check names for `kit-names`."
  [ctx kit-names]
  (let [data (kits-data ctx)
        skill-ids (vec (distinct (mapcat #(get-in data [% "skills"] []) kit-names)))
        check-names (vec (distinct (mapcat #(get-in data [% "checks"] []) kit-names)))
        briefs (vec (keep (fn [k]
                            (when-let [b (value/present (get-in data [k "brief"]))]
                              [k b]))
                          kit-names))
        resolved (mapv (fn [id]
                         (let [p (skill-path ctx id)]
                           {:id id :path p :exists? (fs/directory? p)}))
                       skill-ids)]
    {:kits (vec kit-names)
     :paths (vec (keep #(when (:exists? %) (:path %)) resolved))
     :skills (vec (for [{:keys [id path exists?]} resolved :when exists?] {:id id :path path}))
     :missing (vec (keep #(when-not (:exists? %) (:id %)) resolved))
     :briefs briefs
     :checks check-names
     :design? (boolean (some #(= "design" %) check-names))}))

(defn kit-version
  "12-hex hash of a kit's brief, check names, skill ids and the bytes of every file in its skill folders."
  [ctx kit-name]
  (let [cfg (let [c (get (kits-data ctx) kit-name)] (if (map? c) c {}))
        brief (get cfg "brief" "")
        checks (if (sequential? (get cfg "checks")) (vec (get cfg "checks")) [])
        skills (if (sequential? (get cfg "skills")) (vec (get cfg "skills")) [])
        digest (MessageDigest/getInstance "SHA-256")]
    (digest-string! digest "brief" brief)
    (doseq [c checks] (digest-string! digest "check" c))
    (doseq [id skills] (digest-string! digest "skill" id))
    (doseq [[kind rel file] (kit-skill-entries ctx skills)]
      (if (= kind :file)
        (do (digest-string! digest "file" rel)
            (digest-file! digest file))
        (digest-string! digest (name kind) rel)))
    (subs (.formatHex hex (.digest digest)) 0 12)))

(defn kit-versions
  "Map of kit name to its 12-hex version hash."
  [ctx kit-names]
  (into {} (map (fn [k] [k (kit-version ctx k)])) kit-names))

(defn task-additions
  "Briefs and skill paths appended to the child's task text."
  [agent {:keys [briefs paths]}]
  (cond-> ""
    (seq briefs)
    (str "\n\n" (str/join "\n\n" (map (fn [[k brief]] (str "Kit (" k "):\n" brief)) briefs)))

    (and (not= agent "omp") (seq paths))
    (str "\n\nKit skills (read SKILL.md in each):\n"
         (str/join "\n" (map #(str "- " % "/SKILL.md") paths)))))

(defn skill-sizes
  "{skill id characters of its SKILL.md} for the synced skills of `kit-names`."
  [ctx kit-names]
  (into (state/omap)
        (for [{:keys [id path]} (:skills (resolve-kit-bundle ctx kit-names))
              :let [file (fs/path path "SKILL.md")]
              :when (fs/regular-file? file)]
          [id (count (slurp (str file) :encoding "UTF-8"))])))

(defn launch-additions
  "Everything a kit adds to a launch: task text, agent argv items and env.
  Creates the shared design log directory for kits with the design check."
  [ctx agent kit-bundle]
  (when (:design? kit-bundle)
    (fs/create-dirs (design/directory (:env ctx))))
  {:task (task-additions agent kit-bundle)
   :argv (when (= agent "omp")
           (mapv #(str "--skill=" %) (:paths kit-bundle)))
   :env (when (seq (:kits kit-bundle))
          (cond-> {"ASK_KIT" (str/join "," (:kits kit-bundle))}
            ;; What each agent's reads are matched against (work.skills).
            (seq (:skills kit-bundle))
            (assoc "ASK_KIT_SKILLS" (state/json-string (skill-index (:skills kit-bundle))))))})

(defn capture-diff-base
  "Snapshot the repo base commit (`git stash create`, else HEAD), untracked file digests
  and the git directories, so later reads need not trust the worktree's `.git`."
  [ctx root]
  (let [root (state/resolve-path* root)
        stash (git-out ctx root "stash" "create")
        commit (or (value/present stash)
                   (value/present (git-out ctx root "rev-parse" "--verify" "HEAD")))]
    (when (some? commit)
      (let [raw (spec/run-bytes ctx ["git" "-C" root "ls-files" "--others" "--exclude-standard" "-z"])
            untracked (if (zero? (:exit raw))
                        (reduce (fn [m rel]
                                  (if (empty? rel)
                                    m
                                    (let [p (fs/path root rel)]
                                      (if (fs/regular-file? p)
                                        (assoc m rel (file-stamp p))
                                        m))))
                                (state/omap)
                                (str/split (String. ^bytes (:out raw) StandardCharsets/UTF_8) #"\x00"))
                        (state/omap))]
        (state/omap "commit" commit
                    "untracked" untracked
                    "git_dir" (git-out ctx root "rev-parse" "--absolute-git-dir")
                    "git_common_dir" (git-out ctx root "rev-parse" "--path-format=absolute" "--git-common-dir"))))))

(defn load-diff-base
  "Read the recorded diff base from launch-path for ASK_RUN_ID, or nil without a run id."
  [ctx]
  (support/load-diff-base ctx))

(defn diff-changes
  "Compute {:changed [...] :added {rel [{:line n :text s}...]}} relative to diff-base (or HEAD)."
  [ctx root diff-base]
  (let [root (state/resolve-path* root)
        base-commit (or (value/present (get diff-base "commit")) "HEAD")
        base-untracked (if (map? (get diff-base "untracked")) (get diff-base "untracked") {})
        diff-res (spec/run ctx ["git" "-c" "core.quotePath=false" "-C" root "diff" "--unified=0" "--no-renames"
                                "--no-ext-diff" "--no-textconv" "--ignore-submodules=all" base-commit]
                           {:dir root})
        parsed (if (zero? (:exit diff-res)) (parse-unified-diff (:out diff-res)) {:changed [] :added {}})
        ;; Drop files that were already untracked with the same bytes before spawn (e.g. only git-added).
        unchanged-untracked? (fn [rel]
                               (when-let [old-dig (get base-untracked rel)]
                                 (let [p (fs/path root rel)]
                                   (and (fs/regular-file? p) (not (fs/sym-link? p)) (= old-dig (file-stamp p))))))
        tracked-changed (remove unchanged-untracked? (:changed parsed))
        tracked-added (into {} (remove (fn [[k _]] (unchanged-untracked? k)) (:added parsed)))
        raw-untracked (spec/run-bytes ctx ["git" "-C" root "ls-files" "--others" "--exclude-standard" "-z"])
        untracked-files (if (zero? (:exit raw-untracked))
                          (remove empty? (str/split (String. ^bytes (:out raw-untracked) StandardCharsets/UTF_8) #"\x00"))
                          [])
        [u-changed u-added]
        (reduce (fn [[ch ad] rel]
                  (let [p (fs/path root rel)]
                    ;; A link could point at anything on this machine.
                    (if (or (fs/sym-link? p) (not (fs/regular-file? p)))
                      [ch ad]
                      (let [dig (file-stamp p)]
                        (if (= dig (get base-untracked rel))
                          [ch ad]
                          [(conj ch rel)
                           (if (or (> (fs/size p) max-diffed-bytes) (binary-file? p))
                             ad
                             (assoc ad rel
                                    (vec (map-indexed (fn [i line] {:line (inc i) :text line})
                                                      (text/split-lines-or-empty (slurp (str p) :encoding "UTF-8"))))))])))))
                [[] {}]
                untracked-files)]
    {:changed (vec (sort (distinct (concat tracked-changed u-changed))))
     :added (merge tracked-added u-added)}))

(defn bounce-path [env run-id]
  (let [tmp (or (value/present (get env "TMPDIR")) "/tmp")
        safe (str/replace (or (value/present run-id) "default") #"[^A-Za-z0-9._-]+" "_")]
    (state/join-path tmp (str "agent-kit-bounces-" safe))))

(defn bounce-state
  "The run's bounce state {:count n :first [passed total] :bounced [ids] :first-tokens {kind n}}.
  Reads an old plain-number file and tolerates a broken one."
  [env run-id]
  (let [p (bounce-path env run-id)]
    (if (fs/regular-file? p)
      (let [raw (try (str/trim (slurp p)) (catch Exception _ ""))
            plain (parse-long raw)]
        (if plain
          {:count (max 0 plain) :first nil :bounced []}
          (let [data (state/parse-json raw)
                data (if (map? data) data {})
                count (get data "count")
                first-tokens (usage/normalize (get data "first_tokens"))]
            (cond-> {:count (if (and (integer? count) (<= 0 count max-bounce-count)) count 0)
                     :first (normalize-pair (get data "first"))
                     :bounced (normalize-ids (get data "bounced"))}
              first-tokens (assoc :first-tokens first-tokens)))))
      {:count 0 :first nil :bounced []})))

(defn bounce-count [env run-id]
  (:count (bounce-state env run-id)))

(defn increment-bounce! [env run-id]
  (let [state (bounce-state env run-id)
        next-n (inc (:count state))]
    (write-bounce! env run-id (assoc state :count next-n))
    next-n))

(defn- proof-accept [env]
  (let [parsed (state/parse-json (get env "ASK_ACCEPT"))]
    (when (sequential? parsed)
      (vec parsed))))

(defn evaluate-report
  "Run checks for `kit-names` against the current project diff and report text."
  [ctx kit-names report-text]
  (let [kits (resolve-kits ctx kit-names nil nil)
        {:keys [checks]} (resolve-kit-bundle ctx kits)
        root (or (value/present (get-in ctx [:env "ASK_WORKSPACE"])) (spec/project-root ctx))
        diff-base (load-diff-base ctx)
        {:keys [changed added]} (diff-changes ctx root diff-base)
        accept (proof-accept (:env ctx))
        run-ctx (cond-> ctx
                  (seq accept) (assoc :proof-accept accept))
        result (checks/run-checks run-ctx checks {:root root :changed changed :added added :report report-text})]
    (assoc result :kits kits)))

(defn format-problems
  "Format open problems for stderr/stdout bounce output (at most 20, then a count)."
  [problems]
  (let [n (count problems)
        shown (take max-printed-problems problems)
        lines (mapv (fn [{:keys [id where message]}]
                      (str "- [" id "] " where ": " message))
                    shown)
        lines (cond-> (into [(str "Kit check failed; fix these problems. A child may justify one with `WAIVE <id> <reason>` "
                                  "in its report; in a reply to the user, say plainly what was not verified:")]
                            lines)
                (> n max-printed-problems)
                (conj (str "... and " (- n max-printed-problems) " more (" n " total)")))]
    (str/join "\n" lines)))

(defn format-kit-line
  "Format the summary header line `KIT <kits> <passed>/<total> (...)`."
  [{:keys [kits passed total open waived not-run]}]
  (let [parts (cond-> []
                (seq open)
                (conj (str "open: " (str/join ", " (map :id open))))
                (seq waived)
                (conj (str "waived: " (str/join ", " (map #(str (:id %) " " (:reason %)) waived))))
                (seq not-run)
                (conj (str "not run: " (str/join ", " (map #(str (:check %) " " (:why %)) not-run)))))]
    (str "KIT " (str/join "," kits) " " passed "/" total
         (when (seq parts) (str " (" (str/join "; " parts) ")")))))

(defn gate-report!
  "Decide what happens to a child's report: {:bounce text} sends it back to work,
  {:kit-line :kit-checks :kit-bounces :kit-result} goes out with the report, nil without a kit.
  When accept[] fails, checks still run and the result is reported without bouncing.
  A crash here is reported as not run: the report itself must never be lost."
  [ctx run-id report-text acceptance]
  (let [env (:env ctx)
        kit-names (value/present (get env "ASK_KIT"))]
    (cond
      (= "1" (get env "ASK_KIT_DONE")) (relayed-result env)
      (nil? kit-names) nil
      :else
      (try
        (let [{:keys [open passed total waived not-run] :as summary} (evaluate-report ctx kit-names report-text)
              {:keys [count first bounced first-tokens]} (bounce-state env run-id)
              first (or first [passed total])
              ;; Only the first stop has them: a later total includes the rework.
              first-tokens (if (zero? count) (usage/from-env env) first-tokens)
              open-ids (mapv :id open)
              accept-failed (accept-failed? acceptance)
              bounce? (and (seq open) (< count max-bounces) (not accept-failed))
              bounced (if bounce?
                        (vec (distinct (concat bounced open-ids)))
                        bounced)
              kit-result (cond-> {:first first
                                  :bounced bounced
                                  :waived (mapv :id waived)
                                  :open open-ids
                                  :not_run (mapv :check not-run)}
                           first-tokens (assoc :first_tokens first-tokens))]
          (if bounce?
            (do (write-bounce! env run-id {:count (inc count) :first first :bounced bounced :first-tokens first-tokens})
                {:bounce (format-problems open)})
            {:kit-line (format-kit-line summary)
             :kit-checks [passed total]
             :kit-bounces count
             :kit-result kit-result}))
        (catch Exception e
          {:kit-line (str "KIT " kit-names " not run: "
                          (str/replace (or (::spec/message (ex-data e)) (ex-message e) (str (class e))) #"\s+" " "))})))))

(defn insert-line
  "Put the KIT line, if any, after the report's CHECKS and SCOPE header lines."
  [report kit-line]
  (if (nil? kit-line)
    report
    (let [[headers body] (split-with #(re-find #"^(?:CHECKS |SCOPE|SIBLING )" %) (text/split-lines-or-empty report))]
      (str/join "\n" (concat headers [kit-line] body)))))

(defn finalize-report
  "Decide whether the report bounces; otherwise return the report text with the KIT
  line inserted (and the counters that go into the journal)."
  [ctx run-id report-text acceptance body]
  (let [res (gate-report! ctx run-id report-text acceptance)]
    (if (:bounce res)
      res
      (assoc res :text (insert-line body (:kit-line res))))))

(defn list-kits [ctx]
  (let [data (kits-data ctx)]
    (doseq [k (sort (keys data))]
      (let [{:strs [skills checks]} (get data k)
            missing (count (remove #(fs/directory? (skill-path ctx %)) skills))]
        (println (format "%-10s skills=%-2d checks=[%s]%s"
                         k
                         (count skills)
                         (str/join ", " checks)
                         (if (pos? missing) (str " (" missing " not synced)") "")))))
    0))

(defn sync-kits!
  "Sparse shallow clone only the chosen upstream folders into <data home>/agent-kits.
  Keeps the previous copy intact when a fetch fails."
  [ctx]
  (let [data (kits-data ctx)
        upstream (distinct (for [cfg (vals data)
                                 id (get cfg "skills")
                                 :let [parsed (parse-skill-id id)]
                                 :when (= :upstream (:kind parsed))]
                             parsed))
        by-repo (group-by (juxt :owner :repo) upstream)
        base-dir (skills-dir (:env ctx))
        failures (atom 0)]
    (fs/create-dirs base-dir)
    (doseq [[[owner repo] items] (sort-by first by-repo)]
      (let [paths (vec (distinct (map :subpath items)))
            dest (state/join-path base-dir owner repo)]
        (when-not (sync-repo! ctx owner repo paths dest)
          (swap! failures inc))))
    (if (zero? @failures) 0 1)))

(defn check-cli [ctx args]
  (let [raw (if (seq args) args (get-in ctx [:env "ASK_KIT"]))
        kits (resolve-kits ctx raw nil nil)]
    (if (empty? kits)
      (do (println "no kits specified (pass kit names or set ASK_KIT)") 0)
      (let [summary (evaluate-report ctx kits "")]
        (when (seq (:open summary))
          (println (format-problems (:open summary))))
        (println (format-kit-line summary))
        (if (seq (:open summary)) 1 0)))))

(defn run-cli [argv ctx]
  (let [[cmd & rest-args] argv]
    (case cmd
      "list" (list-kits ctx)
      "sync" (sync-kits! ctx)
      "check" (check-cli ctx rest-args)
      "map" (repo-map/run-cli ctx (spec/project-root ctx) rest-args)
      "mutate" (mutate/run-cli ctx rest-args)
      "design" (design/run-cli ctx (spec/project-root ctx) rest-args)
      ("-h" "--help" nil) (do (println usage) 0)
      (spec/die (str "unknown command '" cmd "'\n" usage) 2))))

(defn -main [& argv]
  (let [env (into {} (System/getenv))
        ctx {:env env
             :bin-dir (or (not-empty (get env "AGENT_BB_BIN_DIR")) (state/tool-bin-dir))
             :cwd (System/getProperty "user.dir")
             :now-fn (fn [] (proc/now-seconds))
             :mono-fn (fn [] (/ (double (System/nanoTime)) 1e9))
             :which-fn (fn [cmd] (proc/which-in env cmd))
             :kit-check-seconds check-seconds}]
    (try
      (let [code (run-cli (vec argv) ctx)]
        (flush)
        (when-not (zero? code) (System/exit code)))
      (catch clojure.lang.ExceptionInfo e
        (if-let [code (::spec/exit (ex-data e))]
          (do (binding [*out* *err*]
                (println (str "agent-kit: " (::spec/message (ex-data e))))
                (flush))
              (System/exit code))
          (throw e))))))

;; ---------------------------------------------------------------------------
;; Helpers

(def ^:private usage
  (str "Manage and check agent kits.\n\n"
       "  agent-kit list            list kits, skills and checks from ai/agents/config/kits.json\n"
       "  agent-kit sync            sparse shallow clone upstream skills into <data home>/agent-kits\n"
       "  agent-kit check [kit...]  run kit checks against current changes (uses ASK_KIT if omitted)\n"
       (repo-map/usage) "\n"
       (mutate/usage) "\n"
       (design/usage)))

(defn- auto-kits
  "Kits whose `auto` rule fits `files` (spec paths). `when`: any = one file, also inside listed
  directories; named = one file listed itself; all = every listed path."
  [ctx files]
  (let [inside (delay (mapcat #(tracked-under ctx %) (remove fs/extension files)))]
    (vec (for [[kit {:strs [auto]}] (kits-data ctx)
               :when auto
               :let [fits? #(re-find (re-pattern (get auto "files")) %)]
               :when (case (get auto "when")
                       "any" (or (some fits? files) (some fits? @inside))
                       "named" (some fits? files)
                       "all" (every? fits? files))]
           kit))))

(defn- tracked-under
  "Tracked files under a directory or glob of the project."
  [ctx path]
  (let [root (spec/project-root ctx)
        pathspec (if (re-find #"[*?\[]" path) (str ":(glob)" path) path)]
    (str/split-lines (or (git-out ctx root "ls-files" "--" pathspec) ""))))

(defn- accept-failed? [{:strs [passed total]}]
  (and (integer? passed) (integer? total) (< passed total)))

(defn- relayed-result
  "The checks already ran inside the sandbox; the relay passes their results."
  [env]
  {:kit-checks (state/parse-json (get env "ASK_KIT_CHECKS"))
   :kit-bounces (some-> (value/present (get env "ASK_KIT_BOUNCES")) parse-long)
   :kit-result (state/parse-json (get env "ASK_KIT_RESULT"))})

(defn- normalize-pair [v]
  (when (and (sequential? v) (= 2 (count v))
             (every? #(and (integer? %) (<= 0 % max-bounce-count)) v))
    (vec v)))

(defn- normalize-ids [v]
  (if (sequential? v)
    (->> v
         (take max-kit-ids)
         (keep (fn [s]
                 (when (string? s)
                   (if (> (count s) max-kit-id-length)
                     (subs s 0 max-kit-id-length)
                     s))))
         (vec))
    []))

(defn- write-bounce! [env run-id {:keys [count first bounced first-tokens]}]
  (let [p (bounce-path env run-id)]
    (fs/create-dirs (fs/parent p))
    (spit p (state/json-string (cond-> (state/omap "count" count
                                                   "first" (when first (vec first))
                                                   "bounced" (vec bounced))
                                 first-tokens (assoc "first_tokens" first-tokens))))))

(defn- digest-string! [^MessageDigest digest tag s]
  (.update digest (byte-array [0]))
  (.update digest (.getBytes (str tag) StandardCharsets/UTF_8))
  (.update digest (byte-array [0]))
  (.update digest (.getBytes (str s) StandardCharsets/UTF_8)))

(defn- digest-file! [^MessageDigest digest path]
  (with-open [in (DigestInputStream. (Files/newInputStream (fs/path path) (into-array OpenOption [])) digest)]
    (.transferTo in (OutputStream/nullOutputStream))))

(defn- kit-skill-entries [ctx skills]
  (->> (for [id skills
             :let [p (try (skill-path ctx id) (catch Exception _ nil))]]
         (if-not (and p (fs/directory? p))
           [[:missing id id]]
           (let [files (->> (file-seq (java.io.File. (str p)))
                            (filter fs/regular-file?)
                            (map (fn [f] [(str id "/" (fs/relativize p f)) f]))
                            (sort-by first))]
             (if (seq files)
               (map (fn [[rel f]] [:file rel f]) files)
               [[:empty id id]]))))
       (apply concat)
       (sort-by (fn [[_ rel _]] rel))))

(defn- parse-skill-id [skill-id]
  (let [parts (str/split (str skill-id) #"/" 3)]
    (cond
      (and (= "own" (first parts)) (= 2 (count parts)) (value/present (second parts)))
      {:kind :own :name (second parts)}

      (and (= 3 (count parts)) (every? value/present parts))
      {:kind :upstream :owner (nth parts 0) :repo (nth parts 1) :subpath (nth parts 2)}

      :else {:kind :invalid})))

(defn- skill-name
  "The `name:` of a skill's SKILL.md, else its folder's name."
  [path]
  (let [file (fs/path path "SKILL.md")]
    (or (when (fs/regular-file? file)
          (some-> (re-find #"(?m)^name:[ \t]*[\"']?([^\"'\r\n]+)" (slurp (str file) :encoding "UTF-8"))
                  second
                  str/trim
                  value/present))
        (str (fs/file-name path)))))

(defn- skill-index [skills]
  (into (state/omap)
        (for [{:keys [id path]} skills]
          [id (state/omap "dir" (str path) "name" (skill-name path))])))

(defn- repo-url [ctx owner repo]
  (if-let [f (:repo-url-fn ctx)]
    (f owner repo)
    (str "https://github.com/" owner "/" repo ".git")))

(defn- sync-repo! [ctx owner repo paths dest]
  (let [parent (fs/parent dest)
        _ (fs/create-dirs parent)
        tmp (str (fs/create-temp-dir {:dir (str parent) :prefix (str ".sync-" repo "-")}))
        url (repo-url ctx owner repo)
        git! (fn [args] (spec/run ctx (into ["git"] args) {:dir (str parent)}))]
    (try
      (let [cloned (git! ["clone" "--depth=1" "--filter=blob:none" "--sparse" "--no-checkout" url tmp])
            sparse (when (zero? (:exit cloned))
                     (git! (into ["-C" tmp "sparse-checkout" "set" "--cone"] paths)))
            checked (when (and sparse (zero? (:exit sparse)))
                      (git! ["-C" tmp "checkout"]))]
        (if (and checked (zero? (:exit checked)))
          (let [backup (when (fs/exists? dest)
                         (str (fs/path parent (str ".old-" repo "-" (System/nanoTime)))))]
            (try
              (when backup (move-dir! dest backup))
              (move-dir! tmp dest)
              (when backup (fs/delete-tree backup))
              (println (str "synced " owner "/" repo " (" (count paths) " skills)"))
              true
              (catch Exception e
                (when (and backup (fs/exists? backup) (not (fs/exists? dest)))
                  (try (move-dir! backup dest) (catch Exception _ nil)))
                (binding [*out* *err*]
                  (println (str "agent-kit: failed replacing " owner "/" repo ": " (ex-message e))))
                false)))
          (let [err (or (not-empty (str/trim (or (:err checked) (:err sparse) (:err cloned) ""))) "git failed")]
            (binding [*out* *err*]
              (println (str "agent-kit: sync failed for " owner "/" repo " (keeping old copy): " err)))
            false)))
      (finally
        (when (fs/exists? tmp)
          (try (fs/delete-tree tmp) (catch Exception _ nil)))))))

(defn- move-dir! [from to]
  (Files/move (fs/path from) (fs/path to)
              (into-array java.nio.file.CopyOption [StandardCopyOption/REPLACE_EXISTING])))

(defn- git-out [ctx root & args]
  (let [res (spec/run ctx (into ["git" "-C" (str root)] args) {:dir root})]
    (when (zero? (:exit res))
      (text/trim-whitespace (:out res)))))

(defn- file-digest [path]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [in (DigestInputStream. (Files/newInputStream (fs/path path) (into-array OpenOption [])) digest)]
      (.transferTo in (OutputStream/nullOutputStream)))
    (.formatHex hex (.digest digest))))

(defn- file-stamp
  "What tells two versions of a file apart: its digest, or size and time when it is huge."
  [path]
  (let [size (fs/size path)]
    (if (> size max-diffed-bytes)
      (str size ":" (fs/file-time->millis (fs/last-modified-time path)))
      (file-digest path))))

(defn- binary-file? [path]
  (try
    (with-open [in (Files/newInputStream (fs/path path) (into-array OpenOption []))]
      (let [buf (byte-array 8192)
            n (.read in buf)]
        (if (pos? n)
          (boolean (some #(zero? (aget buf %)) (range n)))
          false)))
    (catch Exception _ true)))

(defn- diff-path
  "The path of a `--- a/` or `+++ b/` line; git ends one that has a space with a tab."
  [line]
  (str/replace (subs line 6) #"\t$" ""))

(defn- parse-unified-diff [text]
  (loop [lines (text/split-lines-or-empty text)
         prev-a nil
         cur-file nil
         cur-line 0
         changed []
         added {}]
    (if (empty? lines)
      {:changed (vec (distinct changed)) :added added}
      (let [line (first lines)
            more (rest lines)]
        (cond
          (str/starts-with? line "--- a/")
          (recur more (diff-path line) cur-file cur-line changed added)

          (str/starts-with? line "+++ b/")
          (let [rel (diff-path line)]
            (recur more nil rel 0 (conj changed rel) added))

          (str/starts-with? line "+++ /dev/null")
          (recur more nil nil 0 (if prev-a (conj changed prev-a) changed) added)

          (str/starts-with? line "@@ ")
          (let [[_ start-s] (re-find #"\+(\d+)(?:,\d+)?" line)]
            (recur more prev-a cur-file (if start-s (parse-long start-s) 0) changed added))

          (and (some? cur-file) (str/starts-with? line "+") (not (str/starts-with? line "+++")))
          (recur more prev-a cur-file (inc cur-line) changed
                 (update added cur-file (fnil conj []) {:line cur-line :text (subs line 1)}))

          (and (some? cur-file) (str/starts-with? line " "))
          (recur more prev-a cur-file (inc cur-line) changed added)

          :else
          (recur more prev-a cur-file cur-line changed added))))))
