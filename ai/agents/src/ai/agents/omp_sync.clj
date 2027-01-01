(ns ai.agents.omp-sync
  "Generates omp's model roles, fallback chains and disabled providers from
  agents/roles.json, so omp follows the same models as `ask` children."
  (:require [clojure.string :as str]))

(declare models local? with-slots block replace-block model-roles-yaml chains-yaml providers-yaml)

;; omp slot -> the roles.json roles it draws from, and its thinking level.
;; The `judge` slot has no matching role and stays as written.
(def ^:private slots
  {:default [["implement"] nil]
   :task    [["implement"] "auto"]
   :plan    [["hard"] "high"]
   :slow    [["hard"] "auto"]
   :advisor [["hard"] "high"]
   :smol    [["quick" "implement"] "high"]
   :commit  [["quick" "implement"] "low"]
   :vision  [["ui"] nil]})

(defn render
  "config.yml text brought in line with roles and providers, other lines untouched.
  `config` is the parsed text, `usable?` tells whether an omp model is switched on."
  [text config roles providers usable?]
  (let [chosen (for [[slot [names level]] slots
                     :let [found (filter usable? (models roles names))
                           ;; Labels and hints time out while a local model loads.
                           found (if (= slot :smol) (remove local? found) found)]
                     :when (seq found)]
                 [slot (map #(cond-> % level (str ":" level)) found)])
        [primary chains] (with-slots config chosen)]
    (-> text
        (replace-block #"(?m)^disabledProviders:.*\n(?:[ ]*- .*\n)*" (providers-yaml providers))
        (replace-block #"(?m)^modelRoles:.*\n(?:[ ]+.*\n)*" (model-roles-yaml primary))
        (replace-block #"(?m)^  fallbackChains:.*\n(?:    .*\n)*" (chains-yaml chains)))))

(defn- models [roles names]
  (->> names
       (mapcat #(get-in roles [% "agents"]))
       (keep #(second (re-matches #"omp:(.+)" %)))
       distinct))

(defn- local? [model]
  (str/starts-with? model "llamacpp/"))

(defn- with-slots [config chosen]
  (reduce (fn [[primary chains] [slot [head & more]]]
            [(assoc primary slot head)
             (if more (assoc chains slot more) (dissoc chains slot))])
          [(:modelRoles config) (get-in config [:retry :fallbackChains])]
          chosen))

(defn- replace-block
  "Swap the block matching `pattern`; a missing disabledProviders block is appended,
  other missing blocks are left out."
  [text pattern new-block]
  (cond
    (re-find pattern text) (str/replace-first text pattern (str/re-quote-replacement new-block))
    (str/starts-with? new-block "disabledProviders:") (str (str/trimr text) "\n" new-block)
    :else text))

(defn- model-roles-yaml [primary]
  (str "modelRoles:\n"
       (str/join (for [[slot model] primary]
                   (str "  " (name slot) ": " model "\n")))))

(defn- chains-yaml [chains]
  (str "  fallbackChains:" (if (seq chains) "\n" " {}\n")
       (str/join (for [[slot chain] chains]
                   (str "    " (name slot) ":\n"
                        (str/join (map #(str "      - " % "\n") chain)))))))

(defn- providers-yaml [providers]
  (if (seq providers)
    (str "disabledProviders:\n" (str/join (map #(str "  - " % "\n") providers)))
    "disabledProviders: []\n"))
