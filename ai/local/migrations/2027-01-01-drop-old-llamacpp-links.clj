(dot.module/defmigration ai.local.migrations.drop-old-llamacpp-links
  {:require [[dot.link :as link]]})

(migration
 (link/remove-stale-links (str (config "llamacpp" "llama-proxy"))
                          (str (config "llamacpp" "llamacpp-daemon.service"))
                          (str (config "llamacpp" ".gitignore"))))
