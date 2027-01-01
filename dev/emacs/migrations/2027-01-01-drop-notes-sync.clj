(dot.module/defmigration dev.emacs.migrations.drop-notes-sync
  {:require [[dot.link :as link]]})

(migration
 (link/remove-stale-links (str (bin "notes-sync"))))
