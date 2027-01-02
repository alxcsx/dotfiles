(ns dot.tui.program
  "Connects the screen to charm.clj, the only namespace that does. dot.tui loads it after adding
   the dependency."
  (:require [charm.program :as charm]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.tui.view :as view]))

(defn- command
  "The screen and the charm command for its effect."
  [env {:keys [effect] :as screen}]
  (case (:kind effect)
    nil [screen nil]
    (:install :quit) [screen charm/quit-cmd]
    [(dissoc screen :effect) (charm/cmd #(effects/perform env effect))]))

(defn run
  "Show the screen until it leaves for an install or quits. Returns the last screen."
  [env screen]
  (charm/run {:init (fn [] (command env (state/start screen)))
              :update (fn [current message] (command env (state/update-state current message)))
              :view view/view
              :alt-screen true
              :overflow :bottom}))
