(ns zsh
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.btrfs :as btrfs]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]))

(def ^:private rc-files [".zshrc" ".zshenv" ".zprofile" ".zlogin" ".zlogout"])

(defn- zshenv-path [ctx]
  (if (and (not (os/is-os ctx "macos")) (fs/directory? "/etc/zsh"))
    "/etc/zsh/zshenv"
    "/etc/zshenv"))

(defn- find-zsh-in-shells []
  (when (fs/regular-file? "/etc/shells")
    (some #(let [line (str/trim %)]
             (when (re-find #"/zsh$" line) line))
          (str/split-lines (slurp "/etc/shells")))))

(defn- target-user []
  (or (not-empty (System/getenv "SUDO_USER"))
      (System/getenv "USER")))

(defn- plugin-steps [root]
  (cons (link/ensure-dir root)
        (map (fn [[owner plugin]]
               (let [checkout (fs/path root plugin)
                     entry (fs/path checkout (str plugin ".plugin.zsh"))]
                 {:desc (str "Install Zsh plugin " plugin)
                  :skip-if (fn [_] (fs/regular-file? entry))
                  :cmd ["git" "clone" "--depth" "1"
                        (str "https://github.com/" owner "/" plugin ".git") (str checkout)]}))
             [["zsh-users" "zsh-autosuggestions"]
              ["zsh-users" "zsh-history-substring-search"]
              ["zdharma-continuum" "fast-syntax-highlighting"]])))

{:depends []
 :os []
 :requires (fn [ctx]
             (conj (pkg/require-pkgs ctx
                                     "zsh" "git" "eza" "bat" "ripgrep" "btop" "fzf" "fd" "zoxide")
                   (link/ensure-dir (get-in ctx [:dirs :bin]))
                   (cond-> (pkg/install-or-update
                            ctx
                            {:label "starship"
                             :remote-script? true
                             :install-cmd ["https://starship.rs/install.sh" "-y" "--bin-dir" (get-in ctx [:dirs :bin])]})
                     (= "arch" (:distro ctx)) (assoc :skip-if #(pkg/pkg-installed? % "starship")))))
 :install (fn [{:keys [dirs module-dir] :as ctx}]
            (let [zsh-dest (fs/path (:config dirs) "zsh")
                  zshenv (zshenv-path ctx)]
              (vec
               (concat
                [{:desc (str "Configure global zsh (" zshenv ") to use XDG standard")
                  :skip-if (fn [_]
                             (and (fs/regular-file? zshenv)
                                  (boolean (re-find #"export ZDOTDIR=" (slurp zshenv)))))
                  :fn (fn [_]
                        (exec/run! ["sudo" "tee" "-a" zshenv]
                                   {:in (str "# Custom Zsh directory configuration\n"
                                             "export XDG_CONFIG_HOME=\"${XDG_CONFIG_HOME:-$HOME/.config}\"\n"
                                             "export ZDOTDIR=\"$XDG_CONFIG_HOME/zsh\"\n")}))}
                 (btrfs/ensure-btrfs-subvol ctx (:cache dirs))
                 (link/ensure-dir zsh-dest (fs/path (:cache dirs) "zsh") (fs/path (:state-home dirs) "zsh"))]
                (mapcat (fn [file]
                          (let [src (fs/path module-dir file)]
                            (when (fs/regular-file? src)
                              (link/link-file src (fs/path zsh-dest file)))))
                        rc-files)
                (link/link-file {:desc "Symlink Custom Modules Dir"}
                                (fs/path module-dir "modules")
                                (fs/path zsh-dest "modules"))
                (plugin-steps (fs/path zsh-dest "plugins"))
                [{:desc "Set ZSH as default shell"
                  :skip-if (fn [_] (str/ends-with? (or (System/getenv "SHELL") "") "/zsh"))
                  :fn (fn [_]
                        (let [zsh-path (or (find-zsh-in-shells)
                                           (throw (ex-info "ZSH path not found in /etc/shells" {})))]
                          (exec/run! ["sudo" "chsh" "-s" zsh-path (target-user)] {:in ""})))}]))))}
