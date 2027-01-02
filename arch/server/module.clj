(dot.module/defmodule arch.server
  {:os #{:linux}
   :needs [core/unix]
   :after [core/zsh]
   :packages ["tailscale" "openssh" "tmux" "yazi" "btop" "micro"
              "deno" "curl" "jq"]
   :require [[babashka.fs :as fs]
             [cheshire.core :as json]
             [clojure.string :as str]
             [dot.link :as link]
             [dot.os :as os]
             [dot.systemd :as systemd]]})

(declare configure-tailscale! tailscale-up! kernel-steps submodule-step)

;; What the installer leaves to be linked by hand. See README.md.
(dot.module/checks
 {:desc "Link bin/svc into ~/.local/bin (README.md, Service standard)"
  :ok (link/linked? (here "bin") "svc" (bin))}
 {:desc "Link services/caddy/caddy.container into ~/.config/containers/systemd (services/caddy/README.md)"
  :ok (link/linked? (here "services" "caddy") "caddy.container" (config "containers" "systemd"))}
 {:desc "Link services/cloudflared/cloudflared.service into ~/.config/systemd/user (services/cloudflared/README.md)"
  :ok (link/linked? (here "services" "cloudflared") "cloudflared.service" (units))})

(install
  (let [lid-source (str (here "10-server-lid.conf"))
        lid-target "/etc/systemd/logind.conf.d/10-server-lid.conf"
        maint (here "maint_console")]
    [(systemd/systemd-enable (ctx) "tailscaled")
     (step "Sync or authenticate Tailscale (operator and SSH)"
       :interactive true
       (configure-tailscale!))
     (systemd/systemd-enable (ctx) "sshd")
     (step "Install logind server power config"
       :unless (ok? "cmp" "-s" lid-source lid-target)
       (sh "sudo" "install" "-Dm644" lid-source lid-target))
     (systemd/systemd-reload (ctx) {} "systemd-logind")
     (kernel-steps)
     (submodule-step "network" "Cloudflare DDNS, WAN check"
                     "cloudflare-ddns" ["cloudflare-ddns.ts=cloudflare-ddns" "wan-check"])
     (submodule-step "healthguard" "Restart unhealthy labelled containers"
                     "healthguard" ["healthguard"])
     (link "maint_console/bin/maint" :into (bin))
     (shell-links "maint_console" maint)]))

(defn- configure-tailscale! []
  (let [operator (or (not-empty (os/env (ctx) "SUDO_USER"))
                     (not-empty (os/env (ctx) "USER"))
                     (System/getProperty "user.name"))
        flags [(str "--operator=" operator) "--ssh"]]
    (if (ok? "tailscale" "status")
      (let [prefs (some-> (out "tailscale" "debug" "prefs") json/parse-string)]
        (when-not (and (= operator (get prefs "OperatorUser"))
                       (true? (get prefs "RunSSH")))
          (sh-interactive "sudo" "tailscale" "set" flags)))
      (let [args (conj (into ["sudo" "tailscale" "up"] flags)
                       (str "--hostname=" (:host (ctx))))]
        (tailscale-up! args (not-empty (os/env (ctx) "TAILSCALE_AUTHKEY")))))))

(defn- tailscale-up!
  "Hand the auth key over in a private temp file: argv is visible to every user in ps."
  [args auth-key]
  (if-not auth-key
    (sh-interactive args)
    (let [file (fs/create-temp-file {:prefix "ts-authkey" :posix-file-permissions "rw-------"})]
      (try
        (spit (fs/file file) auth-key)
        (sh-interactive (conj args (str "--auth-key=file:" file)))
        (finally (fs/delete-if-exists file))))))

(defn- kernel-steps []
  (let [path "/etc/kernel/cmdline"]
    (step "Add consoleblank=60 to /etc/kernel/cmdline and regenerate UKI initramfs"
      :when (and (fs/regular-file? path)
                 (not (str/includes? (slurp path) "consoleblank=")))
      (let [exit (sh-interactive "sudo" "sed" "-i" "s/$/ consoleblank=60/" path)]
        (if (zero? exit)
          (sh-interactive "sudo" "mkinitcpio" "-P")
          exit)))))

(defn- submodule-step [name label user-unit scripts]
  (let [src (here name)
        user-units [(str user-unit ".service") (str user-unit ".timer")]
        ready? #(and (every? (fn [entry] (link/linked? src entry (bin))) scripts)
                     (every? (fn [entry] (link/linked? src entry (units))) user-units))
        desc (str "Install " name " submodule (" label ")")]
    (step desc
      :interactive true
      :unless (ready?)
      :ask {:id (str "server-" name) :default false :question (str desc "?")}
      (run-now! [(apply link/link-files src (bin) scripts)
                 (apply link/link-files src (units) user-units)
                 (systemd/systemd-reload (ctx) {:user? true})]))))
