(ns macos
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.pkg :as pkg]
            [dot.system :as system]))

(defn- default-steps []
  (mapv (fn [{:keys [skip-if] :as step}]
          (if skip-if
            (assoc step :skip-if (fn [ctx] (when (fs/which "defaults") (skip-if ctx))))
            step))
        (concat
         (compat/macos-defaults "com.apple.loginwindow"
                                "LoginwindowLaunchesRelaunchApps" "bool" "false"
                                "TALLogoutSavesState" "bool" "false")
         (compat/macos-defaults "com.apple.dock"
                                "autohide" "bool" "true"
                                "autohide-delay" "float" "0"
                                "autohide-time-modifier" "float" "0.15"
                                "no-bouncing" "bool" "true"
                                "tilesize" "int" "32"
                                "static-only" "bool" "true"
                                "show-recents" "bool" "false"
                                "showhidden" "bool" "true"
                                "expose-animation-duration" "float" "0"
                                "workspaces-swoosh-animation-off" "bool" "true"
                                "mru-spaces" "bool" "false"
                                "workspaces-auto-swoosh" "bool" "false")
         (compat/macos-defaults "com.apple.finder"
                                "DisableAllAnimations" "bool" "true"
                                "AppleShowAllFiles" "bool" "true"
                                "CreateDesktop" "bool" "false")
         (compat/macos-defaults "NSGlobalDomain"
                                "_HIHideMenuBar" "bool" "false"
                                "AppleShowAllExtensions" "bool" "true"
                                "NSAutomaticWindowAnimationsEnabled" "bool" "false")
         (compat/macos-defaults "com.apple.desktopservices"
                                "DSDontWriteNetworkStores" "bool" "true")
         (compat/macos-defaults "com.apple.Terminal"
                                "StringEncodings" "array" "4")
         (compat/macos-defaults "com.apple.WindowManager"
                                "EnableStandardClickToShowDesktop" "bool" "false"
                                "StandardHideWidgets" "bool" "true"
                                "StageManagerHideWidgets" "bool" "true")
         (compat/macos-defaults "com.mowglii.ItsycalApp"
                                "ShowEventPopoverOnHover" "bool" "true"
                                "DoNotDrawOutlineAroundCurrentMonth" "bool" "true")
         (compat/macos-defaults "com.colliderli.iina"
                                "AppleMenuBarVisibleInFullscreen" "bool" "false"
                                "iinaEnablePluginSystem" "bool" "true"))))

{:depends [{:to "unix_base" :kind :hard}
           {:to "zsh" :kind :order-only}
           {:to "emacs" :kind :order-only}]
 :os ["macos"]
 :requires (fn [ctx]
             (into [{:desc "Install Xcode Command Line Tools"
                     :interactive true
                     :skip-if (fn [_] (exec/probe-ok? ["xcode-select" "-p"]))
                     :cmd ["sudo" "xcode-select" "--install"]}]
                   (pkg/require-pkgs ctx
                                     "FelixKratz/formulae/borders"
                                     "fastfetch"
                                     "yqrashawn/goku/goku"
                                     "cask:nikitabobko/tap/aerospace"
                                     "cask:karabiner-elements"
                                     "cask:sol"
                                     "cask:zen-browser"
                                     "cask:iina"
                                     "cask:pearcleaner"
                                     "cask:font-fira-code-nerd-font"
                                     "cask:font-hack-nerd-font"
                                     "cask:font-jetbrains-mono-nerd-font"
                                     "cask:font-roboto-mono-nerd-font")))
 :install (fn [{:keys [dirs module-dir] :as ctx}]
            (let [config-dir (:config dirs)
                  bordersrc (fs/path config-dir "borders" "bordersrc")
                  toggle-sh (fs/path config-dir "borders" "toggle.sh")
                  karabiner-json (fs/path config-dir "karabiner" "karabiner.json")
                  hushlogin (fs/path (:home dirs) ".hushlogin")
                  home-aerospace (fs/path (:home dirs) ".aerospace.toml")
                  emacs-client-dir (fs/path module-dir "emacs-client")
                  emacs-client (load-file (str (fs/path emacs-client-dir "module.clj")))]
              (vec
               (concat
                (default-steps)
                [{:desc "Disable Window Recover"
                  :skip-if (fn [_] (= "0" (system/command-output ["defaults" "read" "-g" "NSQuitAlwaysKeepsWindows"])))
                  :cmd ["defaults" "write" "-g" "NSQuitAlwaysKeepsWindows" "-bool" "false"]}
                 {:desc "Restart affected macOS system services"
                  :fn (fn [_]
                        @(proc/process {:cmd ["killall" "cfprefsd" "Finder" "Dock"
                                              "WindowManager" "SystemUIServer" "Itsycal"]
                                        :out :discard :err :discard})
                        0)}
                 {:desc "Mute macOS Startup Sound"
                  :run-if (fn [_]
                            (not= "%01"
                                  (second (str/split (or (system/command-output ["nvram" "StartupMute"]) "") #"\s+"))))
                  :cmd ["sudo" "nvram" "StartupMute=%01"]}
                 {:desc "Suppress macOS last login message"
                  :skip-if (fn [_] (fs/regular-file? hushlogin))
                  :cmd ["touch" (str hushlogin)]}
                 (link/ensure-dir (fs/path config-dir "borders")
                                  (fs/path config-dir "aerospace")
                                  (fs/path config-dir "karabiner"))]
                (link/link-files module-dir config-dir
                                 "borders/bordersrc" "borders/toggle.sh" "aerospace/aerospace.toml")
                [{:desc "Remove auto-generated AeroSpace config to enforce XDG path"
                  :skip-if (fn [_] (not (fs/exists? home-aerospace)))
                  :cmd ["rm" "-f" (str home-aerospace)]}
                 {:desc "Make Scripts Executable"
                  :skip-if (fn [_] (and (fs/executable? bordersrc) (fs/executable? toggle-sh)))
                  :cmd ["chmod" "+x" (str bordersrc) (str toggle-sh)]}
                 {:desc "Start Visual Presentation Services"
                  :skip-if (fn [_]
                             (let [brew (or (pkg/brew-executable) "brew")]
                               (boolean (re-find #"(?m)^borders\s+started"
                                                 (or (system/command-output [brew "services" "list"]) "")))))
                  :fn (fn [_]
                        (let [brew (or (pkg/brew-executable) "brew")]
                          (:exit @(proc/process {:cmd [brew "services" "restart" "borders"]
                                                 :in "" :out :discard :err :inherit}))))}]
                ((:install emacs-client) (assoc ctx :module-dir (str emacs-client-dir)))
                [{:desc "Initialize minimal karabiner.json profile"
                  :skip-if (fn [_] (fs/regular-file? karabiner-json))
                  :fn (fn [_]
                        (fs/create-dirs (fs/parent karabiner-json))
                        (spit (str karabiner-json) "{\"profiles\": [{\"name\": \"Default profile\"}]}\n"))}]
                (link/link-files module-dir config-dir "karabiner/karabiner.edn")
                [{:desc "Compile Karabiner Config via Goku"
                  :cmd ["goku"]}]
                (link/link-shell-module ctx "macos" module-dir)))))}
