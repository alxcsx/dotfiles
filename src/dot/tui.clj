(ns dot.tui
  "Entry point of the dotsh interface. Runs the screen until it quits, and lends the plain terminal
   to a running install in between. charm.clj is fetched and loaded here only, so ./dotsh never needs it."
  (:require [babashka.deps :as deps]
            [dot.main :as main]
            [dot.os :as os]
            [dot.tui.aside :as aside]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.ui :as ui]))

(declare screen-of)

(def ^:private charm {'de.timokramer/charm.clj {:mvn/version "0.2.126"}})

(defn -main [& _]
  (let [env (merge (main/cli-env) {:requested [] :halt? true :dry-run false :verbose false :action "install"})]
    (when-not (seq (:host env))
      (ui/line! "[!] Cannot determine the host name; set DOT_HOST.")
      (System/exit 1))
    (deps/add-deps {:deps charm})
    (let [run (requiring-resolve 'dot.tui.program/run)
          cancel! (requiring-resolve 'dot.tui.install/cancel!)
          job (atom nil)]
      (loop [screen (screen-of env)]
        (let [screen (run env job screen)
              effect (:effect screen)]
          (if (= :aside (:kind effect))
            (do (aside/hand-over screen effect)
                (recur (state/returned screen)))
            (when-let [running @job]
              ;; Ends a run that Ctrl-C interrupted, and the worker thread of a finished one.
              (let [stopped? (not (realized? (:worker running)))]
                (cancel! running)
                (System/exit (if stopped? 130 0))))))))))

(defn- screen-of
  "The first screen: coloured on a terminal unless NO_COLOR is set, with the host for the header."
  [{:keys [host distro] :as env}]
  (assoc (state/initial (effects/load-model env) (and (ui/tty?) (empty? (System/getenv "NO_COLOR"))))
         :truecolor? (contains? #{"truecolor" "24bit"} (System/getenv "COLORTERM"))
         :info {:host host :system (str distro " · " (os/arch))
                :version (effects/checkout-version env)}))
