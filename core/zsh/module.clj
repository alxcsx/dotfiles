(dot.module/defmodule core.zsh
  {:packages ["zsh" "git" "eza" "bat" "ripgrep" "btop" "fzf" "fd" "zoxide"]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.btrfs :as btrfs]
             [dot.pkg :as pkg]]})

(declare configure-step rc-links plugin-step starship-step find-zsh-in-shells)

(requires
  (mkdir (bin))
  (starship-step))

(install
  (configure-step)
  (btrfs/ensure-btrfs-subvol (ctx) (cache))
  (mkdir (config "zsh") (cache "zsh") (state-home "zsh"))
  (rc-links (config "zsh"))
  (link "modules" :to (config "zsh" "modules")
        :desc "Symlink Custom Modules Dir")
  (mkdir (config "zsh" "plugins"))
  (plugin-step "zsh-users" "zsh-autosuggestions")
  (plugin-step "zsh-users" "zsh-history-substring-search")
  (plugin-step "zdharma-continuum" "fast-syntax-highlighting")
  (step "Set ZSH as default shell"
    :unless (str/ends-with? (or (System/getenv "SHELL") "") "/zsh")
    (let [zsh-path (or (find-zsh-in-shells)
                       (throw (ex-info "ZSH path not found in /etc/shells" {})))]
      (sh "sudo" "chsh" "-s" zsh-path
          (or (not-empty (System/getenv "SUDO_USER")) (System/getenv "USER"))))))

(def ^:private rc-files [".zshrc" ".zshenv" ".zprofile" ".zlogin" ".zlogout"])

(defn- find-zsh-in-shells []
  (when (fs/regular-file? "/etc/shells")
    (some #(let [line (str/trim %)]
             (when (re-find #"/zsh$" line) line))
          (str/split-lines (slurp "/etc/shells")))))

(defn- configure-step []
  (let [zshenv (if (and (not (os? :macos)) (fs/directory? "/etc/zsh"))
                 "/etc/zsh/zshenv"
                 "/etc/zshenv")]
    (step (str "Configure global zsh (" zshenv ") to use XDG standard")
      :unless (and (fs/regular-file? zshenv)
                   (re-find #"export ZDOTDIR=" (slurp zshenv)))
      (sh {:in (str "# Custom Zsh directory configuration\n"
                    "export XDG_CONFIG_HOME=\"${XDG_CONFIG_HOME:-$HOME/.config}\"\n"
                    "export ZDOTDIR=\"$XDG_CONFIG_HOME/zsh\"\n")}
          "sudo" "tee" "-a" zshenv))))

(defn- rc-links [dest]
  (for [file rc-files
        :when (fs/regular-file? (here file))]
    (link file :to (fs/path dest file))))

(defn- plugin-step [owner plugin]
  (let [checkout (config "zsh" "plugins" plugin)
        entry (config "zsh" "plugins" plugin (str plugin ".plugin.zsh"))]
    (step (str "Install Zsh plugin " plugin)
      :unless (fs/regular-file? entry)
      (sh "git" "clone" "--depth" "1"
          (str "https://github.com/" owner "/" plugin ".git")
          (str checkout)))))

(defn- starship-step []
  (let [install (pkg/install-or-update
                 (ctx)
                 {:label "starship"
                  :remote-script? true
                  :install-cmd ["https://starship.rs/install.sh" "-y" "--bin-dir" (str (bin))]})]
    (if (os? :arch)
      (step "Install or update starship"
        :unless (pkg/pkg-installed? (ctx) "starship")
        ((:fn install) (ctx)))
      install)))
