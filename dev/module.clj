(dot.module/defmodule dev
  {:after [zsh]
   :os #{:linux :macos}
   :packages ["git" "podman" "podman-compose" "direnv" "fd" "ripgrep"
              "openssl" "pkgconf" "xh" "bash-language-server"
              "wxwidgets" "libffi" "unixodbc" "linux:inotify-tools"]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.os :as os]
             [dot.pkg :as pkg]
             [dot.system :as system]
             [dot.systemd :as systemd]]})

(declare git-identity-step migrate-gitconfig-step omnisharp-step npm-typescript-step
         link-current-elixir-step retire-elixir-hook-step linux-elixir-runner-steps
         macos-podman-step current-elixir-path)

(install
  (git-identity-step "Set default Git name" "user.name" "full name")
  (git-identity-step "Set global Git email" "user.email" "email")
  (migrate-gitconfig-step)
  (mise "python")
  (mise "uv")
  (mise "ruff")
  (mise "dotnet" "11")
  (pkg/dotnet-tool-step (ctx) "csharp-ls")
  (omnisharp-step)
  (pkg/dotnet-tool-step (ctx) "fsautocomplete")
  (mise "java" "lts")
  (mise "node" "lts")
  (mise "deno")
  (mise "pnpm")
  (npm-typescript-step)
  (mise "erlang" "29.0.4")
  (mise "elixir")
  (mise "elixir-ls")
  (link-current-elixir-step)
  (retire-elixir-hook-step)
  (on :linux (linux-elixir-runner-steps))
  (mise "rust")
  (mise "just")
  (mise "tilt")
  (mise "kubectl")
  (mise "minikube")
  (mise "kustomize")
  (mise "lua")
  (mise "lua-language-server")
  (mise "babashka")
  ;; Desktop apps (Herdr GUI mods) start without mise's PATH; `env bb` must still resolve.
  (link (data "mise" "installs" "babashka" "latest" "bb") :to (bin "bb"))
  (mise "clj-kondo")
  (mise "github:weavejester/cljfmt")
  (mise "github:clojure-lsp/clojure-lsp")
  (mise "shellcheck")
  (mise "shfmt")
  (on :linux (systemd/systemd-enable (ctx) {:user? true} "podman.socket"))
  (on :macos (macos-podman-step)))

(defn- git-identity-step [desc key prompt]
  (step desc
    :when (str/blank? (out "git" "config" "--global" key))
    :interactive true
    (sh "bash" "-c" "read -r -p \"$1\" value && git config --global \"$2\" \"$value\""
        "bash" (str "  -> Enter your " prompt " for Git: ") key)))

(defn- migrate-gitconfig-step []
  (let [old (home ".gitconfig")
        target-dir (home ".config" "git")
        target (fs/path target-dir "config")]
    (step (str "Move Existing Git Config to " target-dir)
      :when (fs/regular-file? old)
      (fs/create-dirs target-dir)
      (fs/move old target {:replace-existing true})
      true)))

(defn- omnisharp-step []
  (let [os-target (case (:os (ctx))
                    "linux" "linux"
                    "darwin" "osx"
                    (throw (ex-info "Unsupported OS for OmniSharp" {:os (:os (ctx))})))
        machine (or (:arch (ctx)) (os/arch))
        arch-target (case machine
                      ("x86_64" "amd64") "x64"
                      ("aarch64" "arm64") "arm64"
                      (throw (ex-info "Unsupported architecture for OmniSharp" {:arch machine})))
        url (str "https://github.com/OmniSharp/omnisharp-roslyn/releases/latest/download/omnisharp-"
                 os-target "-" arch-target ".tar.gz")
        dest-dir (data "omnisharp")
        bin-dir (bin)
        omnisharp-bin (fs/path dest-dir "OmniSharp")
        links [(bin "omnisharp") (bin "OmniSharp")]]
    (step "Install or update OmniSharp language server"
      (fs/with-temp-dir [tmp {:prefix "omnisharp-"}]
        (let [archive (fs/path tmp "omnisharp.tar.gz")
              downloaded (sh {:out (fs/file archive)} "curl" "-sSL" url)]
          (if-not (zero? downloaded)
            downloaded
            (do
              (fs/create-dirs dest-dir)
              (fs/create-dirs bin-dir)
              (let [extracted (sh {:out :inherit}
                                  "tar" "-xzf" (str archive) "-C" (str dest-dir))]
                (if-not (zero? extracted)
                  extracted
                  (do
                    (fs/set-posix-file-permissions omnisharp-bin "rwxr-xr-x")
                    (when (fs/executable? omnisharp-bin)
                      (doseq [link-path links]
                        (fs/delete-if-exists link-path)
                        (fs/create-sym-link link-path omnisharp-bin)))
                    0))))))))))

(defn- npm-typescript-step []
  (step "Install typescript-language-server (npm)"
    :unless (which "typescript-language-server")
    (sh "npm" "install" "-g" "typescript-language-server" "typescript")))

(defn- current-elixir-path []
  (home ".local/share/mise/current-elixir"))

(defn- link-current-elixir-step []
  (step "Link mise's current Elixir"
    (let [target (system/command-output ["mise" "where" "elixir"] str/trim-newline)]
      (when (and (seq target) (fs/directory? target))
        (run-now! (link target :to (current-elixir-path)))))))

(defn- retire-elixir-hook-step []
  (let [dest (fs/absolutize (config "elixir_ls" "setup.sh"))
        source (fs/normalize (fs/absolutize (here "elixir_ls" "setup.sh")))]
    (step (str "Remove link " dest)
      :when (and (fs/sym-link? dest)
                 (= source (fs/normalize (fs/path (fs/parent dest) (fs/read-link dest)))))
      (sh "rm" "--" (str dest)))))

(defn- linux-elixir-runner-steps []
  (let [target (str (current-elixir-path))
        work "/home/runner/work/elixir"
        link-path (str (fs/path work "elixir"))]
    [(step "Create Elixir runner work directory"
       :unless (fs/directory? work)
       (sh "sudo" "mkdir" "-p" work))
     (step "Symlink Elixir runner path for elixir-ls"
       :unless (and (fs/sym-link? link-path)
                    (= target (some-> (fs/read-link link-path) str)))
       (sh "sudo" "ln" "-sfn" target link-path))]))

(defn- macos-podman-step []
  (step "Init Podman Machine"
    :unless (str/includes? (or (out "podman" "machine" "list") "") "podman-machine-default")
    (sh "mise" "exec" "podman" "--" "podman" "machine" "init")))
