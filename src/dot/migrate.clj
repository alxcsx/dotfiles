(ns dot.migrate
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.os :as os]))

(declare strip-old-zsh-blocks!)

(defn migration-steps [{:keys [dirs] :as ctx}]
  (let [zdot (or (not-empty (os/env ctx "ZDOTDIR"))
                 (fs/path (:config dirs) "zsh"))
        snippets (fs/path zdot ".dotsh")
        rc (fs/absolutize (fs/path zdot ".zshrc.local"))]
    [{:desc "Remove obsolete .dotsh snippets"
      :run-if (fn [_] (fs/directory? snippets))
      :cmd ["rm" "-rf" (str snippets)]}
     {:desc "Strip old dotfiles blocks from .zshrc.local"
      :run-if (fn [_] (and (fs/regular-file? rc)
                           (re-find #">>> dotfiles .* module >>>" (slurp (str rc)))))
      :backup (str rc)
      :fn (fn [_] (strip-old-zsh-blocks! rc))}]))

(def ^:private old-zsh-block
  #"(?dm)^# >>> dotfiles .* module >>>(?:\n|\z)(?s:.*?)(?:^# <<< dotfiles .* module <<<(?:\n|\z)|\z)")

(defn- strip-old-zsh-blocks! [rc]
  (let [source (slurp (str rc) :encoding "ISO-8859-1")
        cleaned (str/replace source old-zsh-block "")]
    (when (not= source cleaned)
      ;; Replace the entry, not its referent, as sed -i did.
      (let [tmp (fs/create-temp-file {:dir (fs/parent rc) :prefix ".zshrc.local."})]
        (try
          (fs/copy rc tmp {:copy-attributes true :replace-existing true})
          (let [mode (fs/get-attribute tmp "unix:mode")
                writable? (bit-test mode 7)]
            (when-not writable? (fs/set-attribute tmp "unix:mode" (int (bit-set mode 7))))
            (spit (str tmp) cleaned :encoding "ISO-8859-1")
            (when-not writable? (fs/set-attribute tmp "unix:mode" mode)))
          (fs/move tmp rc {:atomic-move true :replace-existing true})
          (finally (fs/delete-if-exists tmp)))))))
