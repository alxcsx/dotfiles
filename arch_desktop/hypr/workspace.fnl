(local c (require :constants))

(local prefixes0 c.monitorWorkspacePrefix)
(local prefixes (if (next prefixes0) prefixes0 {"" 1}))

(local ordered-monitors
  (icollect [name prefix (pairs prefixes)] {:name name :prefix prefix}))
(table.sort ordered-monitors
            (fn [a b]
              (if (not= a.prefix b.prefix)
                  (< a.prefix b.prefix)
                  (< a.name b.name))))

(each [_ entry (ipairs ordered-monitors)]
  (local monitor-name entry.name)
  (for [i 1 10]
    (hl.workspace_rule (c.workspace_rule monitor-name i))))
