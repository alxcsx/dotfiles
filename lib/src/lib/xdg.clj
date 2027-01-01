(ns lib.xdg
  "Where the XDG directories are: the variable, else its default below the home directory.")

(def ^:private kinds
  {:bin ["XDG_BIN_HOME" ".local/bin"]
   :cache ["XDG_CACHE_HOME" ".cache"]
   :config ["XDG_CONFIG_HOME" ".config"]
   :data ["XDG_DATA_HOME" ".local/share"]
   :state-home ["XDG_STATE_HOME" ".local/state"]})

(defn dir
  "The directory of `kind` under `home`. `present` says which values of the variable count as set,
  and `join` builds the default path, since callers differ in both."
  [kind vars home present join]
  (let [[variable default] (kinds kind)]
    (or (present (get vars variable)) (join home default))))
