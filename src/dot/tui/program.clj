(ns dot.tui.program
  "Connects the screen to charm.clj, the only namespace that does. dot.tui loads it after adding
   the dependency."
  (:require [charm.program :as charm]
            [charm.terminal :as terminal]
            [dot.tui.effects :as effects]
            [dot.tui.install :as install]
            [dot.tui.state :as state]
            [dot.tui.view :as view]
            [dot.tui.view.details :as details]))

(declare command event->message)

(defn run
  "Show the screen until it quits or lends the terminal to the install kept in the job atom. Returns
   the last screen."
  [env job screen]
  (let [opened (atom nil)
        create terminal/create-terminal]
    ;; charm leaves its terminal open, and its reader would take keys typed at a prompt later.
    (with-redefs [terminal/create-terminal #(reset! opened (create))]
      (try
        (charm/run {:init (fn [] (command env job (effects/with-readme env (state/start screen))))
                    :update (fn [current event]
                              (->> (event->message current event)
                                   (state/update-state current)
                                   (effects/with-readme env)
                                   (command env job)))
                    :view view/view
                    :alt-screen true
                    :mouse :normal
                    :ctrl-c :message
                    :dark-background? true
                    :overflow :bottom})
        (finally
          (some-> @opened terminal/close))))))

(defn- event->message
  "A mouse event as a click on what is there, or a wheel step. Others pass through."
  [screen {:keys [type action button x y] :as event}]
  (if (= type :mouse)
    (cond
      ;; The terminal counts cells from 1.
      (and (= action :press) (= button :left)) {:type :click :target (view/hit screen (dec x) (dec y))}
      (#{:wheel-up :wheel-down} action) {:type :wheel
                                         :step (if (= action :wheel-up) -1 1)
                                         :details? (details/over? screen (dec x) (dec y))}
      :else {:type :ignored})
    event))

(defn- command
  "The screen and the charm command for its effect."
  [env job {:keys [effect] :as screen}]
  (let [next-event (charm/cmd #(install/next-event @job))]
    (case (:kind effect)
      nil [screen nil]
      (:aside :quit) [screen charm/quit-cmd]
      :install (do (reset! job (install/start env effect))
                   [(dissoc screen :effect) next-event])
      :next [(dissoc screen :effect) next-event]
      :password (do (install/reply! @job (:secret effect))
                    [(dissoc screen :effect) next-event])
      [(dissoc screen :effect) (charm/cmd #(effects/perform env effect))])))
