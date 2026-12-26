(dot.module/defmodule arch-server
  {:os #{:linux}
   :needs [unix_base]
   :after [zsh]
   :packages ["tailscale" "openssh" "tmux" "yazi" "btop" "micro"
              "deno" "curl" "jq" "restic" "rclone" "btrfs-progs"]
   :require [[babashka.fs :as fs]
             [cheshire.core :as json]
             [clojure.string :as str]
             [dot.link :as link]
             [dot.os :as os]
             [dot.systemd :as systemd]
             [dot.ui :as ui]]})

(declare configure-tailscale! kernel-steps optional-links submodule-step static-sites-steps)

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
     (submodule-step "network" "Cloudflare DDNS, WAN check, file share"
                     "cloudflare-ddns" ["cloudflare-ddns.ts=cloudflare-ddns" "wan-check" "share"])
     (submodule-step "healthguard" "Restart unhealthy labelled containers"
                     "healthguard" ["healthguard"])
     (submodule-step "backup" "Restic off-site backup, btrfs snapshots, weekly scan"
                     "backup" ["backup.sh" "btrfs-snapshot.sh" "maintenance-scan.sh"])
     (static-sites-steps)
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
        (sh-interactive
         (if-let [key (not-empty (os/env (ctx) "TAILSCALE_AUTHKEY"))]
           (conj args (str "--auth-key=" key))
           args))))))

(defn- kernel-steps []
  (let [path "/etc/kernel/cmdline"]
    (step "Add consoleblank=60 to /etc/kernel/cmdline and regenerate UKI initramfs"
      :when (and (fs/regular-file? path)
                 (not (str/includes? (slurp path) "consoleblank=")))
      (let [exit (sh-interactive "sudo" "sed" "-i" "s/$/ consoleblank=60/" path)]
        (if (zero? exit)
          (sh-interactive "sudo" "mkinitcpio" "-P")
          exit)))))

(defn- optional-links [name label ready? steps-fn]
  (step (str "Install " name " submodule (" label ")")
    :interactive true
    :unless (ready?)
    (when (ui/ask-yn (ctx) (str "Install " name " submodule (" label ")?") :n)
      (run-now! (steps-fn)))))

(defn- submodule-step [name label user-unit scripts]
  (let [src (here name)
        user-units [(str user-unit ".service") (str user-unit ".timer")]
        ready? #(and (every? (fn [entry] (link/linked? src entry (bin))) scripts)
                     (every? (fn [entry] (link/linked? src entry (units))) user-units))]
    (optional-links name label ready?
                    (fn []
                      [(apply link/link-files src (bin) scripts)
                       (apply link/link-files src (units) user-units)
                       (systemd/systemd-reload (ctx) {:user? true})]))))

(defn- static-sites-steps []
  (let [quadlets (->> (fs/glob (here "static-sites") "*.container")
                      (filter fs/regular-file?) sort)
        dest (config "containers" "systemd")
        env-file (config "static-sites" "env")
        ready? #(and (seq quadlets)
                     (every? (fn [file] (link/linked? (fs/parent file) (str (fs/file-name file)) dest)) quadlets))]
    [(optional-links "static-sites" "Caddy + File Browser Quadlets" ready?
                     (fn []
                       [(mapv #(link % :to (fs/path dest (fs/file-name %))) quadlets)
                        (systemd/systemd-reload (ctx) {:user? true})]))
     (step "Configure STATIC_SITES_DOMAIN for static-sites"
       :interactive true
       :unless (fs/regular-file? env-file)
       :when (ready?)
       (if-let [domain (not-empty (ui/ask-input (ctx) "Static sites domain (sites served at <name>.<domain>)" ""))]
         (do
           (fs/create-dirs (fs/parent env-file))
           (fs/create-file env-file {:posix-file-permissions "rw-------"})
           (spit (str env-file) (str "STATIC_SITES_DOMAIN=" domain "\n")))
         (binding [*out* *err*]
           (println (str "Create " env-file " with STATIC_SITES_DOMAIN=<domain>; "
                         "static-sites.service will not start without it")))))]))
