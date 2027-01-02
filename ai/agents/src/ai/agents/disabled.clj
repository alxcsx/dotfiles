(ns ai.agents.disabled
  "Models, providers and agents switched off by hand (agents/disabled.json)."
  (:require [ai.agents.omp-sync :as omp-sync]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(declare tool-file omp-config canonical known? sync!)

(def agents ["omp" "claude" "agy" "opencode"])
(def ^:private pool-providers
  {"omp" "opencode-go" "codex" "openai-codex" "copilot" "github-copilot"})

(defn entries
  "Disabled ids: an agent, an omp provider, a model or agent:model."
  [bin-dir]
  (let [path (tool-file bin-dir "config" "disabled.json")]
    (if (fs/exists? path)
      (state/parse-json! (slurp path))
      [])))

(defn disabled? [entries agent model]
  (let [model (or model "")
        provider (when (str/includes? model "/") (first (str/split model #"/" 2)))]
    ;; Not a set literal: provider and agent can be equal (opencode:opencode/x).
    (boolean (some (set [agent model provider (str agent ":" model)]) entries))))

(defn pool-disabled? [entries pool]
  (boolean (some #{(get pool-providers pool pool)} entries)))

(defn set-disabled!
  "Switch one id off or on, for `ask` and for omp itself."
  [bin-dir id off?]
  (let [id (canonical id)
        current (entries bin-dir)
        updated (vec (sort (if off? (distinct (conj current id)) (remove #{id} current))))]
    (when-not (or (known? bin-dir id) (some #{id} current))
      (spec/die (str "unknown model or provider '" id "' (use an agent, an omp provider, provider/model or agent:model)")))
    (spit (tool-file bin-dir "config" "disabled.json") (str (state/json-pretty updated) "\n"))
    (sync! bin-dir)
    updated))

(defn omp-default
  "The model a bare `omp` run starts on: first usable one of its default role chain."
  [bin-dir usable?]
  (let [config (omp-config bin-dir)
        chain (cons (get-in config [:modelRoles :default])
                    (get-in config [:retry :fallbackChains :default]))]
    (or (->> chain
             (filter value/present)
             (map #(str/replace % #":(auto|off|minimal|low|medium|high|xhigh|max)$" ""))
             (filter usable?)
             first)
        "")))

(defn sync!
  "Rewrite omp's config from roles.json and the disabled list."
  [bin-dir]
  (let [path (tool-file bin-dir "omp" "config.yml")]
    (when (fs/exists? path)
      (let [off (entries bin-dir)
            ;; "omp" switches off delegation, not omp's own models.
            model-off (remove #{"omp"} off)
            providers (remove #(or (some #{%} agents) (re-find #"[/:]" %)) off)
            text (slurp path)]
        (spit path (omp-sync/render text
                                    (yaml/parse-string text)
                                    (state/parse-json! (slurp (spec/roles-path {:bin-dir bin-dir
                                                                                :env (into {} (System/getenv))})))
                                    providers
                                    #(not (disabled? model-off "omp" %))))))))

(defn- known? [bin-dir id]
  (or (some #{id} agents)
      (re-find #"[/:]" id)
      (some #{id} (:enabledProviders (omp-config bin-dir)))))

(defn- canonical [id]
  ;; "omp" stays the agent; its pool is spelled opencode-go.
  (if (= "omp" id) id (get pool-providers id id)))

(defn- omp-config [bin-dir]
  (let [path (tool-file bin-dir "omp" "config.yml")]
    (when (fs/exists? path)
      (yaml/parse-string (slurp path)))))

(defn- tool-file [bin-dir & parts]
  (str (apply fs/path (fs/parent (fs/absolutize bin-dir)) parts)))
