(dot.module/defmodule extra.kitty
  {:after [core/zsh]
   :packages ["cask:kitty" "linux:kitty"]})

(install
  (link "kitty.conf" "theme.conf" "kitty.app.png" "kitty.app.icns" :into (config "kitty")))
