(require :monitors)
(require :input)
(require :visuals)
(require :workspace)
(local c (require :constants))

;; -------------------------------
;; ----       AUTOSTART       ----
;; -------------------------------

(hl.on "hyprland.start"
       (fn []
         (each [_ cmd
                (ipairs ["dbus-update-activation-environment --systemd --all"
                         "gsettings set org.gnome.desktop.interface color-scheme 'prefer-dark'"
                         "gsettings set org.gnome.desktop.interface gtk-theme 'adw-gtk3-dark'"
                         "gsettings set org.gnome.desktop.interface font-antialiasing 'rgba'"
                         "gsettings set org.gnome.desktop.interface font-hinting 'slight'"
                         "gsettings set org.gnome.desktop.interface font-rgba-order 'rgb'"
                         "gnome-keyring-daemon --start --components=secrets"])]
           (hl.exec_cmd cmd))
         (hl.exec_cmd "noctalia")))

;; -------------------------------
;; ---- ENVIRONMENT VARIABLES ----
;; -------------------------------

(hl.env "XDG_CURRENT_DESKTOP" "Hyprland")
(hl.env "XDG_SESSION_DESKTOP" "Hyprland")

(hl.env "XCURSOR_SIZE" "18")
(hl.env "HYPRCURSOR_SIZE" "18")
(hl.env "GDK_BACKEND" "wayland")
(hl.env "QT_QPA_PLATFORM" "wayland")
(hl.env "QT_QPA_PLATFORMTHEME" "qt6ct")

;; -------------------------------
;; ----         MISC          ----
;; -------------------------------

(hl.config
  {:misc {:force_default_wallpaper 0
          :disable_hyprland_logo true
          ;; single-shot: persistent (2) yanks every new window, including X11 mode-less
          ;; popups, back to the workspace the process was launched from.
          :initial_workspace_tracking 1
          :initial_workspace_token_timeout 60
          :mouse_move_enables_dpms true
          :key_press_enables_dpms true}
   :render {:cm_auto_hdr 0} ; Prevent auto-switching to HDR/wide-gamut on fullscreen video (causes 10-bit warning & bad image on 8-bit/SDR)
   :xwayland {:force_zero_scaling true}})

(require :rules)

;; For Noctalia Color templates
(local noctalia (require :noctalia))
(noctalia.apply_theme)
