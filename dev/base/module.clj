;; What every machine gets: Git, containers, search tools and the everyday language toolchains.
(dot.module/defmodule dev.base
  {:after [core/zsh]
   :os #{:linux :macos}
   :packages ["git" "podman" "podman-compose" "direnv" "fd" "ripgrep"
              "openssl" "pkgconf" "xh" "bash-language-server"
              "arch:base-devel" ; mise builds lua from source
              "arch:libatomic"] ; node needs it
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.systemd :as systemd]
             [dot.ui :as ui]]})

(declare mise-step git-identity-step migrate-gitconfig-step npm-typescript-step macos-podman-step)

(install
  (git-identity-step "Set default Git name" "user.name" "git-name" "full name")
  (git-identity-step "Set global Git email" "user.email" "git-email" "email")
  (migrate-gitconfig-step)
  (mise-step)
  (mise "python")
  (mise "uv")
  (mise "ruff")
  (mise "node" "lts")
  (mise "deno")
  (mise "pnpm")
  (npm-typescript-step)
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

(defn- mise-step []
  (step "Install mise"
    :unless (which "mise")
    (sh "sh" "-c" "installer=$(curl -fsSL https://mise.run) && printf '%s\\n' \"$installer\" | sh")))

(defn- git-identity-step [desc key id prompt]
  (step desc
    :unless (not (str/blank? (out "git" "config" "--global" key)))
    :ask {:id id :question (str "Enter your " prompt " for Git") :default ""}
    (let [value (:answer (ctx))]
      (if (and (str/blank? value) (not (ui/console?)))
        false
        (sh "git" "config" "--global" key value)))))

(defn- migrate-gitconfig-step []
  (let [old (home ".gitconfig")
        target-dir (home ".config" "git")
        target (fs/path target-dir "config")]
    (step (str "Move Existing Git Config to " target-dir)
      ;; An existing target wins: git reads both files, so the old one stays where it is.
      :when (and (fs/regular-file? old) (not (fs/exists? target {:nofollow-links true})))
      (fs/create-dirs target-dir)
      (fs/move old target)
      true)))

(defn- npm-typescript-step []
  (step "Install typescript-language-server (npm)"
    :unless (which "typescript-language-server")
    (sh "npm" "install" "-g" "typescript-language-server" "typescript")))

(defn- macos-podman-step []
  (step "Init Podman Machine"
    :unless (str/includes? (or (out "podman" "machine" "list") "") "podman-machine-default")
    (sh "mise" "exec" "podman" "--" "podman" "machine" "init")))
