(ns ai.agents.analytics.ranking
  "Roles with their models in routing order, and every model scored by its graded runs."
  (:require [ai.agents.disabled :as disabled]
            [ai.agents.models :as models]
            [ai.agents.quota :as quota]
            [ai.agents.state :as state]
            [ai.agents.usage :as usage]
            [clojure.string :as str]))

(declare score role-entry model-entry kit-entry split-id)

(defn across-roles
  "Events with every run under one role, so that a model's runs add up."
  [events]
  (map #(if (= "start" (get % "event")) (assoc % "role" "all") %) events))

(defn build
  "roles: roles.json. off: disabled ids. prices: fn of agent and model. models: analyze's model summaries of `across-roles` events."
  [roles off prices models]
  (let [stats (into {} (map (juxt #(get % "model") identity)) models)
        routed (distinct (mapcat (fn [[_ role]] (concat (get role "agents") (get role "expiring"))) roles))
        graded (for [[id summary] stats
                     :when (and (seq (get summary "grades")) (second (split-id id)))]
                 id)
        entries (map #(model-entry % (get stats %) roles off prices) (distinct (concat routed graded)))]
    (state/omap
     "roles" (mapv (fn [[name role]] (role-entry name role)) roles)
     "models" (vec (sort-by (juxt #(- (or (get % "score") -1.0)) #(- (get % "started")) #(get % "id")) entries)))))

(defn kits
  "Every kit of kits.json, best graded first. rows: analyze's kit summaries."
  [kit-config rows]
  (let [by-name (into {} (map (juxt #(get % "kit") identity)) rows)]
    (->> (map (fn [[name kit]] (kit-entry name kit (get by-name name))) kit-config)
         (sort-by (juxt #(- (or (get % "score") -1.0)) #(- (get % "runs")) #(get % "name")))
         vec)))

(defn- kit-entry [name kit row]
  (let [grades (get row "grades")
        pass (get grades "pass" 0)
        graded (reduce + 0 (vals grades))]
    (state/omap
     "name" name
     "skills" (mapv #(last (str/split % #"/")) (get kit "skills"))
     "checks" (vec (get kit "checks"))
     "score" (score pass graded)
     "pass_pct" (get row "pass_pct")
     "graded" graded
     "pass" pass
     "partial" (get grades "partial" 0)
     "fail" (get grades "fail" 0)
     "runs" (get row "runs" 0)
     "passed" (get row "passed" 0)
     "checked" (get row "checked" 0)
     "bounces" (get row "bounces" 0)
     "cost_per_run" (get row "cost_per_run"))))

(defn- role-entry [name role]
  (state/omap "name" name
              "when" (get role "when" "")
              "effort" (get role "effort")
              "agents" (vec (get role "agents"))
              "expiring" (vec (get role "expiring"))))

(defn- model-entry [id summary roles off prices]
  (let [[agent model] (split-id id)
        grades (get summary "grades")
        pass (get grades "pass" 0)
        graded (reduce + 0 (vals grades))
        cost (prices agent model)
        tokens (get summary "avg_tokens")]
    (state/omap
     "id" id
     "pool" (quota/quota-row agent model)
     "disabled" (disabled/disabled? off agent model)
     "roles" (vec (for [[name role] roles :when (some #{id} (get role "agents"))] name))
     "score" (score pass graded)
     "quality_pct" (get summary "quality_pct")
     "graded" graded
     "pass" pass
     "partial" (get grades "partial" 0)
     "fail" (get grades "fail" 0)
     "started" (get summary "started" 0)
     "reported" (get summary "reported" 0)
     "passed" (get summary "passed" 0)
     "checked" (get summary "checked" 0)
     "p50_s" (get summary "p50_s")
     "price" (models/blended cost)
     "tokens_per_run" (when (seq tokens) (reduce + (vals tokens)))
     "token_runs" (get summary "token_runs" 0)
     "cost_per_run" (usage/cost tokens cost)
     "quota_per_run_pct" (get summary "avg_quota_drop_pct" {}))))

(defn- score
  "Lower bound of the pass rate (Wilson, 95%): 2 of 2 must not outrank 24 of 24. Nil without grades."
  [pass graded]
  (when (pos? graded)
    (let [z 1.96
          n (double graded)
          p (/ pass n)
          z2 (/ (* z z) n)]
      (/ (- (+ p (/ z2 2)) (* z (Math/sqrt (/ (+ (* p (- 1 p)) (/ z2 4)) n))))
         (+ 1 z2)))))

(defn- split-id [id]
  (let [[agent model] (str/split id #":" 2)]
    [agent (not-empty model)]))
