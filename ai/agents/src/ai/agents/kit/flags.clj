(ns ai.agents.kit.flags
  "The one flag parser of the `agent-kit design` commands."
  (:require [ai.agents.spec :as spec]
            [clojure.string :as str]))

(defn parse
  "Split `args` into {:opts {key value} :args [positional]}. `flags` maps \"--name\" to
  {:key k} plus :switch? (takes no value), :spaced-only? (no --name=value form), :coerce
  (nil rejects the value) and :error (message when the value is missing or rejected).
  Anything else is positional, unless `unknown` (arg -> message) rejects dashed ones."
  ([args flags] (parse args flags nil))
  ([args flags unknown]
   (loop [[arg & more :as remaining] args
          opts {}
          positional []]
     (if (empty? remaining)
       {:opts opts :args positional}
       (let [[_ flag inline] (re-matches #"(?s)(--[^=]+)(?:=(.*))?" arg)
             {k :key :keys [switch? spaced-only? coerce error] :or {coerce identity}} (get flags flag)]
         (cond
           (or (nil? k) (and inline (or switch? spaced-only?)))
           (if (and unknown (str/starts-with? arg "-"))
             (spec/die (unknown arg) 2)
             (recur more opts (conj positional arg)))

           switch? (recur more (assoc opts k true) positional)

           :else
           (let [raw (or inline (first more))
                 v (when raw (coerce raw))]
             (when (nil? v)
               (spec/die error 2))
             (recur (if inline more (rest more)) (assoc opts k v) positional))))))))
