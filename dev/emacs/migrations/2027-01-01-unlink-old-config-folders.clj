(dot.module/defmigration dev.emacs.migrations.unlink-old-config-folders
  {:require [[babashka.fs :as fs]
             [clojure.string :as str]]})

;; An older layout linked these folders whole into the repo, so new file links would land in the checkout.
(migration
 (for [folder ["lisp" "themes"]]
   (step (str "Remove the old " folder " folder link")
     :when (let [path (config "emacs" folder)]
             (and (fs/sym-link? path)
                  (str/ends-with? (str (fs/read-link path)) (str "/emacs/config/" folder))))
     (fs/delete (config "emacs" folder)))))
