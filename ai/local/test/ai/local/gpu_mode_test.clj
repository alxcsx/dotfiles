(ns ai.local.gpu-mode-test
  (:require [clojure.test :refer [deftest is]]
            [ai.local.gpu-mode :as gpu]))

(deftest gpu-mode-detects-games-and-renders
  (let [apps #{"blender"}
        busy #(gpu/busy-app [%] apps)]
    (is (= "Steam AppId=289070" (busy ["/s/reaper" "SteamLaunch" "AppId=289070" "--" "x"])))
    (is (nil? (busy ["/s/reaper" "SteamLaunch" "AppId=289070" "Install=1"])))
    (is (nil? (busy ["/bin/sh" "-c" "reaper SteamLaunch AppId=1"])))
    (is (= "blender" (busy ["/usr/bin/blender" "-b" "scene.blend"])))
    (is (nil? (busy ["/usr/bin/vim" "blender"]))))
  (is (= :halt (gpu/mode "halt" "blender")))
  (is (= :gaming (gpu/mode nil "blender")))
  (is (= :idle (gpu/mode nil nil))))
