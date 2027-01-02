(ns dot.tui.view.about
  "Project identity and checkout details. Pure."
  (:require [dot.tui.boxes :as boxes]))

;; logo-a: "ds" in a cutout that repeats the clipped corners of the outline.
(def ^:private mark
  ["█████████████▄  "
   "██          ▀██▄"
   "██    █       ██"
   "██ ▄▄▄█  ▄▄▄▄ ██"
   "██ █  █  █▄▄▄ ██"
   "██ █▄▄█  ▄▄▄█ ██"
   "▀██▄          ██"
   "  ▀█████████████"])

(defn lines [{:keys [width info] :as screen}]
  (let [room (boxes/body-height screen)
        heading [(boxes/seg "dotsh" :brand)]
        summary [[(boxes/seg "Installs dotfiles, packages and services.")]
                 [(boxes/seg "Targets Linux and macOS.")]]
        facts (mapv (fn [[label value]] [(boxes/seg label :dim) (boxes/seg value)])
                    [["Version  " (or (:version info) "unknown")]
                     ["Author   " "Alex Candido"]
                     ["Licence  " "AGPL-3.0"]])
        source [(boxes/seg "https://github.com/alxcsx/dotfiles" :md-link)]
        tested [(boxes/seg "Tested on Arch Linux and macOS." :dim)]
        full (boxes/beside (mapv #(vector (boxes/seg % :active) (boxes/seg "  "))
                                 (conj mark (apply str (repeat (count (first mark)) " "))))
                           (into [heading] (concat summary [[]] facts [source tested])))
        block (if (and (< (count mark) room) (every? #(<= (boxes/line-width %) width) full))
                full
                (into [heading] (concat facts summary [source tested])))]
    (boxes/centred width room block)))
