(ns dot.pkg
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]))

(declare translations manager package-kind unscoped eligible? install-commands install-packages!)

(defn brew-executable
  "Find brew even when a fresh installation has not yet been added to PATH."
  []
  (or (some #(when (fs/executable? %) %) ["/opt/homebrew/bin/brew" "/usr/local/bin/brew"])
      (some-> (exec/which "brew") str)))

(defn pkg-installed? [ctx pkg]
  (let [[kind name] (package-kind pkg)]
    (case (manager ctx)
      "arch" (exec/probe-ok? ["pacman" "-Qq" name])
      "macos" (exec/probe-ok? [(brew-executable) "ls" (if (= kind "cask") "--cask" "--formula") name])
      ("ubuntu" "debian") (let [result (exec/probe ["dpkg" "-l" name] :string)]
                            (boolean (and result (zero? (:exit result))
                                          (re-find #"(?m)^[a-z]i +" (:out result)))))
      (boolean (exec/which name)))))

(defn require-pkgs [ctx & pkgs]
  (let [distro (manager ctx)
        alt (translations distro)
        pkgs (into [] (comp (keep #(unscoped ctx %))
                            (map #(get alt % %))
                            (keep #(unscoped ctx %))
                            (filter #(eligible? distro %))
                            (distinct)) pkgs)]
    (if (seq pkgs)
      [{:desc (str "Install packages: " (str/join " " (map (comp second package-kind) pkgs)))
        :skip-if (fn [_] (every? #(pkg-installed? ctx %) pkgs))
        :fn (fn [run-ctx]
              (when-let [missing (seq (remove #(pkg-installed? ctx %) pkgs))]
                (reduce (fn [_ cmd]
                          (let [exit (install-packages! run-ctx cmd)]
                            (if (zero? exit) exit (reduced exit))))
                        0 (install-commands distro missing))))}]
      [])))

(defn require-custom [ctx {:keys [cmd-check desc os]} & cmd]
  (if (and (seq cmd) (or (not (seq os)) (os/is-os ctx os)))
    [(cond-> {:desc (or desc (str "Install " (or cmd-check "custom package"))) :cmd (vec cmd)}
       (seq cmd-check) (assoc :skip-if (fn [_] (boolean (exec/which cmd-check)))))]
    []))

(defn install-or-update
  "Build an installer step. When installed? succeeds, update-fn receives the run context
   in place of update-cmd."
  [ctx {:keys [label installed? update-fn update-cmd install-cmd remote-script? extra-env]}]
  {:desc (str "Install or update " label)
   :fn (fn [run-ctx]
         (cond
           (and (or update-fn update-cmd) (installed? (if update-fn run-ctx ctx)))
           (if update-fn (update-fn run-ctx) (exec/run-command! run-ctx update-cmd {}))

           remote-script?
           (let [[url & args] install-cmd
                 {:keys [exit out]} @(proc/process {:cmd ["curl" "-fsSL" url]
                                                    :out :string :err :inherit})]
             (if (zero? exit)
               (exec/run-command! run-ctx (into ["sh" "-s" "--"] args)
                                  (cond-> {:in out} extra-env (assoc :extra-env extra-env)))
               exit))

           :else (exec/run-command! run-ctx install-cmd {})))})

(defn mise-install-step [tool version]
  (let [spec (str tool "@" version)]
    (cond-> {:desc (str "Install " spec " through mise")
             :cmd ["mise" "use" "--global" spec]}
      (re-matches #"\d+\.\d+\.\d+" version)
      (assoc :skip-if (fn [_] (exec/probe-ok? ["mise" "where" spec]))))))

(defn uv-tool-step [tool]
  {:desc (str "Install or update " tool " (uv)")
   :cmd ["uv" "tool" "install" "--upgrade" tool]})

(defn dotnet-tool-step [{:keys [dirs] :as ctx} tool]
  (let [cli-home (os/env ctx "DOTNET_CLI_HOME")
        home (or (not-empty cli-home) (str (fs/path (:data dirs) "dotnet")))
        executable (fs/path home ".dotnet" "tools" tool)]
    (into [{:desc (str "Install or update " tool " via dotnet tool")
            :fn (fn [ctx]
                  (exec/run-command! ctx ["dotnet" "tool" (if (fs/executable? executable) "update" "install")
                                          "--global" tool]
                                     {:extra-env {"DOTNET_CLI_HOME" home}}))}]
          (link/link-file executable (fs/path (:bin dirs) tool)))))

(def ^:private translations
  (let [apt {"fd" "fd-find"
             "openssl" "libssl-dev"
             "pkgconf" "pkg-config"
             "wxwidgets" "libwxgtk3.0-gtk3-dev"
             "libffi" "libffi-dev"
             "unixodbc" "unixodbc-dev"}]
    {"ubuntu" apt
     "debian" apt
     "macos" {"symbols-nerd-font" "cask:font-symbols-only-nerd-font"
              "jetbrains-mono" "cask:font-jetbrains-mono"
              "victor-mono" "cask:font-victor-mono"}
     "arch" {"symbols-nerd-font" "ttf-nerd-fonts-symbols-mono"
             "jetbrains-mono" "ttf-jetbrains-mono"
             "victor-mono" "aur:ttf-victor-mono"}}))

(defn- manager [{:keys [distro] :as ctx}]
  (if (os/is-os ctx "macos") "macos" distro))

(defn- package-kind [pkg]
  (let [[prefix name] (str/split pkg #":" 2)]
    (if (and name (#{"aur" "cask"} prefix)) [prefix name] [nil pkg])))

(defn- unscoped [ctx pkg]
  (let [[prefix name] (str/split pkg #":" 2)]
    (if (and name (#{"macos" "arch" "ubuntu" "debian" "linux"} prefix))
      (when (os/is-os ctx prefix) name)
      pkg)))

(defn- eligible? [distro pkg]
  (case (first (package-kind pkg))
    "aur" (= distro "arch")
    "cask" (= distro "macos")
    true))

(defn- install-commands [distro pkgs]
  (let [groups (group-by first (map package-kind pkgs))
        command (fn [argv kind] (when-let [entries (seq (groups kind))]
                                  (into argv (map second) entries)))]
    (keep identity
          (case distro
            "arch" [(command ["sudo" "pacman" "-S" "--needed" "--noconfirm"] nil)
                    (command ["yay" "-S" "--needed" "--noconfirm"] "aur")]
            "macos" (let [brew (or (brew-executable) "brew")]
                      ;; Casks first: formulae such as sshfs-mac require the macfuse cask.
                      [(command [brew "install" "--cask"] "cask") (command [brew "install"] nil)])
            ("ubuntu" "debian") [(command ["sudo" "apt-get" "install" "-y"] nil)]
            (throw (ex-info (str "No package manager defined for distro: " distro) {:distro distro}))))))

(defn- install-packages! [ctx cmd]
  (let [aur? (= "yay" (first cmd))
        cmd (if (and aur? (not (exec/tty-input?))) (into ["yay" "--sudoflags" "-n"] (next cmd)) cmd)]
    (exec/run-command! ctx cmd {:elevated? aur?})))
