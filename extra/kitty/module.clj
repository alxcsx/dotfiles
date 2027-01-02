(dot.module/defmodule extra.kitty
  {:after [core/zsh]
   :packages ["cask:kitty" "linux:kitty"]
   :require [[babashka.fs :as fs]]})

(declare icon-step)

;; The icons have no licence, so each machine downloads them instead of the repo shipping them.
(def ^:private icons
  {"kitty.app.png" "https://raw.githubusercontent.com/diegobit/kitty-icon/main/kitty.png"
   "kitty.app.icns" "https://raw.githubusercontent.com/diegobit/kitty-icon/main/kitty.icns"})

(install
  (link "kitty.conf" "theme.conf" :into (config "kitty"))
  (map icon-step icons))

(defn- icon-step [[file url]]
  (step (str "Download " file " from diegobit/kitty-icon")
    :unless (let [target (config "kitty" file)]
              (and (fs/regular-file? target) (not (fs/sym-link? target))))
    (let [target (config "kitty" file)
          part (str target ".part")
          exit (sh "curl" "-fsSL" "--create-dirs" "-o" part url)]
      (if (zero? exit)
        (do (fs/move part target {:replace-existing true}) 0)
        exit))))
