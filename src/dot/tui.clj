(ns dot.tui
  "Entry point of the dotsh interface. Runs the screen until it asks to leave, and runs install on the
   plain terminal in between. charm.clj is fetched and loaded here only, so ./dot never needs it."
  (:require [babashka.deps :as deps]
            [dot.main :as main]
            [dot.tui.aside :as aside]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.ui :as ui]))

(declare install!)

(def ^:private charm {'de.timokramer/charm.clj {:mvn/version "0.2.126"}})

(defn -main [& _]
  (let [env (merge (main/cli-env) {:requested [] :halt? true :dry-run false :verbose false :action "install"})]
    (when-not (seq (:host env))
      (ui/line! "[!] Cannot determine the host name; set DOT_HOST.")
      (System/exit 1))
    (deps/add-deps {:deps charm})
    (let [run (requiring-resolve 'dot.tui.program/run)]
      (loop [screen (state/initial (effects/load-model env) (ui/tty?))]
        (let [screen (run env screen)]
          (when (= :install (get-in screen [:effect :kind]))
            (recur (install! env screen))))))))

(defn- install!
  "Step aside for the install the screen asked for, then return the screen that shows its result."
  [env {:keys [effect] :as screen}]
  (let [{:keys [modules dry-run?]} effect
        title (str "dotsh · " (if dry-run? "dry run" "install"))
        {:keys [exit log]} (aside/run screen title #(effects/install env effect))]
    (state/installed screen exit log (effects/load-model env) modules)))
