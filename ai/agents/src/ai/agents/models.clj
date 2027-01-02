(ns ai.agents.models
  "Model names the agents' own command lines accept, and the agents a person can pick."
  (:require [ai.agents.disabled :as disabled]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare agy-models newest-claude listed offers?)

(defn model-id
  "The --model value for a roles.json model, or model itself when it needs no translation."
  [agent model effort]
  (cond
    (not (value/present model)) model

    (and (= agent "omp") (str/starts-with? model "local-"))
    (str "llamacpp/" model)

    (and (= agent "agy") (contains? agy-models model))
    (let [[prefix top default] (get agy-models model)
          level (get {"" (or default "medium")
                      "none" "low"
                      "off" "low"
                      "minimal" "low"
                      "max" top}
                     effort effort)]
      (str prefix "-" (if (= level "xhigh") top level)))

    (and (= agent "agy") (= model "gpt-oss"))
    "gpt-oss-120b-medium"

    :else model))

(defn economy-effort
  "The effort that saves quota: low, or the model's own default when it is weak below it."
  [agent model]
  (or (when (= agent "agy") (nth (get agy-models model) 2 nil))
      "low"))

(defn catalog
  "opencode's cached copy of https://models.dev/api.json, or nil."
  [env]
  (state/read-json (state/join-path (state/cache-home env) "opencode" "models.json")))

(defn prices
  "The catalog's dollars per million tokens, by kind (`ai.agents.usage/kinds`); nil when unknown."
  [catalog agent model]
  (let [[provider id] (if (str/includes? (or model "") "/") (str/split model #"/" 2) [agent model])
        cost (fn [provider id] (get-in catalog [provider "models" id "cost"]))]
    (case provider
      "llamacpp" {"input" 0 "output" 0}
      "openai-codex" (cost "openai" id)
      "claude" (cost "anthropic" (newest-claude catalog id))
      "agy" (let [id (first (get agy-models id))]
              (or (cost "google" id) (cost "anthropic" id)))
      (cost provider id))))

(defn blended
  "One price per million tokens: three input to one output."
  [{:strs [input output]}]
  (when (and (number? input) (number? output))
    (/ (+ (* 3.0 input) output) 4)))

(defn- newest-claude
  "The claude CLI takes a family name (opus) and runs its latest model."
  [catalog family]
  (->> (get-in catalog ["anthropic" "models"])
       (filter #(re-matches (re-pattern (str "claude-" family "-[0-9]+(-[0-9]{1,2})?")) (key %)))
       (sort-by #(vector (str (get (val %) "release_date")) (key %)))
       last
       first))

(defn free-twin
  "The free opencode/<id> that is the same model as a paid opencode-go/<id>, or nil."
  [catalog model]
  (when-let [[_ paid] (re-matches #"opencode-go/(.+)" (or model ""))]
    (when-let [same (value/present (get-in catalog ["opencode-go" "models" paid "canonical_model_id"]))]
      (some (fn [[id {:strs [canonical_model_id cost status]}]]
              (when (and (= same canonical_model_id)
                         (not= "deprecated" status)
                         (number? (get cost "input")) (zero? (get cost "input"))
                         (number? (get cost "output")) (zero? (get cost "output")))
                (str "opencode/" id)))
            (sort-by key (get-in catalog ["opencode" "models"]))))))

(defn opencode-argv
  "The TUI has no model flag. A private server (--standalone) reads the model from this
  env, and keeps the tools in the caller's sandbox instead of the shared background service.
  The todo list, which feeds a child's milestones, is behind a flag."
  [exe model]
  (into (cond-> ["env" "OPENCODE_FLAGS=todo"]
          (value/present model)
          (conj (str "OPENCODE_CONFIG_CONTENT=" (state/json-string {"model" model}))))
        [exe "--standalone"]))

(defn choices
  "Agents to start work with: claude and omp on their defaults, then every enabled roles.json model."
  [roles off]
  (let [listed (distinct (mapcat #(get % "agents") (vals roles)))]
    (vec (for [agent ["claude" "omp" "agy" "opencode"]
               id (concat (when (#{"claude" "omp"} agent) [agent])
                          (filter #(str/starts-with? % (str agent ":")) listed))
               :let [model (second (str/split id #":" 2))]
               :when (not (disabled/disabled? off agent model))]
           (state/omap
            "id" id
            "agent" agent
            "model" (or model "default")
            "argv" (if (= agent "opencode")
                     (opencode-argv agent model)
                     (cond-> [agent]
                       model (into ["--model" (model-id agent model "")])))
            ;; Herdr types the first message for the others.
            "prompt_flag" (get {"agy" "-i" "opencode" "--prompt"} agent))))))

(defn available []
  (let [bin-dir (state/tool-bin-dir)
        roles (state/config-file (into {} (System/getenv)) (fs/parent (fs/absolutize bin-dir)) "roles.json")]
    (choices (state/parse-json! (slurp roles)) (disabled/entries bin-dir))))

(defn unknown?
  "True when the agent's own model list, which costs no tokens to read, lacks the model.
  A list that cannot be read, or an agent without one (claude), rejects nothing."
  [ctx agent model]
  (boolean
   (when (and (value/present model)
              (case agent
                "omp" (str/includes? (model-id agent model "") "/") ; others are fuzzy names
                ("agy" "opencode") true
                false))
     (let [missing? (fn [ids] (and (seq ids) (not (offers? ids agent model))))]
       (and (missing? (listed ctx agent 86400))
            ;; Perhaps newer than the cached list.
            (missing? (listed ctx agent 300)))))))

(defn local-aliases
  "The llama.cpp aliases this machine offers, without the provider."
  [ctx]
  (->> (listed ctx "omp" 86400)
       (filter #(str/starts-with? % "llamacpp/"))
       (map #(subs % (count "llamacpp/")))
       sort))

(defn- without-effort [model]
  (str/replace model #":(?:auto|off|minimal|low|medium|high|xhigh|max)$" ""))

(defn- offers? [ids agent model]
  (let [ids (set ids)]
    (if (= agent "agy")
      ;; The listed ids end in the effort level.
      (let [prefix (first (get agy-models model [(model-id agent model "")]))]
        (some #(or (= prefix %) (str/starts-with? % (str prefix "-"))) ids))
      (let [id (model-id agent model "")]
        (or (ids id) (ids (without-effort id)))))))

(defn- parse-list [agent out]
  (case agent
    "omp" (map #(get % "selector") (get (state/parse-json out) "models"))
    "agy" (keep #(second (re-matches #"(\S+)\t.*" %)) (str/split-lines out))
    "opencode" (keep #(re-matches #"\S+/\S+" (str/trim %)) (str/split-lines out))))

(defn- listed
  "Model ids the agent offers, read again when older than max-age seconds; nil when unknown."
  [ctx agent max-age]
  (let [path (state/join-path (state/agents-dir (:env ctx)) "models" (str agent ".json"))
        now ((:now-fn ctx))
        {:strs [at ids]} (state/read-json path)]
    (if (and (number? at) (< (- now at) max-age))
      ids
      (let [args (case agent
                   "omp" ["models" "--json"]
                   "agy" ["models"]
                   "opencode" ["models" "--standalone"])
            fresh (try
                    (let [{:keys [exit out]} (spec/run ctx (cons ((:which-fn ctx) agent) args) {:timeout 20})]
                      (when (zero? exit) (vec (parse-list agent out))))
                    (catch Exception _ nil))]
        (if (seq fresh)
          (do (state/write-json! path {"at" now "ids" fresh}) fresh)
          ids)))))

;; name -> [id prefix, highest effort, default effort when not medium]
(def ^:private agy-models
  {"neon" ["gemini-4-neon" "xhigh"]
   "hydrogen" ["gemini-4-hydrogen" "xhigh"]
   "carbon" ["gemini-4-carbon" "high"]
   "helium" ["gemini-helium" "xhigh" "high"] ; far weaker at medium
   "opus" ["claude-opus-5-5" "high"]
   "sonnet" ["claude-sonnet-5-5" "high"]})
