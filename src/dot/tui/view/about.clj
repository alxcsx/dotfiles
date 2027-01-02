(ns dot.tui.view.about
  "Project identity and checkout details. Pure."
  (:require [dot.tui.boxes :as boxes]))

;; logo-a: two clipped corners and a dot and branching trace in negative space.
(def ^:private mark
  ["██████████████  "
   "███████████████ "
   "█████████    ███"
   "█████████  █████"
   "███  ██    █████"
   "█████████  █████"
   " ████████    ███"
   "  ██████████████"])

(defn lines [{:keys [width info] :as screen}]
  (let [room (boxes/body-height screen)
        heading [(boxes/seg "dotsh" :brand)]
        summary [[(boxes/seg "Installs dotfiles, packages and services.")]
                 [(boxes/seg "Targets Arch Linux and macOS.")]]
        facts (mapv (fn [[label value]] [(boxes/seg label :dim) (boxes/seg value)])
                    [["Version  " (or (:version info) "unknown")]
                     ["Author   " "Alex Candido"]
                     ["Licence  " "AGPL-3.0"]])
        source [(boxes/seg "https://github.com/alxcsx/dotfiles" :md-link)]
        full (boxes/beside (mapv #(vector (boxes/seg % :active) (boxes/seg "  ")) mark)
                           (into [heading] (concat summary [[]] facts [source])))
        block (if (and (<= (count mark) room) (every? #(<= (boxes/line-width %) width) full))
                full
                (into [heading] (concat facts summary [source])))]
    (boxes/centred width room block)))
