(ns ai.agents.doctor
  "Does the agent setup of this machine still fit? Models, kits, local AI, context and habits."
  (:require [ai.agents.disabled :as disabled]
            [ai.agents.kit :as kit]
            [ai.agents.models :as models]
            [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.string :as str]))

(declare context parse-args remote report render check-tools check-roles check-local check-kits
         check-repo check-rules check-context check-habits finding local-model local-status median)

(def ^:private doc-text
  (str "Check whether the agent setup still fits this machine. Costs no model tokens.\n\n"
       "  agent-doctor [--json] [--host user@machine]...\n\n"
       "tools     agents and helpers on PATH\n"
       "models    roles.json models their agent no longer offers\n"
       "local     llama.cpp models that cannot load\n"
       "kits      skills that were never synced\n"
       "repo      commits this machine has not pulled\n"
       "context   rules and first prompts too large for the model's window\n"
       "habits    runs without a grade, or that skipped the roles (last 14 days)\n\n"
       "--host adds another machine's own report, over ssh. Without --json, exit 1 when something is broken."))

(def ^:private tools
  ["claude" "omp" "agy" "opencode" "hc" "ask" "agent-gate" "agent-kit" "agent-quota" "agent-context"])
(def ^:private rules-limit "Characters of a project's AGENTS.md, about 4K tokens." 16000)
(def ^:private recent-s (* 14 86400))

(defn -main [& argv]
  (let [{:keys [json help hosts]} (parse-args argv)]
    (if help
      (println doc-text)
      (let [ctx (context (into {} (System/getenv)))
            reports (into [(report ctx)] (pmap #(remote ctx %) hosts))]
        (if json
          (println (state/json-pretty {"machines" reports}))
          (run! render reports))
        (flush)
        (shutdown-agents)
        (when (some #(= "bad" (get % "level")) (mapcat #(get % "findings") reports))
          (when-not json (System/exit 1)))))))

(defn report [ctx]
  (let [status (local-status (:env ctx))
        history (state/read-journal (state/history-path (:env ctx)))]
    (state/omap
     "host" (or (value/present (:host ctx)) "this machine")
     "findings" (vec (concat (check-tools ctx)
                             (check-roles ctx)
                             (check-local status)
                             (check-kits ctx)
                             (check-repo ctx)
                             (check-rules ctx)
                             (check-context history status)
                             (check-habits history ((:now-fn ctx))))))))

(defn check-tools [ctx]
  (for [tool tools :when (nil? ((:which-fn ctx) tool))]
    (finding "tools" "bad" (str tool " is not on PATH") "./dotsh --no-deps install ai/agents")))

(defn check-roles
  "A cloud role warns for each model its agent dropped; a local one only when no alias is left."
  [ctx]
  (let [off (disabled/entries (:bin-dir ctx))
        gone? (memoize (fn [agent model] (models/unknown? ctx agent model)))]
    (apply concat
           (for [[role cfg] (spec/roles-data ctx)
                 :let [listed (for [id (distinct (concat (get cfg "agents") (get cfg "expiring")))
                                    :let [[agent model] (str/split id #":" 2)]
                                    :when (not (disabled/disabled? off agent model))]
                                [id agent model])
                       local? (fn [[_ _ model]] (some? (local-model model)))
                       missing (filter (fn [[_ agent model]] (gone? agent model)) listed)]]
             (concat
              (for [[id] (remove local? missing)]
                (finding "models" "warn" (str role " lists " id ", which its agent does not offer")
                         "edit overrides/ai/agents/config/roles.json, then ask --sync"))
              (when (and (seq listed) (every? local? listed) (= (count missing) (count listed)))
                [(finding "models" "bad" (str role " has no model on this machine") "see overrides/ai/local/hosts")]))))))

(defn check-local [status]
  (for [{:strs [id] :as model} status :when (get-in model ["status" "failed"])]
    (finding "local" "bad" (str id " cannot load")
             "journalctl --user -u llamacpp-daemon | grep error; often llama.cpp is older than the model")))

(defn check-kits [ctx]
  (for [name (keys (kit/kits-data ctx))
        :let [missing (:missing (kit/resolve-kit-bundle ctx [name]))]
        :when (seq missing)]
    (finding "kits" "warn" (str name " lacks " (str/join ", " missing)) "agent-kit sync")))

(defn check-repo [ctx]
  (let [repo (str (fs/parent (fs/parent (fs/parent (fs/real-path (:bin-dir ctx))))))
        git (fn [& args] (spec/run ctx (into ["git" "-C" repo] args) {:timeout 10}))
        _ (try (git "fetch" "--quiet") (catch Exception _ nil))
        behind (parse-long (text/trim-whitespace (:out (git "rev-list" "--count" "HEAD..@{upstream}"))))]
    (when (and behind (pos? behind))
      [(finding "repo" "warn" (str "dotfiles are " behind " commits behind")
                "git pull, then ./dotsh --no-deps install ai/agents")])))

(defn check-rules [ctx]
  (let [file (fs/path (spec/project-root ctx) "AGENTS.md")
        size (if (fs/regular-file? file) (count (slurp (str file))) 0)]
    (when (> size rules-limit)
      [(finding "context" "warn" (str file " adds about " (quot size 4) " tokens to every session")
                "keep the rules, move reference text to files that are read when needed")])))

(defn check-context
  "First prompts of local models that take over 40% of their window."
  [history status]
  (let [windows (into {} (for [m status
                               :let [args (get-in m ["status" "args"])
                                     size (second (drop-while #(not= "--ctx-size" %) args))]
                               :when size]
                           [(get m "id") (parse-long size)]))
        firsts (reduce (fn [found {:strs [event work]}]
                         (let [n (get work "context_first")
                               alias (some local-model (keys (get work "models")))]
                           (if (and (= "report" event) alias n) (update found alias (fnil conj []) n) found)))
                       {} history)]
    (for [[alias sizes] firsts
          :let [window (get windows alias) usual (median sizes)]
          :when (and window (> usual (* 0.4 window)))]
      (finding "context" "warn" (str alias " starts with " usual " of its " window " tokens used")
               "give the role `context: false` and fewer `tools` in overrides/ai/agents/config/roles.json"))))

(defn check-habits [history now]
  (let [recent (filter #(> (or (get % "at") 0) (- now recent-s)) history)
        starts (filter #(= "start" (get % "event")) recent)
        graded (into #{} (comp (filter #(= "grade" (get % "event"))) (map #(get % "name"))) recent)
        reported (into #{} (comp (filter #(= "report" (get % "event"))) (map #(get % "name"))) recent)
        ungraded (count (remove graded reported))
        direct (count (filter #(some #{(get % "role")} disabled/agents) starts))
        share (fn [n total] (quot (* 100 n) total))]
    (cond-> []
      (and (>= (count reported) 10) (> (share ungraded (count reported)) 40))
      (conj (finding "habits" "warn" (str ungraded " of " (count reported) " finished runs have no grade")
                     "ask --grade <child> great|good|ok|poor"))
      (and (>= (count starts) 10) (> (share direct (count starts)) 40))
      (conj (finding "habits" "warn" (str direct " of " (count starts) " runs named a model instead of a role")
                     "use a role, or role:model to keep its settings")))))

(defn- finding [area level message fix]
  (state/omap "area" area "level" level "text" message "fix" fix))

(defn- render [{:strs [host findings]}]
  (println (str host ": " (if (seq findings) (str (count findings) " findings") "all good")))
  (doseq [{:strs [area level text fix]} findings]
    (println (format "  %-4s %-8s %s\n                -> %s" level area text fix))))

(defn- remote [ctx host]
  (let [{:keys [exit out err]}
        (try (spec/run ctx ["ssh" "-o" "BatchMode=yes" "-o" "ConnectTimeout=6" host
                            "PATH=$HOME/.local/bin:$HOME/.local/share/mise/shims:$PATH agent-doctor --json"]
                       {:timeout 60})
             (catch Exception e {:exit 1 :err (ex-message e)}))
        found (first (get (state/parse-json out) "machines"))]
    (if (and (zero? exit) found)
      (assoc found "host" host)
      (state/omap "host" host
                  "findings" [(finding "tools" "bad"
                                       (str "no report: " (or (last (text/split-lines-or-empty (text/trim-whitespace (or err ""))))
                                                              "unknown error"))
                                       "update its dotfiles, or check ssh")]))))

(defn- local-model [model]
  (second (re-matches #"(?:llamacpp/)?(local-.+)" (or model ""))))

(defn- local-status [env]
  (try
    (get (state/parse-json (:body (http/get (str (state/llama-url env) "/v1/models") {:timeout 2000 :throw false}))) "data")
    (catch Exception _ nil)))

(defn- median [xs]
  (nth (sort xs) (quot (count xs) 2)))

(defn- parse-args [argv]
  (loop [[arg & more] argv opts {:hosts []}]
    (case arg
      nil opts
      "--json" (recur more (assoc opts :json true))
      "--host" (if (re-matches #"[A-Za-z0-9_][A-Za-z0-9_.@-]*" (or (first more) ""))
                 (recur (next more) (update opts :hosts conj (first more)))
                 (spec/die "--host needs user@machine" 2))
      (assoc opts :help true))))

(defn- context [env]
  {:env env
   :bin-dir (state/tool-bin-dir)
   :cwd (System/getProperty "user.dir")
   :now-fn proc/now-seconds
   :which-fn #(proc/which-in env %)})
