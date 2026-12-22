(ns agent.models
  "Model names the agents' own command lines accept, and the agents a person can pick."
  (:require [agent.disabled :as disabled]
            [agent.state :as state]
            [agent.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare agy-models)

(defn model-id
  "The --model value for a roles.json model, or model itself when it needs no translation."
  [agent model effort]
  (cond
    (not (value/present model)) model

    (and (= agent "omp") (str/starts-with? model "local-"))
    (str "llamacpp/" model)

    (and (= agent "agy") (contains? agy-models model))
    (let [[prefix top] (get agy-models model)
          level (get {"" "medium"
                      "none" "low"
                      "off" "low"
                      "minimal" "low"
                      "max" top}
                     effort effort)]
      (str prefix "-" (if (= level "xhigh") top level)))

    (and (= agent "agy") (= model "gpt-oss"))
    "gpt-oss-120b-medium"

    :else model))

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
            "argv" (cond-> [agent]
                     model (into ["--model" (model-id agent model "")]))
            ;; Herdr types the first message for the others.
            "prompt_flag" (get {"agy" "-i" "opencode" "--prompt"} agent))))))

(defn available []
  (let [bin-dir (state/tool-bin-dir)
        roles (fs/path (fs/parent (fs/absolutize bin-dir)) "agents" "roles.json")]
    (choices (state/parse-json! (slurp (str roles))) (disabled/entries bin-dir))))

(def ^:private agy-models
  {"neon" ["gemini-4-neon" "xhigh"]
   "hydrogen" ["gemini-4-hydrogen" "xhigh"]
   "carbon" ["gemini-4-carbon" "high"]
   "helium" ["gemini-helium" "xhigh"]
   "opus" ["claude-opus-5-5" "high"]
   "sonnet" ["claude-sonnet-5-5" "high"]})
