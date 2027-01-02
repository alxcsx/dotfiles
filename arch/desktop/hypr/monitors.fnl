;; Monitor rules come from host.fnl (override per machine via hosts/<hostname>/arch/desktop/hypr/host.fnl).
;; Generic hosts get no rules: Hyprland auto-configures (preferred mode, auto layout).
(local c (require :constants))

(each [_ monitor (ipairs (or c.host.monitors []))]
  (hl.monitor monitor))

(hl.on "workspace.move_to_monitor"
       (fn [ws m]
         (hl.notification.create
           {:text (.. "Workspace " ws.name " shifted to " m.name)
            :timeout 3000})))
