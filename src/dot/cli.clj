(ns dot.cli
  (:require [clojure.string :as str]))

(declare shell-quote)

(defn format-command [argv]
  (str/join " " (map shell-quote argv)))

(defn run-main [f args opts]
  (try
    (f (vec args) opts)
    (catch Exception e
      (let [code (:ops-exit (ex-data e))
            message (ex-message e)]
        (when (or (not code) (seq message))
          (binding [*out* *err*] (println (or message e))))
        (or code 1)))))

(defn- shell-quote [s]
  (if (re-matches #"[A-Za-z0-9_@%+=:,./-]+" s)
    s
    (str "'" (str/replace s "'" "'\\''") "'")))
