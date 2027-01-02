;; Monitor/workspace layout comes from host.fnl (override via hosts/<hostname>/arch/desktop/hypr/host.fnl)
(local host (require :host))

(local main-monitor host.mainMonitor)
(local secondary-monitor host.secondaryMonitor)
(local monitor-workspace-prefix (or host.monitorWorkspacePrefix {}))

(fn prefix-for [monitor]
  ;; Unknown monitors fall back to preset set 1.
  (or (. monitor-workspace-prefix monitor) 1))

(fn workspace-id [prefix index]
  (tostring (+ (* (- prefix 1) 10) index)))

(fn workspace-for-active-monitor [index]
  (workspace-id (prefix-for (or (?. (hl.get_active_monitor) :name) main-monitor)) index))

(local workspace-presets
  [[{:default_name "browsing"
     :gaps_in 8
     :gaps_out 12
     :persistent true
     :default true}
    {:default_name "coding"
     :gaps_in 1
     :gaps_out 1
     :decorate true
     :persistent true}
    {:default_name "social"
     :gaps_in 6
     :gaps_out 10
     :persistent true}
    {:default_name "gaming"
     :gaps_in 1
     :gaps_out 1
     :persistent true}]
   [{:default_name "misc"
     :persistent true
     :default true}
    {:default_name "misc II"
     :persistent true}
    {:default_name "misc III"
     :persistent true}]])

(fn workspace-rule [monitor index]
  (let [prefix (prefix-for monitor)
        preset (?. workspace-presets prefix index)
        rule (if preset (collect [k v (pairs preset)] k v) {})]
    (tset rule :workspace (workspace-id prefix index))
    (when (not= monitor "") (tset rule :monitor monitor))
    rule))

{:host host
 :monitorWorkspacePrefix monitor-workspace-prefix
 :mainMod "SUPER"
 :terminal "kitty"
 :fileManager "nemo"
 :browser "zen-browser"
 :ipc "noctalia msg "
 :workspace_for_active_monitor workspace-for-active-monitor
 :workspace_rule workspace-rule
 :mainMonitor main-monitor
 :secondaryMonitor secondary-monitor}
