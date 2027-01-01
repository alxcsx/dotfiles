(dot.module/defmodule arch.desktop
  {:os #{:linux}
   :needs [core/unix extra/kitty]
   :packages ["hyprland" "fennel" "uwsm" "hyprpolkitagent"
              "xdg-desktop-portal-hyprland" "xdg-desktop-portal-gtk"
              "grim" "slurp" "wl-clipboard" "satty" "playerctl" "mpv"
              "mpv-mpris" "yt-dlp" "gnome-keyring" "glib2" "nemo"
              "adw-gtk-theme" "dunst" "networkmanager-l2tp" "strongswan"
              "aur:noctalia-git" "aur:zen-browser-bin"]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.link :as link]
             [dot.os :as os]
             [dot.systemd :as systemd]
             [dot.ui :as ui]]})

(declare hypr-links checked! stage-lua! publish-lua! hypr-build! video-mimes)

(install
  (let [base (here "hypr")
        overlay (host-file "hypr")
        hypr (config "hypr")
        template (host-file "noctalia-settings.toml")
        settings (state-home "noctalia" "settings.toml")]
    [(step "Configure optional OpenSSH server"
       :interactive true
       :unless (ok? "systemctl" "is-enabled" "--quiet" "sshd")
       (when (ui/ask-yn (ctx) "Configure the OpenSSH server (install openssh, enable and start sshd)?" :n)
         (run-now! (packages "openssh") (systemd/systemd-enable (ctx) "sshd"))))
     (hypr-links base hypr)
     (link-tree "noctalia" (config "noctalia"))
     (link-tree "satty" (config "satty"))
     (link-tree "fontconfig" (config "fontconfig"))
     (link-tree "mpv" (config "mpv"))
     (step "Build Hyprland config (Fennel to Lua)"
       (hypr-build! (config) base overlay))
     (hypr-links overlay hypr)
     (step "Reload Hyprland config"
       :when (and (seq (os/env (ctx) "HYPRLAND_INSTANCE_SIGNATURE"))
                  (which "hyprctl"))
       (sh "hyprctl" "reload"))
     (when template
       (step (str "Seed Noctalia settings for " (:host (ctx)))
         :unless (fs/regular-file? settings)
         (fs/create-dirs (fs/parent settings))
         (spit (str settings) (str/replace (slurp template) "{{HOME}}" (str (home))))))
     (link/remove-stale-links (fs/path hypr "events.lua"))
     (link/remove-link-if (bin "noctalia-sync"))
     (step "Disable the old noctalia-sync.path watcher"
       :when (or (systemd/unit-active? (ctx) {:user? true} "noctalia-sync.path")
                 (systemd/unit-enabled? (ctx) {:user? true} "noctalia-sync.path"))
       (sh "systemctl" "--user" "disable" "--now" "noctalia-sync.path"))
     (link/remove-link-if (units "noctalia-sync.path"))
     (link/remove-link-if (units "noctalia-sync.service"))
     (link-tree "environment.d" (config "environment.d"))
     (link "XCompose" :to (home ".XCompose") :desc "Link XCompose")
     (link "applications/discord.desktop" :into (data "applications") :desc "Link Discord launcher")
     (step "Set mpv as default video player"
       :when (and (which "xdg-mime") (fs/regular-file? "/usr/share/applications/mpv.desktop"))
       :unless (every? #(= "mpv.desktop" (out "xdg-mime" "query" "default" %)) video-mimes)
       (sh "xdg-mime" "default" "mpv.desktop" video-mimes))
     (step "Set Nemo as default directory handler"
       :when (and (which "xdg-mime") (fs/regular-file? "/usr/share/applications/nemo.desktop"))
       :unless (= "nemo.desktop" (out "xdg-mime" "query" "default" "inode/directory"))
       (sh "xdg-mime" "default" "nemo.desktop" "inode/directory"))
     (systemd/systemd-reload (ctx) {:user? true})]))

(defn- hypr-links [source dest]
  (when source
    (mapcat #(link % :to (fs/path dest (fs/relativize source %)))
            (remove #(str/ends-with? (str %) ".fnl") (link/files-under source)))))

(defn- checked! [label source opts & args]
  (try
    (when-not (zero? (apply sh (assoc opts :err :inherit) args))
      (throw (ex-info "Command exited unsuccessfully" {})))
    (catch Exception e
      (throw (ex-info (str label ": " source) {:file (str source)} e)))))

(defn- stage-lua! [build sources fennel checker]
  (doseq [dir sources
          :let [dir (fs/absolutize dir)]
          src (link/files-under dir)
          :when (and (str/ends-with? (str src) ".fnl") (not= "macros.fnl" (str (fs/file-name src))))]
    (let [rel (str (fs/relativize dir src))
          out (fs/path build (str/replace rel #"\.fnl$" ".lua"))]
      (fs/create-dirs (fs/parent out))
      (checked! "Fennel compile failed" src
                {:dir (str dir) :out (fs/file out)}
                fennel "--correlate" "--compile" (str src))
      (checked! "Lua syntax check failed" src
                {:out :discard}
                checker (str out)))))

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

(defn- hypr-build! [config-dir base overlay]
  (let [fennel (or (fs/which "fennel") (throw (ex-info "fennel not found; cannot build Hyprland config" {})))
        checker (if-let [luajit (fs/which "luajit")]
                  [(str luajit) "-bl"]
                  (if-let [luac (fs/which "luac")]
                    [(str luac) "-p"]
                    (throw (ex-info "Need luajit or luac to syntax-check Hyprland config" {}))))]
    (fs/create-dirs config-dir)
    (let [build (fs/create-temp-dir {:dir config-dir :prefix ".hypr-build."})
          keep-build? (volatile! false)]
      (try
        (let [staging (fs/create-dirs (fs/path build "lua"))]
          (stage-lua! staging (cond-> [base] overlay (conj overlay)) fennel checker)
          (publish-lua! build (fs/path config-dir "hypr")))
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
