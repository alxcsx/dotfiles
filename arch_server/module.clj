(ns dot.mod.arch-server
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.system :as system]
            [dot.systemd :as systemd]
            [dot.ui :as ui]))

(declare configure-tailscale! kernel-steps optional-links submodule-step static-sites-steps)

(defn- install-steps [{:keys [module-dir dirs] :as ctx}]
  (let [lid-source (str (fs/path module-dir "10-server-lid.conf"))
        lid-target "/etc/systemd/logind.conf.d/10-server-lid.conf"
        maint (fs/path module-dir "maint_console")]
    (into []
          cat
          [[(systemd/systemd-enable ctx "tailscaled")
            {:desc "Sync or authenticate Tailscale (operator and SSH)"
             :interactive true :fn configure-tailscale!}
            (systemd/systemd-enable ctx "sshd")
            {:desc "Install logind server power config"
             :skip-if (fn [_] (exec/probe-ok? ["cmp" "-s" lid-source lid-target]))
             :cmd ["sudo" "install" "-Dm644" lid-source lid-target]}
            (systemd/systemd-reload ctx {} "systemd-logind")
            (kernel-steps)
            (submodule-step ctx "network" "Cloudflare DDNS, WAN check, file share"
                            "cloudflare-ddns" ["cloudflare-ddns.ts=cloudflare-ddns" "wan-check" "share"])
            (submodule-step ctx "backup" "Restic off-site backup, btrfs snapshots, weekly scan"
                            "backup" ["backup.sh" "btrfs-snapshot.sh" "maintenance-scan.sh"])]
           (static-sites-steps ctx)
           (link/link-files (fs/path maint "bin") (:bin dirs) "maint")
           (link/link-shell-module ctx "maint_console" maint)])))

(defn- configure-tailscale! [{:keys [host] :as ctx}]
  (let [operator (or (not-empty (os/env ctx "SUDO_USER")) (not-empty (os/env ctx "USER"))
                     (System/getProperty "user.name"))
        flags [(str "--operator=" operator) "--ssh"]]
    (if (exec/probe-ok? ["tailscale" "status"])
      (let [prefs (some-> (system/command-output ["tailscale" "debug" "prefs"] identity) json/parse-string)]
        (when-not (and (= operator (get prefs "OperatorUser")) (true? (get prefs "RunSSH")))
          (exec/run! (into ["sudo" "tailscale" "set"] flags) {:in :inherit :out :inherit})))
      (let [args (conj (into ["sudo" "tailscale" "up"] flags) (str "--hostname=" host))]
        (exec/run! (if-let [key (not-empty (os/env ctx "TAILSCALE_AUTHKEY"))]
                     (conj args (str "--auth-key=" key))
                     args)
                   {:in :inherit :out :inherit})))))

(defn- optional-links [name label ready? steps]
  {:desc (str "Install " name " submodule (" label ")")
   :interactive true
   :skip-if (fn [_] (ready?))
   :fn (fn [ctx]
         (when (ui/ask-yn ctx (str "Install " name " submodule (" label ")?") :n)
           (:exit (step/run-steps! :run ctx (steps ctx))))) })

(defn- kernel-steps []
  (let [path "/etc/kernel/cmdline"]
    {:desc "Add consoleblank=60 to /etc/kernel/cmdline and regenerate UKI initramfs"
     :run-if (fn [_] (and (fs/regular-file? path)
                          (not (str/includes? (slurp path) "consoleblank="))))
     :fn (fn [_]
           (let [exit (exec/run! ["sudo" "sed" "-i" "s/$/ consoleblank=60/" path]
                                 {:in :inherit :out :inherit})]
             (if (zero? exit) (exec/run! ["sudo" "mkinitcpio" "-P"] {:in :inherit :out :inherit}) exit)))}))

(defn- submodule-step [{:keys [module-dir dirs]} name label user-unit scripts]
  (let [src (fs/path module-dir name)
        {:keys [bin units]} dirs
        user-units [(str user-unit ".service") (str user-unit ".timer")]
        ready? #(and (every? (fn [entry] (link/linked? src entry bin)) scripts)
                     (every? (fn [entry] (link/linked? src entry units)) user-units))]
    (optional-links name label ready?
                    (fn [ctx]
                      (-> (apply link/link-files src bin scripts)
                          (into (apply link/link-files src units user-units))
                          (conj (systemd/systemd-reload ctx {:user? true})))))))

(defn- static-sites-steps [{:keys [module-dir dirs]}]
  (let [config (:config dirs)
        quadlets (->> (fs/glob (fs/path module-dir "static-sites") "*.container")
                      (filter fs/regular-file?) sort)
        dest (fs/path config "containers" "systemd")
        env-file (fs/path config "static-sites" "env")
        ready? #(and (seq quadlets)
                     (every? (fn [file] (link/linked? (fs/parent file) (str (fs/file-name file)) dest)) quadlets))]
    [(optional-links "static-sites" "Caddy + File Browser Quadlets" ready?
                     (fn [ctx]
                       (conj (into [] (mapcat #(link/link-file % (fs/path dest (fs/file-name %)))) quadlets)
                             (systemd/systemd-reload ctx {:user? true}))))
     {:desc "Configure STATIC_SITES_DOMAIN for static-sites"
      :interactive true
      :skip-if (fn [_] (fs/regular-file? env-file))
      :run-if (fn [_] (ready?))
      :fn (fn [ctx]
            (if-let [domain (not-empty (ui/ask-input ctx "Static sites domain (sites served at <name>.<domain>)" ""))]
              (do
                (fs/create-dirs (fs/parent env-file))
                (fs/create-file env-file {:posix-file-permissions "rw-------"})
                (spit (str env-file) (str "STATIC_SITES_DOMAIN=" domain "\n")))
              (binding [*out* *err*]
                (println (str "Create " env-file " with STATIC_SITES_DOMAIN=<domain>; "
                              "static-sites.service will not start without it")))))}]))

{:depends ["unix_base" "~zsh"]
 :os ["linux"]
 :requires (fn [ctx]
             (pkg/require-pkgs ctx "tailscale" "openssh" "tmux" "yazi" "btop" "micro"
                               "deno" "curl" "jq" "restic" "rclone" "btrfs-progs"))
 :install install-steps}
