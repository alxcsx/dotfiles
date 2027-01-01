(ns ai.agents.ext
  "List and toggle skills, extensions, plugins and MCP servers."
  (:require [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [flatland.ordered.map :as ordered])
  (:import [java.nio.charset StandardCharsets]
           [java.util.regex Matcher Pattern]))

(declare paths omp-items claude-items agy-items toggle overlay die)

(def ^:private locked #{"omp:extension-module:agent-gate" "omp:extension-module:herdr-omp-agent-state"})

(def ^:private doc-text
  (str "List and toggle skills, extensions, plugins and MCP servers of every harness.\n"
       "\n"
       "  agent-ext list [--json]\n"
       "  agent-ext enable|disable <harness:kind:name>     for people; agent-gate denies agents\n"
       "  agent-ext overlay <kind:name>...                 omp config overlay with more disabled\n"
       "\n"
       "Toggles apply to new sessions. They are written to this repository where the\n"
       "installer would otherwise undo them. Safety hooks are listed but locked.\n"
       "~tok estimates what the names and descriptions add to a session's context."))

(def ^:private value-text state/value-text)

(def ^:private disabled-write-re
  (Pattern/compile
   (str "^disabledExtensions:[ \\t]*(?:\\[[^\\r\\n]*?\\])?[ \\t]*(#[^\\r\\n]*)?(?:\\r?\\n|\\z)"
        "(?:[ \\t]*-[ \\t]+[^\\r\\n]*(?:\\r?\\n|\\z))*")
   Pattern/MULTILINE))

(defn collect [env]
  (let [p (paths env)]
    (vec (concat (omp-items p) (claude-items p) (agy-items)))))

(defn -main [& argv]
  (let [env (into {} (System/getenv))
        p (paths env)
        argv (vec argv)]
    (cond
      (= argv ["list" "--json"])
      (println (state/json-string (collect env)))

      (= argv ["list"])
      (doseq [i (collect env)]
        (let [state-str (if (true? (get i "locked"))
                          "locked"
                          (if (true? (get i "enabled")) "on" "off"))
              cost (if (pos? (get i "tokens")) (str "~" (get i "tokens") " tok") "")
              detail (text/slice-code-points (value-text (get i "detail")) 0 60)]
          (println (format "%-7s %-55s %-10s %s" state-str (get i "id") cost detail))))

      (and (= (count argv) 2) (contains? #{"enable" "disable"} (first argv)))
      (toggle env p (second argv) (= (first argv) "enable"))

      (and (pos? (count argv)) (= (first argv) "overlay") (> (count argv) 1))
      (let [extra (vec (rest argv))]
        (when (some #(contains? locked (str "omp:" %)) extra)
          (die "a locked item cannot be switched off"))
        (println (overlay p extra)))

      :else
      (binding [*out* *err*] (println (str/trim doc-text)) (flush) (System/exit 1)))))

(defn- die [msg]
  (binding [*out* *err*] (println (str "agent-ext: " msg)) (flush))
  (System/exit 1))

(defn- load-json [text fallback] (state/parse-json text fallback))

(defn- source-order
  "Re-key parsed JSON maps in the order their keys appear in text (parsed
  hash maps lose it), so rewriting tracked settings files keeps stable diffs."
  [^String text data]
  (walk/postwalk
   (fn [x]
     (if (map? x)
       (into (ordered/ordered-map)
             (sort-by (fn [[k _]] (.indexOf text (state/json-string (str k)))) x))
       x))
   data))

(defn- read-text [path]
  (try
    (String. (fs/read-all-bytes (str path)) StandardCharsets/UTF_8)
    (catch Exception _ "")))

(defn- write-text! [path ^String s]
  (fs/write-bytes (str path) (.getBytes s StandardCharsets/UTF_8)))

(defn- repo-dir [env]
  (or (value/present (get env "AGENT_EXT_REPO")) (str (state/module-dir))))

(defn- paths [env]
  (let [home (or (value/present (get env "HOME")) (System/getProperty "user.home"))
        config (or (value/present (get env "XDG_CONFIG_HOME")) (str (fs/path home ".config")))
        st (or (value/present (get env "XDG_STATE_HOME")) (str (fs/path home ".local" "state")))
        repo (repo-dir env)
        omp-home (or (value/present (get env "OMP_AGENT_DIR")) (str (fs/path home ".omp" "agent")))
        claude (or (value/present (get env "CLAUDE_CONFIG_DIR")) (str (fs/path config "claude")))]
    {:home home
     :config config
     :state st
     :repo repo
     :omp-home omp-home
     :claude claude
     :omp-config (str (fs/path repo "omp" "config.yml"))}))

(defn- file-stem [^String name]
  (str (fs/strip-ext name)))

(defn- parse-yaml [text]
  (try
    (yaml/parse-string text :keywords false :allow-duplicate-keys false)
    (catch Exception _ nil)))

(defn- skill-meta [path]
  (let [front (second (re-find #"(?s)\A---\r?\n(.*?)\r?\n---(?=\r?\n|\z)" (read-text path)))
        meta (when front (parse-yaml front))
        name (if-some [name (get meta "name")]
               (value-text name)
               (if-let [parent (fs/parent path)] (str (fs/file-name parent)) ""))
        description (str/join " " (text/split-words (value-text (get meta "description"))))]
    [name description]))

(defn- skill-files [folder]
  (let [folder (fs/path (str folder))]
    (if (fs/directory? folder)
      ;; Follow a linked root, but not directory links found beneath it.
      (let [root (fs/real-path folder)
            matches (remove fs/directory? (fs/glob root "{SKILL.md,**/SKILL.md}" {:hidden true :follow-links false}))]
        (sort-by str (if (= root folder)
                       matches
                       (map #(fs/path folder (fs/relativize root %)) matches))))
      [])))

(defn- skill-tokens [folder]
  (if-not (value/present folder)
    0
    (let [total (reduce (fn [acc p]
                          (let [[name desc] (skill-meta p)]
                            (+ acc (text/code-point-count (str name " " desc)))))
                        0
                        (skill-files folder))]
      (quot total 4))))

(defn- omp-disabled [text]
  (let [entries (get (parse-yaml text) "disabledExtensions")]
    (if (sequential? entries) (filterv string? entries) [])))

(defn- disabled-entry-text [entry]
  (if (re-matches #"[\w-]+:[\w.:/@+~-]+" entry)
    entry
    (state/json-string entry)))

(defn- write-omp-disabled! [omp-config entries]
  (let [text (read-text omp-config)
        nl (if (str/includes? text "\r\n") "\r\n" "\n")
        m (re-matcher disabled-write-re text)
        found? (.find m)
        comment (when found? (.group m 1))
        block (str "disabledExtensions:" (when (empty? entries) " []")
                   (when comment (str " " comment)) nl
                   (apply str (map #(str "  - " (disabled-entry-text %) nl) entries)))
        new (if found?
              (.replaceFirst m (Matcher/quoteReplacement block))
              (str (str/replace text #"(?:\r?\n)+\z" "") nl block))
        original (or (parse-yaml text) {})]
    ;; Refuse a splice that would change unrelated settings or leave old list entries behind.
    (when-not (= (assoc original "disabledExtensions" entries) (parse-yaml new))
      (die (str "cannot safely update disabledExtensions in " omp-config)))
    (write-text! omp-config new)))

(defn- make-item
  ([harness kind name enabled detail tokens]
   (make-item harness kind name enabled detail tokens nil))
  ([harness kind name enabled detail tokens force-locked]
   (let [ident (str harness ":" kind ":" name)]
     (array-map "id" ident
                "harness" harness
                "kind" kind
                "name" name
                "enabled" enabled
                "locked" (or force-locked (= kind "hook") (contains? locked ident))
                "detail" detail
                "tokens" tokens))))

(defn- run-cmd [argv]
  (try
    (let [res (proc/run-capture {:cmd (vec argv) :in :closed} 60000)]
      {:exit (:exit res) :out (:out res) :err (:err res)})
    (catch Exception e
      (if (= :timeout (:type (ex-data e)))
        {:exit 1 :out "" :err "Command timed out after 60 seconds"}
        (let [cmd (first argv)
              err (if (and (not (str/includes? cmd "/")) (nil? (fs/which cmd)))
                    (str "[Errno 2] No such file or directory: '" cmd "'")
                    (.getMessage e))]
          {:exit 1 :out "" :err err})))))

(defn- join-mcp [v]
  (cond
    (map? v) (str/join ", " (map value-text (keys v)))
    (sequential? v) (str/join ", " (map value-text v))
    (string? v) (str/join ", " (map str v))
    :else ""))

(defn- omp-items [p]
  (let [off (set (omp-disabled (read-text (:omp-config p))))
        ext-dir (str (fs/path (:omp-home p) "extensions"))
        extensions (if (fs/directory? ext-dir)
                     (->> (fs/list-dir ext-dir)
                          (filter #(str/ends-with? (str (fs/file-name %)) ".ts"))
                          (sort-by str))
                     [])
        found (vec (for [path extensions
                         :let [name (file-stem (str (fs/file-name path)))]]
                     (make-item "omp" "extension-module" name
                                (not (contains? off (str "extension-module:" name))) "" 0)))
        mcp-data (load-json (read-text (fs/path (:repo p) "mcp.json")) (array-map))
        servers (get mcp-data "mcpServers" (array-map))
        found (into found
                    (for [[name server] servers
                          :when (map? server)
                          :let [detail (or (value/present (get server "command")) (get server "url" ""))]]
                      (make-item "omp" "mcp" name (not (contains? off (str "mcp:" name))) detail 0)))
        cwd (str (fs/cwd))
        roots [(str (fs/path (:omp-home p) "skills"))
               (str (fs/path (:home p) ".agents" "skills"))
               (str (fs/path cwd ".omp" "skills"))
               (str (fs/path cwd ".agents" "skills"))]
        seen (atom #{})
        skill-items (vec
                     (for [root roots
                           path (skill-files root)
                           :let [[name description] (skill-meta path)]
                           :when (not (contains? @seen name))
                           :let [_ (swap! seen conj name)]]
                       (make-item "omp" "skill" name
                                  (not (contains? off (str "skill:" name)))
                                  (text/slice-code-points description 0 200)
                                  (quot (text/code-point-count (str name " " description)) 4))))
        plugins (load-json (:out (run-cmd ["omp" "plugin" "list" "--json"])) (array-map))
        all-plugins (concat (get plugins "npm" []) (get plugins "marketplace" []))
        plugin-items (vec
                      (for [plugin all-plugins
                            :let [nm (or (value/present (get plugin "name")) (value/present (get plugin "id")))]
                            :when nm]
                        (make-item "omp" "plugin" nm
                                   (true? (get plugin "enabled" true))
                                   (get plugin "version" "") 0)))]
    (-> (vec (concat found skill-items plugin-items))
        (conj (make-item "omp" "hook" "agent-gate" true "permission policy" 0)))))

(defn- claude-items [p]
  (let [plugins (load-json (:out (run-cmd ["claude" "plugin" "list" "--json"])) [])
        found (vec
               (for [plugin plugins
                     :let [path (get plugin "installPath" "")
                           scope (if (contains? plugin "scope") (value-text (get plugin "scope")) "")
                           joined (join-mcp (get plugin "mcpServers"))
                           detail (str scope " · MCP: " (if (empty? joined) "none" joined))]]
                 (make-item "claude" "plugin" (get plugin "id")
                            (true? (get plugin "enabled"))
                            detail
                            (skill-tokens path))))
        skills-dir (str (fs/path (:claude p) "skills"))
        skill-paths (if (fs/directory? skills-dir)
                      (->> (fs/list-dir skills-dir)
                           (filter #(fs/directory? %))
                           (keep (fn [d]
                                   (let [cand (fs/path d "SKILL.md")]
                                     (when (fs/exists? cand) (str cand)))))
                           (sort))
                      [])
        found (into found
                    (for [path skill-paths
                          :let [[name description] (skill-meta path)]]
                      (make-item "claude" "skill" name true
                                 (text/slice-code-points description 0 200)
                                 (quot (text/code-point-count (str name " " description)) 4)
                                 true)))]
    (conj found (make-item "claude" "hook" "agent-gate" true "permission policy" 0))))

(defn- agy-items []
  (let [plugins (load-json (:out (run-cmd ["agy" "plugin" "list" "--json"])) [])
        found (vec
               (for [plugin plugins
                     :let [path (get plugin "path" "")
                           skills (get plugin "skills")
                           n (cond (string? skills) (text/code-point-count skills)
                                   (coll? skills) (count skills)
                                   :else 0)]]
                 (make-item "agy" "plugin" (get plugin "name")
                            (true? (get plugin "enabled"))
                            (str n " skills")
                            (skill-tokens path))))]
    (conj found (make-item "agy" "hook" "agent-gate" true "permission policy" 0))))

(defn- omap-assoc [m k v]
  (let [pairs (map (fn [[ek ev]] [ek (if (= ek k) v ev)]) m)]
    (into (ordered/ordered-map)
          (if (contains? m k) pairs (concat pairs [[k v]])))))

(defn- remember-claude [p name enabled]
  (let [path (str (fs/path (:repo p) "claude" "settings.json"))
        text (read-text path)
        settings (some->> (load-json text nil) (source-order text))]
    (when (nil? settings)
      (die (str "cannot parse " path "; toggle applied but a reinstall may undo it")))
    (let [ep (if (contains? settings "enabledPlugins") (get settings "enabledPlugins") (array-map))
          ep2 (omap-assoc ep name enabled)
          settings2 (omap-assoc settings "enabledPlugins" ep2)]
      (write-text! path (str (state/json-pretty settings2) "\n")))))

(defn- toggle [env p ident enabled]
  (let [target (first (filter #(= (get % "id") ident) (collect env)))]
    (when-not target
      (die (str "unknown item '" ident "' (see agent-ext list)")))
    (when (true? (get target "locked"))
      (die (str "'" ident "' is locked")))
    (when (not= (get target "enabled") enabled)
      (let [[harness kind name] (str/split ident #":" 3)
            verb (if enabled "enable" "disable")]
        (if (and (= harness "omp") (not= kind "plugin"))
          (let [key (str kind ":" name)
                entries (vec (remove #(= % key) (omp-disabled (read-text (:omp-config p)))))]
            (write-omp-disabled! (:omp-config p) (if enabled entries (conj entries key))))
          (let [done (run-cmd [harness "plugin" verb name])]
            (when (not= 0 (:exit done))
              (let [msg (or (value/present (:err done)) (:out done))]
                (die (str harness " could not " verb " " name ": " (text/trim-whitespace msg)))))
            (when (= harness "claude")
              (remember-claude p name enabled))))
        (println (str verb "d " ident "; applies to new sessions"))))))

(defn- overlay [p extra]
  (let [entries (vec (distinct (concat (omp-disabled (read-text (:omp-config p))) extra)))
        text (str "disabledExtensions:\n"
                  (apply str (map #(str "  - " (state/json-string (str %)) "\n") entries)))
        path (str (fs/path (:state p) "agents" "overlays" (str (subs (state/sha1-hex text) 0 10) ".yml")))]
    (fs/create-dirs (str (fs/parent path)))
    (write-text! path text)
    path))
