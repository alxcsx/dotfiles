(dot.module/defmodule emacs
  {:needs [dev]
   :after [zsh]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.compat :as compat]
             [dot.pkg :as pkg]
             [dot.ui :as ui]]})

(declare brew gdrive-configured? setup-gdrive! emacs-app-path)

(requires
  (on :macos
    (step "Tap d12frosted/emacs-plus"
      :unless (boolean (re-find #"(?m)^d12frosted/emacs-plus$" (or (out (brew) "tap") "")))
      (sh (brew) "tap" "d12frosted/emacs-plus"))
    (step "Trust d12frosted/emacs-plus"
      (sh (brew) "trust" "d12frosted/emacs-plus")))
  (packages "arch:emacs-wayland" "ubuntu:emacs" "debian:emacs"
            "pinentry" "rclone"
            "jetbrains-mono" "victor-mono" "symbols-nerd-font")
  (on :macos
    (step "Install emacs-plus"
      :unless (which "emacs")
      (sh (brew) "install" "emacs-plus"
          "--with-dbus" "--with-mailutils" "--with-xwidgets"))))

(install
  (step "Install Rust LSP Booster"
    :unless (or (which "emacs-lsp-booster")
                (fs/executable?
                 (fs/path (or (not-empty (System/getenv "CARGO_HOME")) (str (data "cargo")))
                          "bin" "emacs-lsp-booster")))
    (sh {:env {"CARGO_HOME" (or (not-empty (System/getenv "CARGO_HOME")) (str (data "cargo")))
               "RUSTUP_HOME" (or (not-empty (System/getenv "RUSTUP_HOME")) (str (data "rustup")))}}
        "cargo" "install" "emacs-lsp-booster"))
  (step "Install Mermaid CLI (mmdc)"
    :when (which "npm")
    :unless (which "mmdc")
    (sh {:env {"NPM_CONFIG_PREFIX" (or (not-empty (System/getenv "NPM_CONFIG_PREFIX"))
                                       (str (home ".local")))}}
        "npm" "install" "-g" "@mermaid-js/mermaid-cli@latest"))
  (mkdir (config "emacs"))
  (step "Clear Existing ~/.emacs.d"
    :when (and (fs/directory? (home ".emacs.d"))
               (not (fs/sym-link? (home ".emacs.d"))))
    (sh "rm" "-rf" (home ".emacs.d")))
  (link-tree "config" (config "emacs") :backup true)
  (mkdir (bin))
  (link "bin/unity-emacs" :into (bin))
  (link "bin/notes-sync" :into (bin))
  (link "bin/shellcheck-capped" :into (bin))
  (step "Configure Google Drive OAuth for ~/Notes sync (rclone gdrive:)"
    :interactive true
    :when (and (which "rclone") (not (gdrive-configured?)))
    (if (ui/ask-yn (ctx) "Configure Google Drive OAuth for ~/Notes sync (rclone gdrive:)?" :y)
      (setup-gdrive! (bin "notes-sync"))
      0))
  (on :linux
    (link "bin/emacs-dired" :into (bin))
    (mkdir (data "applications"))
    (link "applications/emacs-dired.desktop" :into (data "applications"))
    (step "Update desktop database"
      :when (which "update-desktop-database")
      :unless (let [cache (data "applications" "mimeinfo.cache")]
                (and (fs/regular-file? cache)
                     (str/includes? (slurp (str cache)) "emacs-dired.desktop")))
      (sh "update-desktop-database" (data "applications")))
    (step "Set Emacs Dired as default directory handler"
      :when (which "xdg-mime")
      :unless (= "emacs-dired.desktop" (out "xdg-mime" "query" "default" "inode/directory"))
      (sh "xdg-mime" "default" "emacs-dired.desktop" "inode/directory")))
  (on :macos
    (step "Allow emacs through MacOs quarantine"
      :when (when-let [app (emacs-app-path)]
              (and (fs/directory? app)
                   (ok? "xattr" "-p" "com.apple.quarantine" app)))
      (if-let [app (emacs-app-path)]
        (sh "sudo" "xattr" "-r" "-d" "com.apple.quarantine" app)
        0))))

(defn- brew []
  (or (pkg/brew-executable) "brew"))

(defn- gdrive-configured? []
  (boolean
   (and (which "rclone")
        (some #(= "gdrive:" (str/trim %))
              (str/split-lines (or (out "rclone" "listremotes") ""))))))

(defn- setup-gdrive! [notes-sync]
  (let [cid (or (not-empty (System/getenv "RCLONE_GDRIVE_CLIENT_ID"))
                (do (binding [*out* *err*]
                      (println "[i] Create a Desktop OAuth client_id & client_secret in Google Cloud:")
                      (println "    Credentials: https://console.cloud.google.com/apis/credentials")
                      (println "    Guide:       https://rclone.org/drive/#making-your-own-client-id")
                      (print "Google OAuth client_id: ")
                      (flush))
                    (some-> (read-line) str/trim not-empty)))
        csec (or (not-empty (System/getenv "RCLONE_GDRIVE_CLIENT_SECRET"))
                 (when-let [console (System/console)]
                   (binding [*out* *err*]
                     (print "Google OAuth client_secret: ")
                     (flush))
                   (not-empty (String. (.readPassword console)))))
        args (cond-> ["rclone" "config" "create" "gdrive" "drive" "scope=drive"]
               cid (conj (str "client_id=" cid))
               csec (conj (str "client_secret=" csec)))
        exit (apply sh-interactive args)]
    (if (and (zero? exit) (gdrive-configured?))
      (sh-interactive (str notes-sync) "--resync")
      exit)))

(defn- emacs-app-path []
  (when-let [prefix (compat/brew-prefix)]
    (str prefix "/opt/emacs-plus/Emacs.app")))
