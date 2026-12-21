(ns dot.mod.arch-desktop
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.system :as system]
            [dot.systemd :as systemd]
            [dot.ui :as ui]))

(declare fennel? hypr-links checked! stage-lua! publish-lua! hypr-build! video-mimes)

(defn- install-steps [{:keys [module-dir dirs host] :as ctx}]
  (let [{:keys [config home bin units state-home]} dirs
        base (fs/path module-dir "hypr")
        overlay (system/host-file ctx module-dir "hypr")
        hypr (fs/path config "hypr")
        template (system/host-file ctx module-dir "noctalia-settings.toml")
        settings (fs/path state-home "noctalia" "settings.toml")]
    (into []
          cat
          [[{:desc "Configure optional OpenSSH server"
             :interactive true
             :skip-if (fn [_] (exec/probe-ok? ["systemctl" "is-enabled" "--quiet" "sshd"]))
             :fn (fn [ctx]
                   (when (ui/ask-yn ctx "Configure the OpenSSH server (install openssh, enable and start sshd)?" :n)
                     (:exit (step/run-steps! :run (assoc ctx :halt? true)
                                             (conj (pkg/require-pkgs ctx "openssh")
                                                   (systemd/systemd-enable ctx "sshd"))))))}]
           (hypr-links base hypr)
           (mapcat #(link/link-dir-content (fs/path module-dir %) (fs/path config %))
                   ["noctalia" "satty" "fontconfig" "mpv"])
           [{:desc "Build Hyprland config (Fennel to Lua)"
             :fn (fn [_] (hypr-build! config base overlay))}]
           (hypr-links overlay hypr)
           [{:desc "Reload Hyprland config"
             :run-if (fn [ctx]
                       (and (seq (os/env ctx "HYPRLAND_INSTANCE_SIGNATURE"))
                            (fs/which "hyprctl")))
             :cmd ["hyprctl" "reload"]}]
           (when template
             [{:desc (str "Seed Noctalia settings for " host)
               :skip-if (fn [_] (fs/regular-file? settings))
               :fn (fn [_]
                     (fs/create-dirs (fs/parent settings))
                     (spit (str settings) (str/replace (slurp template) "{{HOME}}" home)))}])
           [(link/remove-stale-links (fs/path hypr "events.lua"))
            (link/remove-link-if (fs/path bin "noctalia-sync"))
            {:desc "Disable the old noctalia-sync.path watcher"
             :run-if (fn [ctx]
                       (or (systemd/unit-active? ctx {:user? true} "noctalia-sync.path")
                           (systemd/unit-enabled? ctx {:user? true} "noctalia-sync.path")))
             :cmd ["systemctl" "--user" "disable" "--now" "noctalia-sync.path"]}
            (link/remove-link-if (fs/path units "noctalia-sync.path"))
            (link/remove-link-if (fs/path units "noctalia-sync.service"))]
           (link/link-dir-content (fs/path module-dir "environment.d") (fs/path config "environment.d"))
           (link/link-file {:desc "Link XCompose"} (fs/path module-dir "XCompose") (fs/path home ".XCompose"))
           [{:desc "Set mpv as default video player"
             :run-if (fn [_] (and (fs/which "xdg-mime") (fs/regular-file? "/usr/share/applications/mpv.desktop")))
             :skip-if (fn [_] (every? #(= "mpv.desktop" (system/command-output ["xdg-mime" "query" "default" %])) video-mimes))
             :cmd (into ["xdg-mime" "default" "mpv.desktop"] video-mimes)}
            (systemd/systemd-reload ctx {:user? true})]])))

(defn- fennel? [path]
  (str/ends-with? (str path) ".fnl"))

(defn- hypr-links [source dest]
  (when source
    (into [] (comp (remove fennel?)
                   (mapcat #(link/link-file % (fs/path dest (fs/relativize source %)))))
          (link/files-under source))))

(defn- checked! [label source options]
  (try
    (when-not (zero? (:exit @(proc/process options)))
      (throw (ex-info "Command exited unsuccessfully" {})))
    (catch Exception e
      (throw (ex-info (str label ": " source) {:file (str source)} e)))))

(defn- stage-lua! [build sources fennel checker]
  (doseq [dir sources
          :let [dir (fs/absolutize dir)]
          src (link/files-under dir)
          :when (and (fennel? src) (not= "macros.fnl" (str (fs/file-name src))))]
    (let [rel (str (fs/relativize dir src))
          out (fs/path build (str/replace rel #"\.fnl$" ".lua"))]
      (fs/create-dirs (fs/parent out))
      (checked! "Fennel compile failed" src
                {:cmd [(str fennel) "--correlate" "--compile" (str src)]
                 :dir (str dir) :out (fs/file out) :err :inherit})
      (checked! "Lua syntax check failed" src
                {:cmd (conj checker (str out)) :out :discard :err :inherit}))))

(defn- publish-lua! [build dest]
  (let [previous (fs/path build "previous")
        ;; Keep the old inodes available for rollback without disturbing live paths.
        outputs (mapv (fn [out]
                        (let [rel (fs/relativize (fs/path build "lua") out)
                              target (fs/path dest rel)
                              old (fs/path previous rel)]
                          (try
                            (fs/create-dirs (fs/parent target))
                            (when (fs/exists? target {:nofollow-links true})
                              (fs/create-dirs (fs/parent old))
                              (fs/create-link old target))
                            [out target old]
                            (catch Exception e
                              (throw (ex-info (str "Could not prepare compiled Hyprland file: " target)
                                              {:file (str target)} e))))))
                      (link/files-under (fs/path build "lua")))
        moved (volatile! [])]
    (doseq [[out target old] outputs]
      (try
        (fs/move out target {:atomic-move true :replace-existing true})
        (vswap! moved conj [target old])
        (catch Exception e
          (let [unrestored (reduce (fn [paths [target old]]
                                     (try
                                       (if (fs/exists? old {:nofollow-links true})
                                         (fs/move old target {:atomic-move true :replace-existing true})
                                         (fs/delete target))
                                       paths
                                       (catch Exception _ (conj paths (str target)))))
                                   [] (rseq @moved))]
            (throw (ex-info (str "Could not install compiled Hyprland file: " target
                                 (when (seq unrestored)
                                   (str "; could not restore " (str/join ", " unrestored)
                                        "; recovery files: " previous)))
                            {:file (str target) :keep-build? (boolean (seq unrestored))} e))))))))

(defn- hypr-build! [config base overlay]
  (let [fennel (or (fs/which "fennel") (throw (ex-info "fennel not found; cannot build Hyprland config" {})))
        checker (if-let [luajit (fs/which "luajit")]
                  [(str luajit) "-bl"]
                  (if-let [luac (fs/which "luac")]
                    [(str luac) "-p"]
                    (throw (ex-info "Need luajit or luac to syntax-check Hyprland config" {}))))]
    (fs/create-dirs config)
    (let [build (fs/create-temp-dir {:dir config :prefix ".hypr-build."})
          keep-build? (volatile! false)]
      (try
        (let [staging (fs/create-dirs (fs/path build "lua"))]
          (stage-lua! staging (cond-> [base] overlay (conj overlay)) fennel checker)
          (publish-lua! build (fs/path config "hypr")))
        (catch Exception e
          (vreset! keep-build? (:keep-build? (ex-data e)))
          (throw e))
        (finally
          (when-not @keep-build? (fs/delete-tree build)))))))

(def ^:private video-mimes
  ["video/mp4" "video/x-matroska" "video/mkv" "video/webm" "video/x-msvideo"
   "video/avi" "video/quicktime" "video/mpeg" "video/x-mpeg2" "video/x-mpeg3"
   "video/x-m4v" "video/ogg" "video/x-theora" "video/x-theora+ogg" "video/x-flv"
   "video/x-ms-wmv" "video/mp2t" "video/3gpp" "video/3gpp2" "application/x-matroska"])

{:depends ["unix_base" "kitty"]
 :os ["linux"]
 :requires (fn [ctx]
             (pkg/require-pkgs ctx "hyprland" "fennel" "uwsm" "hyprpolkitagent"
                               "xdg-desktop-portal-hyprland" "xdg-desktop-portal-gtk"
                               "grim" "slurp" "wl-clipboard" "satty" "playerctl" "mpv"
                               "mpv-mpris" "yt-dlp" "gnome-keyring" "glib2" "nemo"
                               "adw-gtk-theme" "dunst" "networkmanager-l2tp" "strongswan"
                               "aur:noctalia-git" "aur:zen-browser-bin"))
 :install install-steps}
