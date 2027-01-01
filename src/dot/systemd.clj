(ns dot.systemd
  (:require [dot.exec :as exec]))

(def ^:dynamic *declared*
  "When bound to an atom, collects {:unit :user?} for every unit systemd-enable builds a step for."
  nil)

(defn unit-active?
  ([ctx unit] (unit-active? ctx {} unit))
  ([_ctx {:keys [user?]} unit]
   (exec/probe-ok? (into (if user? ["systemctl" "--user"] ["systemctl"]) ["is-active" "--quiet" unit]))))

(defn unit-enabled?
  ([ctx unit] (unit-enabled? ctx {} unit))
  ([_ctx {:keys [user?]} unit]
   (exec/probe-ok? (into (if user? ["systemctl" "--user"] ["systemctl"]) ["is-enabled" "--quiet" unit]))))

(defn user-bus? [_ctx]
  (exec/probe-ok? ["systemctl" "--user" "show-environment"]))

(defn systemd-enable
  ([ctx unit] (systemd-enable ctx {} unit))
  ([ctx {:keys [user?]} unit]
   (when *declared*
     (swap! *declared* conj {:unit unit :user? (boolean user?)}))
   (let [ctl (if user? ["systemctl" "--user"] ["systemctl"])
         action (if user? ctl ["sudo" "systemctl"])]
     (cond-> {:desc (str "Enable " unit (when user? " (user)"))
              :skip-if (fn [_]
                         (and (unit-enabled? ctx {:user? user?} unit)
                              (unit-active? ctx {:user? user?} unit)))
              :cmd (into action ["enable" "--now" unit])}
       user? (assoc :run-if user-bus?)))))

(defn systemd-reload
  ([ctx] (systemd-reload ctx {}))
  ([ctx opts] (systemd-reload ctx opts nil))
  ([_ctx {:keys [user?]} unit]
   (cond
     user? {:desc "Reload systemd user units"
            :run-if user-bus?
            :cmd ["systemctl" "--user" "daemon-reload"]}
     unit {:desc (str "Reload " unit)
           :cmd ["sudo" "systemctl" "reload" unit]}
     :else {:desc "Reload systemd units"
            :cmd ["sudo" "systemctl" "daemon-reload"]})))
