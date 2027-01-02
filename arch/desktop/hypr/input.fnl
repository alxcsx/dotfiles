(local c (require :constants))
(fn main-bind [key ...]
  (hl.bind (.. c.mainMod " + " key) ...))

(hl.env "LC_CTYPE" "pt_BR.UTF-8")

;; Both layouts loaded on every host; Alt+Shift cycles. First listed = boot
;; default. Per-machine order lives in hosts/<hostname>/arch/desktop/hypr/host.fnl
(local kb (or c.host.keyboard {:layout "us,br" :variant "intl,abnt2"}))

(hl.config
  {:input {:kb_layout kb.layout
           :kb_variant kb.variant
           :follow_mouse 1
           :touchpad {:natural_scroll true}}})

(hl.gesture
  {:fingers 3
   :direction "horizontal"
   :action "workspace"})

(main-bind "C" (hl.dsp.window.close))
(main-bind "V" (hl.dsp.window.float {:action "toggle"}))
(main-bind "J" (hl.dsp.layout "togglesplit")) ; dwindle only
(main-bind "P" (hl.dsp.window.pseudo))
;; Cycle xkb layouts (us-intl / pt-abnt2) on all keyboards at once. Not xkb's
;; grp:alt_shift_toggle: it switches only the pressed device, so they drift apart
(local cycle-layout (hl.dsp.exec_cmd (.. c.ipc "keyboard-layout-cycle")))
(main-bind "SHIFT + P" cycle-layout)
;; One bind per press order
(each [_ keys (ipairs ["ALT + SHIFT_L" "SHIFT + ALT_L"])]
  (hl.bind keys cycle-layout {:locked true :non_consuming true}))
(main-bind "F" (hl.dsp.window.fullscreen))
(main-bind "SHIFT + M" (hl.dsp.exec_cmd "command -v hyprshutdown >/dev/null 2>&1 && hyprshutdown || hyprctl dispatch exit"))

(main-bind "T" (hl.dsp.exec_cmd c.terminal))
(main-bind "B" (hl.dsp.exec_cmd c.browser))
(main-bind "E" (hl.dsp.exec_cmd c.fileManager))
(main-bind "space" (hl.dsp.exec_cmd (.. c.ipc "panel-toggle launcher")))
(main-bind "period" (hl.dsp.exec_cmd (.. c.ipc "panel-toggle launcher /emo")))
(hl.bind "ALT + TAB" (hl.dsp.exec_cmd (.. c.ipc "window-switcher")))
;; Move focus with mainMod + arrow keys
(main-bind "left" (hl.dsp.focus {:direction "left"}))
(main-bind "right" (hl.dsp.focus {:direction "right"}))
(main-bind "up" (hl.dsp.focus {:direction "up"}))
(main-bind "down" (hl.dsp.focus {:direction "down"}))

;; Move/resize windows with mainMod + LMB/RMB and dragging
(main-bind "mouse:272" (hl.dsp.window.drag) {:mouse true})
(main-bind "mouse:273" (hl.dsp.window.resize) {:mouse true})

;; Tools
(main-bind "SHIFT + S"
           (hl.dsp.exec_cmd "$HOME/.config/hypr/screenshot-region.sh"))

;; Workspaces
(for [i 1 10]
  (local key (% i 10))
  (main-bind key
    (fn []
      (local focus-payload
        (hl.dsp.focus {:workspace (c.workspace_for_active_monitor i)}))
      (hl.dispatch focus-payload)))
  (main-bind (.. "SHIFT + " key)
    (fn []
      (local move-payload
        (hl.dsp.window.move {:workspace (c.workspace_for_active_monitor i)}))
      (hl.dispatch move-payload))))

(main-bind "S" (hl.dsp.workspace.toggle_special "magic"))
;; Scroll through existing workspaces with mainMod + scroll
(main-bind "mouse_down" (hl.dsp.focus {:workspace "e+1"}))
(main-bind "mouse_up" (hl.dsp.focus {:workspace "e-1"}))

;; Laptop multimedia keys for volume and LCD brightness
(local media-binds
  [["XF86AudioRaiseVolume" (.. c.ipc "volume-up") true]
   ["XF86AudioLowerVolume" (.. c.ipc "volume-down") true]
   ["XF86AudioMute" (.. c.ipc "volume-mute")]
   ["XF86MonBrightnessUp" (.. c.ipc "brightness-up") true]
   ["XF86MonBrightnessDown" (.. c.ipc "brightness-down") true]
   ["switch:on:Lid Switch" "systemctl suspend"]
   ;; Requires playerctl
   ["XF86AudioNext" "playerctl next"]
   ["XF86AudioPause" "playerctl play-pause"]
   ["XF86AudioPlay" "playerctl play-pause"]
   ["XF86AudioPrev" "playerctl previous"]])

(fn bind-media [[key cmd repeat?]]
  (hl.bind key (hl.dsp.exec_cmd cmd) {:locked true :repeating repeat?}))

(for [i 1 (- (length media-binds) 1)]
  (bind-media (. media-binds i)))
(bind-media (. media-binds (length media-binds)))
