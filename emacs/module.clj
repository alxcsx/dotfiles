(ns emacs
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.system :as system]
            [dot.ui :as ui]))

(defn- cargo-env [{:keys [dirs]}]
  {"CARGO_HOME" (or (not-empty (System/getenv "CARGO_HOME")) (str (fs/path (:data dirs) "cargo")))
   "RUSTUP_HOME" (or (not-empty (System/getenv "RUSTUP_HOME")) (str (fs/path (:data dirs) "rustup")))})

(defn- npm-env [{:keys [dirs]}]
  {"NPM_CONFIG_PREFIX" (or (not-empty (System/getenv "NPM_CONFIG_PREFIX"))
                           (str (fs/path (:home dirs) ".local")))})

(defn- gdrive-configured? []
  (boolean
   (and (exec/which "rclone")
        (some #(= "gdrive:" (str/trim %))
              (str/split-lines (or (system/command-output ["rclone" "listremotes"]) ""))))))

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
                   (binding [*out* *err*] (print "Google OAuth client_secret: ") (flush))
                   (not-empty (String. (.readPassword console)))))
        args (cond-> ["rclone" "config" "create" "gdrive" "drive" "scope=drive"]
               cid (conj (str "client_id=" cid))
               csec (conj (str "client_secret=" csec)))
        {:keys [exit]} @(proc/process {:cmd args :in :inherit :out :inherit :err :inherit})]
    (if (and (zero? exit) (gdrive-configured?))
      (:exit @(proc/process {:cmd [(str notes-sync) "--resync"] :in :inherit :out :inherit :err :inherit}))
      exit)))

(defn- emacs-app-path []
  (when-let [prefix (compat/brew-prefix)]
    (str prefix "/opt/emacs-plus/Emacs.app")))

{:depends [{:to "dev" :kind :hard} {:to "zsh" :kind :order-only}]
 :os []
 :requires (fn [ctx]
             (let [brew (or (pkg/brew-executable) "brew")]
               (vec
                (concat
                 (when (os/is-os ctx "macos")
                   [{:desc "Tap d12frosted/emacs-plus"
                     :skip-if (fn [_]
                                (boolean (re-find #"(?m)^d12frosted/emacs-plus$"
                                                  (or (system/command-output [brew "tap"]) ""))))
                     :cmd [brew "tap" "d12frosted/emacs-plus"]}
                    {:desc "Trust d12frosted/emacs-plus"
                     :cmd [brew "trust" "d12frosted/emacs-plus"]}])
                 (pkg/require-pkgs ctx
                                   "arch:emacs-wayland" "ubuntu:emacs" "debian:emacs"
                                   "pinentry" "rclone"
                                   "jetbrains-mono" "victor-mono" "symbols-nerd-font")
                 (pkg/require-custom ctx {:os "macos" :cmd-check "emacs" :desc "Install emacs-plus"}
                                     brew "install" "emacs-plus" "--with-dbus" "--with-mailutils" "--with-xwidgets")))))
 :install (fn [{:keys [dirs module-dir] :as ctx}]
            (let [emacs-config (fs/path (:config dirs) "emacs")
                  emacs-d (fs/path (:home dirs) ".emacs.d")
                  bin-dir (:bin dirs)
                  notes-sync (fs/path bin-dir "notes-sync")
                  apps-dir (fs/path (:data dirs) "applications")
                  cargo-home (get (cargo-env ctx) "CARGO_HOME")]
              (vec
               (concat
                [{:desc "Install Rust LSP Booster"
                  :skip-if (fn [_]
                             (boolean (or (exec/which "emacs-lsp-booster")
                                          (fs/executable? (fs/path cargo-home "bin" "emacs-lsp-booster")))))
                  :fn (fn [_]
                        (:exit @(proc/process {:cmd ["cargo" "install" "emacs-lsp-booster"]
                                               :extra-env (cargo-env ctx)
                                               :in "" :out :discard :err :inherit})))}
                 {:desc "Install Mermaid CLI (mmdc)"
                  :run-if (fn [_] (boolean (exec/which "npm")))
                  :skip-if (fn [_] (boolean (exec/which "mmdc")))
                  :fn (fn [_]
                        (:exit @(proc/process {:cmd ["npm" "install" "-g" "@mermaid-js/mermaid-cli@latest"]
                                               :extra-env (npm-env ctx)
                                               :in "" :out :discard :err :inherit})))}
                 (link/ensure-dir emacs-config)
                 {:desc "Clear Existing ~/.emacs.d"
                  :run-if (fn [_] (and (fs/directory? emacs-d) (not (fs/sym-link? emacs-d))))
                  :cmd ["rm" "-rf" (str emacs-d)]}]
                (link/link-dir-content {:backup true} (fs/path module-dir "config") emacs-config)
                [(link/ensure-dir bin-dir)]
                (link/link-file (fs/path module-dir "bin" "unity-emacs") (fs/path bin-dir "unity-emacs"))
                (link/link-file (fs/path module-dir "bin" "notes-sync") notes-sync)
                [{:desc "Configure Google Drive OAuth for ~/Notes sync (rclone gdrive:)"
                  :interactive true
                  :run-if (fn [_] (and (boolean (exec/which "rclone")) (not (gdrive-configured?))))
                  :fn (fn [_]
                        (if (ui/ask-yn ctx "Configure Google Drive OAuth for ~/Notes sync (rclone gdrive:)?" :y)
                          (setup-gdrive! notes-sync)
                          0))}]
                (when (os/is-os ctx "linux")
                  (concat
                   (link/link-file (fs/path module-dir "bin" "emacs-dired") (fs/path bin-dir "emacs-dired"))
                   [(link/ensure-dir apps-dir)]
                   (link/link-file (fs/path module-dir "applications" "emacs-dired.desktop")
                                   (fs/path apps-dir "emacs-dired.desktop"))
                   [{:desc "Update desktop database"
                     :run-if (fn [_] (boolean (exec/which "update-desktop-database")))
                     :skip-if (fn [_]
                                (let [cache (fs/path apps-dir "mimeinfo.cache")]
                                  (and (fs/regular-file? cache)
                                       (str/includes? (slurp (str cache)) "emacs-dired.desktop"))))
                     :cmd ["update-desktop-database" (str apps-dir)]}
                    {:desc "Set Emacs Dired as default directory handler"
                     :run-if (fn [_] (boolean (exec/which "xdg-mime")))
                     :skip-if (fn [_]
                                (= "emacs-dired.desktop"
                                   (system/command-output ["xdg-mime" "query" "default" "inode/directory"])))
                     :cmd ["xdg-mime" "default" "emacs-dired.desktop" "inode/directory"]}]))
                (when (os/is-os ctx "darwin")
                  [{:desc "Allow emacs through MacOs quarantine"
                    :run-if (fn [_]
                              (when-let [app (emacs-app-path)]
                                (and (fs/directory? app)
                                     (some? (system/command-output ["xattr" "-p" "com.apple.quarantine" app])))))
                    :fn (fn [_]
                          (if-let [app (emacs-app-path)]
                            (:exit @(exec/process {:cmd ["sudo" "xattr" "-r" "-d" "com.apple.quarantine" app]
                                                   :in "" :out :discard :err :inherit}))
                            0))}])
                (link/link-shell-module ctx "emacs" module-dir)))))}
