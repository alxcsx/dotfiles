;; Window rules.

;; Ignore maximize requests from all apps. You'll probably like this.
(hl.window_rule
  {:name "suppress-maximize-events"
   :match {:class ".*"}
   :suppress_event "maximize"})

;; Fix some dragging issues with XWayland
(hl.window_rule
  {:name "fix-xwayland-drags"
   :match {:class "^$"
           :title "^$"
           :xwayland true
           :float true
           :fullscreen false
           :pin false}
   :no_focus true})

;; Fix Unity Editor dropdowns, popups and dialogs
;; Unity menus are real X11 toplevels, not override-redirect popups: they need input
;; immediately (else Unity closes them) and Unity's own global coords are wrong on
;; multi-monitor, so selectors are placed at the cursor instead.
(local unity-selector-pos ["cursor_x - (window_w * 0.5)" "cursor_y - (window_h * 0.5)"])

(hl.window_rule
  {:name "unity-input"
   :match {:class "^([Uu]nity.*)$"}
   :allows_input true})

(hl.window_rule
  {:name "unity-tooltips"
   :match {:class "^([Uu]nity.*)$" :initial_title "UnityTooltipWindow"}
   :allows_input false
   :no_focus true
   :no_initial_focus true
   :focus_on_activate false})

(hl.window_rule
  {:name "unity-add-component"
   :match {:class "^([Uu]nity.*)$"
           :initial_title "UnityEditor.AddComponent.AddComponentWindow"}
   :move unity-selector-pos
   :float true})

(hl.window_rule
  {:name "unity-advanced-dropdown"
   :match {:class "^([Uu]nity.*)$"
           :initial_title "UnityEditor.IMGUI.Controls.AdvancedDropdownWindow"}
   :move unity-selector-pos
   :float true})

(hl.window_rule
  {:name "unity-dialogs"
   :match {:class "^([Uu]nity.*)$"
           :title "^(Project Settings|Preferences|Package Manager|UI Toolkit Debugger|Font Asset Creator|Background Tasks)$"}
   :float true
   :min_size [300 300]})

(hl.window_rule
  {:name "unity-color-picker"
   :match {:class "^([Uu]nity.*)$"
           :title "^(Color|HDR Color)$"}
   :float true
   :move "cursor 0 0"})

(hl.window_rule
  {:name "floating-file-picker"
   :match {:class "^(xdg-desktop-portal-gtk)$"}
   :float true
   :center true
   :size [800 600]})

(hl.window_rule
  {:name "satty"
   :match {:class "^(com\\.gabm\\.satty)$"}
   :float true
   :center true})

(hl.window_rule
  {:name "move-hyprland-run"
   :match {:class "hyprland-run"}
   :move "20 monitor_h-120"
   :float true})
