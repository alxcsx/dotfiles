(ns dot.mod.dev
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.system :as system]
            [dot.systemd :as systemd]))

(declare git-identity-steps migrate-gitconfig-step omnisharp-step npm-typescript-step
         link-current-elixir-step retire-elixir-hook-step linux-elixir-runner-steps
         macos-podman-step)

(defn- requires-steps [ctx]
  (cond-> (pkg/require-pkgs ctx
                            "git" "podman" "podman-compose" "direnv" "fd" "ripgrep"
                            "openssl" "pkgconf" "xh" "bash-language-server"
                            "wxwidgets" "libffi" "unixodbc" "linux:inotify-tools")
    ;; The pacman package updates with the system; otherwise self-update or bootstrap.
    (not (pkg/pkg-installed? ctx "mise"))
    (conj (pkg/install-or-update ctx
                                 {:label "mise"
                                  :installed? (fn [_] (boolean (exec/which "mise")))
                                  :update-cmd ["mise" "self-update" "-y"]
                                  :install-cmd ["https://mise.run"]
                                  :extra-env {"MISE_INSTALL_PATH" (str (fs/path (get-in ctx [:dirs :bin]) "mise"))}
                                  :remote-script? true}))))

(defn- install-steps [{:keys [module-dir] :as ctx}]
  (vec
   (concat
    (git-identity-steps)
    [(migrate-gitconfig-step ctx)]
    [(pkg/mise-install-step "python" "latest")
     (pkg/mise-install-step "uv" "latest")
     (pkg/mise-install-step "ruff" "latest")
     (pkg/mise-install-step "dotnet" "11")]
    (pkg/dotnet-tool-step ctx "csharp-ls")
    [(omnisharp-step ctx)]
    (pkg/dotnet-tool-step ctx "fsautocomplete")
    [(pkg/mise-install-step "java" "lts")
     (pkg/mise-install-step "node" "lts")
     (pkg/mise-install-step "deno" "latest")
     (pkg/mise-install-step "pnpm" "latest")
     (npm-typescript-step)
     (pkg/mise-install-step "erlang" "29.0.4")
     (pkg/mise-install-step "elixir" "latest")
     (pkg/mise-install-step "elixir-ls" "latest")]
    [(link-current-elixir-step)
     (retire-elixir-hook-step ctx)]
    (step/on-os ctx "Elixir runner paths"
                {:linux (linux-elixir-runner-steps ctx)
                 :darwin []})
    [(pkg/mise-install-step "rust" "latest")
     (pkg/mise-install-step "just" "latest")
     (pkg/mise-install-step "tilt" "latest")
     (pkg/mise-install-step "kubectl" "latest")
     (pkg/mise-install-step "minikube" "latest")
     (pkg/mise-install-step "kustomize" "latest")
     (pkg/mise-install-step "lua" "latest")
     (pkg/mise-install-step "lua-language-server" "latest")
     (pkg/mise-install-step "babashka" "latest")
     (pkg/mise-install-step "clj-kondo" "latest")
     (pkg/mise-install-step "github:weavejester/cljfmt" "latest")
     (pkg/mise-install-step "github:clojure-lsp/clojure-lsp" "latest")
     (pkg/mise-install-step "shellcheck" "latest")
     (pkg/mise-install-step "shfmt" "latest")]
    (step/on-os ctx "Podman"
                {:linux [(systemd/systemd-enable ctx {:user? true} "podman.socket")]
                 :darwin [(macos-podman-step)]})
    (link/link-shell-module ctx "dev" module-dir))))

(defn- git-identity-steps []
  (mapv (fn [[desc key prompt]]
          {:desc desc
           :run-if (fn [_] (str/blank? (system/command-output ["git" "config" "--global" key])))
           :interactive true
           :cmd ["bash" "-c" "read -r -p \"$1\" value && git config --global \"$2\" \"$value\""
                 "bash" (str "  -> Enter your " prompt " for Git: ") key]})
        [["Set default Git name" "user.name" "full name"]
         ["Set global Git email" "user.email" "email"]]))

(defn- migrate-gitconfig-step [{:keys [dirs]}]
  (let [old (fs/path (:home dirs) ".gitconfig")
        target-dir (fs/path (:home dirs) ".config" "git")
        target (fs/path target-dir "config")]
    {:desc (str "Move Existing Git Config to " target-dir)
     :run-if (fn [_] (fs/regular-file? old))
     :fn (fn [_]
           (fs/create-dirs target-dir)
           (fs/move old target {:replace-existing true})
           true)}))

(defn- omnisharp-target [{:keys [os arch]}]
  (let [os-target (case os
                    "linux" "linux"
                    "darwin" "osx"
                    (throw (ex-info "Unsupported OS for OmniSharp" {:os os})))
        machine (or arch (os/arch))
        arch-target (case machine
                      ("x86_64" "amd64") "x64"
                      ("aarch64" "arm64") "arm64"
                      (throw (ex-info "Unsupported architecture for OmniSharp" {:arch machine})))]
    [os-target arch-target]))

(defn- omnisharp-step [ctx]
  (let [[os-target arch-target] (omnisharp-target ctx)
        url (str "https://github.com/OmniSharp/omnisharp-roslyn/releases/latest/download/omnisharp-"
                 os-target "-" arch-target ".tar.gz")
        dest-dir (fs/path (:data (:dirs ctx)) "omnisharp")
        bin-dir (fs/path (:bin (:dirs ctx)))
        omnisharp-bin (fs/path dest-dir "OmniSharp")
        links [(fs/path bin-dir "omnisharp") (fs/path bin-dir "OmniSharp")]]
    {:desc "Install or update OmniSharp language server"
     :fn (fn [_]
           (fs/with-temp-dir [tmp {:prefix "omnisharp-"}]
             (try
               (let [archive (fs/path tmp "omnisharp.tar.gz")]
                 (proc/check (proc/process {:cmd ["curl" "-sSL" url] :out (fs/file archive) :err :inherit}))
                 (fs/create-dirs dest-dir)
                 (fs/create-dirs bin-dir)
                 (proc/check (proc/process {:cmd ["tar" "-xzf" (str archive) "-C" (str dest-dir)]
                                            :out :inherit :err :inherit}))
                 (fs/set-posix-file-permissions omnisharp-bin "rwxr-xr-x")
                 (when (fs/executable? omnisharp-bin)
                   (doseq [link-path links]
                     (fs/delete-if-exists link-path)
                     (fs/create-sym-link link-path omnisharp-bin)))
                 0)
               (catch clojure.lang.ExceptionInfo e
                 (let [{:keys [type exit]} (ex-data e)]
                   (if (= ::proc/error type) exit (throw e)))))))}))

(defn- npm-typescript-step []
  {:desc "Install typescript-language-server (npm)"
   :skip-if (fn [_] (boolean (exec/which "typescript-language-server")))
   :cmd ["npm" "install" "-g" "typescript-language-server" "typescript"]})

(defn- current-elixir-path [dirs]
  (fs/path (:home dirs) ".local/share/mise/current-elixir"))

(defn- link-current-elixir-step []
  {:desc "Link mise's current Elixir"
   :fn (fn [{:keys [dirs] :as ctx}]
         (let [target (system/command-output ["mise" "where" "elixir"] str/trim-newline)]
           (when (and (seq target) (fs/directory? target))
             (:exit (step/run-steps! :run (assoc ctx :halt? true)
                                     (link/link-file target (current-elixir-path dirs)))))))})

(defn- retire-elixir-hook-step [{:keys [dirs module-dir]}]
  (let [dest (fs/absolutize (fs/path (:config dirs) "elixir_ls" "setup.sh"))
        source (fs/normalize (fs/absolutize (fs/path module-dir "elixir_ls" "setup.sh")))]
    (assoc (link/remove-link-if dest)
           :run-if (fn [_]
                     (and (fs/sym-link? dest)
                          (= source (fs/normalize (fs/path (fs/parent dest) (fs/read-link dest)))))))))

(defn- linux-elixir-runner-steps [{:keys [dirs]}]
  (let [target (str (current-elixir-path dirs))
        work "/home/runner/work/elixir"
        link-path (str (fs/path work "elixir"))]
    [{:desc "Create Elixir runner work directory"
      :skip-if (fn [_] (fs/directory? work))
      :cmd ["sudo" "mkdir" "-p" work]}
     {:desc "Symlink Elixir runner path for elixir-ls"
      :skip-if (fn [_] (and (fs/sym-link? link-path)
                            (= target (some-> (fs/read-link link-path) str))))
      :cmd ["sudo" "ln" "-sfn" target link-path]}]))

(defn- podman-machine-present? []
  (str/includes? (or (system/command-output ["podman" "machine" "list"]) "") "podman-machine-default"))

(defn- macos-podman-step []
  {:desc "Init Podman Machine"
   :skip-if (fn [_] (podman-machine-present?))
   :cmd ["mise" "exec" "podman" "--" "podman" "machine" "init"]})

{:depends [{:to "zsh" :kind :order-only}]
 :os ["linux" "macos"]
 :requires (fn [ctx] (requires-steps ctx))
 :install (fn [ctx] (install-steps ctx))}
