(ns dot.tui.sudo
  "Elevation for an install run inside the interface. The password goes to sudo's stdin and nowhere
   else: not into arguments, the environment, files, the log or an exception."
  (:require [babashka.process :as proc]))

(declare cached? accepted?)

(defn authenticator
  "A function returning :cached when sudo will run without prompting, or :terminal when it has to
   prompt on the real terminal. ask! is called with retry? and returns a function giving the typed
   password, or nil to cancel the run."
  [ask!]
  (let [uncachable? (atom false)]
    (fn []
      (cond
        @uncachable? :terminal
        (cached?) :cached
        :else (loop [retry? false]
                (let [secret (or (ask! retry?)
                                 (throw (ex-info "Sudo authentication cancelled." {})))]
                  (cond
                    (not (accepted? secret)) (recur true)
                    (cached?) :cached
                    ;; Accepted but not kept for later commands, as with timestamp_timeout=0.
                    :else (do (reset! uncachable? true) :terminal))))))))

(defn- cached?
  "True when sudo runs without a password, asked through a shell like an installer would."
  []
  (zero? (:exit @(proc/process {:cmd ["/bin/sh" "-c" "sudo -n true; exit $?"] :in "" :out :discard :err :discard}))))

(defn- accepted? [secret]
  (try
    (zero? (:exit @(proc/process {:cmd ["sudo" "-S" "-p" "" "-v"] :in (str (secret) "\n") :out :discard :err :discard})))
    (catch Exception _
      ;; Without the cause: it could carry the input.
      (throw (ex-info "Could not run sudo." {})))))
