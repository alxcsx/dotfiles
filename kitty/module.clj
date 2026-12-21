(ns kitty
  (:require [babashka.fs :as fs]
            [dot.link :as link]
            [dot.pkg :as pkg]))

{:depends [{:to "zsh" :kind :order-only}]
 :os []
 :requires (fn [ctx]
             (pkg/require-pkgs ctx "cask:kitty" "linux:kitty"))
 :install (fn [{:keys [dirs module-dir] :as ctx}]
            (into (link/link-files module-dir (fs/path (:config dirs) "kitty")
                                   "kitty.conf" "theme.conf" "kitty.app.png" "kitty.app.icns")
                  (link/link-shell-module ctx "kitty" module-dir)))}
