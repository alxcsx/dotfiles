(dot.module/defmigration core.unix.migrations.drop-bin-links
  {:require [[babashka.fs :as fs]
             [clojure.string :as str]]})

;; caffeinate is gone and mntssh moved to extra/mntssh, which links it again where it is wanted.
(migration
 (for [script ["caffeinate" "mntssh"]]
   (step (str "Remove the old " script " link")
     :when (let [path (bin script)]
             (and (fs/sym-link? path)
                  (str/ends-with? (str (fs/read-link path)) (str "/core/unix/bin/" script))))
     (fs/delete (bin script)))))
