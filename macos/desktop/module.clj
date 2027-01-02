(dot.module/defmodule macos.desktop
  {:needs [core/unix macos/emacs-client]
   :after [core/zsh dev/emacs]
   :os #{:macos}
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.compat :as compat]
             [dot.pkg :as pkg]]})

(declare defaults-steps mark-changes borders-started?)

(requires
  (step "Install Xcode Command Line Tools"
    :interactive true
    :unless (ok? "xcode-select" "-p")
    (sh "sudo" "xcode-select" "--install"))
  (packages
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
   "cask:font-roboto-mono-nerd-font"))

(install
  (let [changed? (atom false)]
    [(mark-changes
      changed?
      (conj (vec (defaults-steps))
            (step "Disable Window Recover"
              :unless (= "0" (out "defaults" "read" "-g" "NSQuitAlwaysKeepsWindows"))
              (sh "defaults" "write" "-g" "NSQuitAlwaysKeepsWindows" "-bool" "false"))))
     (step "Restart affected macOS system services"
       :when @changed?
       (sh {:out :discard :err :discard}
           "killall" "cfprefsd" "Finder" "Dock"
           "WindowManager" "SystemUIServer" "Itsycal")
       0)])
  (step "Mute macOS Startup Sound"
    :when (not= "%01"
                (second (str/split (or (out "nvram" "StartupMute") "") #"\s+")))
    (sh "sudo" "nvram" "StartupMute=%01"))
  (step "Suppress macOS last login message"
    :unless (fs/regular-file? (home ".hushlogin"))
    (sh "touch" (home ".hushlogin")))
  (mkdir (config "borders") (config "aerospace") (config "karabiner"))
  (link "borders/bordersrc" :to (config "borders" "bordersrc"))
  (link "borders/toggle.sh" :to (config "borders" "toggle.sh"))
  (link "aerospace/aerospace.toml" :to (config "aerospace" "aerospace.toml"))
  (step "Back up ~/.aerospace.toml to enforce the XDG path"
    :when (fs/exists? (home ".aerospace.toml"))
    (fs/move (home ".aerospace.toml") (home (str ".aerospace.toml.bak-" (System/currentTimeMillis)))))
  (step "Make Scripts Executable"
    :unless (and (fs/executable? (config "borders" "bordersrc"))
                 (fs/executable? (config "borders" "toggle.sh")))
    (sh "chmod" "+x"
        (config "borders" "bordersrc")
        (config "borders" "toggle.sh")))
  (step "Start Visual Presentation Services"
    :unless (borders-started?)
    (apply sh [(pkg/brew) "services" "restart" "borders"]))
  (step "Initialize minimal karabiner.json profile"
    :unless (fs/regular-file? (config "karabiner" "karabiner.json"))
    (let [path (config "karabiner" "karabiner.json")]
      (fs/create-dirs (fs/parent path))
      (spit (str path) "{\"profiles\": [{\"name\": \"Default profile\"}]}\n")))
  (link "karabiner/karabiner.edn" :to (config "karabiner" "karabiner.edn"))
  (step "Compile Karabiner Config via Goku"
    (sh "goku")))

(def ^:private default-groups
  [["com.apple.loginwindow"
    "LoginwindowLaunchesRelaunchApps" "bool" "false"
    "TALLogoutSavesState" "bool" "false"]
   ["com.apple.dock"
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
    "workspaces-auto-swoosh" "bool" "false"]
   ["com.apple.finder"
    "DisableAllAnimations" "bool" "true"
    "AppleShowAllFiles" "bool" "true"
    "CreateDesktop" "bool" "false"]
   ["NSGlobalDomain"
    "_HIHideMenuBar" "bool" "false"
    "AppleShowAllExtensions" "bool" "true"
    "NSAutomaticWindowAnimationsEnabled" "bool" "false"]
   ["com.apple.desktopservices"
    "DSDontWriteNetworkStores" "bool" "true"]
   ["com.apple.Terminal"
    "StringEncodings" "array" "4"]
   ["com.apple.WindowManager"
    "EnableStandardClickToShowDesktop" "bool" "false"
    "StandardHideWidgets" "bool" "true"
    "StageManagerHideWidgets" "bool" "true"]
   ["com.mowglii.ItsycalApp"
    "ShowEventPopoverOnHover" "bool" "true"
    "DoNotDrawOutlineAroundCurrentMonth" "bool" "true"]
   ["com.colliderli.iina"
    "AppleMenuBarVisibleInFullscreen" "bool" "false"
    "iinaEnablePluginSystem" "bool" "true"]])

(defn- defaults-steps []
  (for [[domain & triples] default-groups
        step (apply compat/macos-defaults domain triples)]
    step))

(defn- mark-changes
  "Flag `changed?` when a step is not skipped, so services restart only then."
  [changed? steps]
  (mapv (fn [{:keys [skip-if] :as step}]
          (assoc step :skip-if (fn [ctx]
                                 (let [skip? (skip-if ctx)]
                                   (when-not skip? (reset! changed? true))
                                   skip?))))
        steps))

(defn- borders-started? []
  (boolean
   (re-find #"(?m)^borders\s+started"
            (or (out (pkg/brew) "services" "list") ""))))
