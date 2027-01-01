(dot.module/defmodule macos.emacs-client
  {:os #{:macos}
   :after [dev/emacs]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.compat :as compat]]})

(declare build-client! install-agent! find-emacs-icns uid)

(def ^:private app-path "/Applications/Emacs Client.app")

(install
  (step "Build and sign Emacs Client.app"
    :when (and (fs/which "emacsclient") (fs/which "emacs"))
    :unless (fs/directory? app-path)
    (build-client!))
  (step "Install and load org.gnu.Emacs LaunchAgent"
    :when (and (fs/which "emacsclient") (fs/which "emacs"))
    :unless (and (fs/regular-file? (home "Library" "LaunchAgents" "org.gnu.Emacs.plist"))
                 (ok? "launchctl" "print" (str "gui/" (uid) "/org.gnu.Emacs")))
    (install-agent!)))

(defn- uid []
  (or (out "id" "-u") ""))

(defn- find-emacs-icns [emacs-bin]
  (let [emacs-app (fs/path (fs/parent (fs/parent (fs/real-path emacs-bin))) "Emacs.app")
        prefix (compat/brew-prefix)
        candidates (cond-> [emacs-app]
                     prefix (conj (fs/path prefix "opt" "emacs-plus" "Emacs.app")))]
    (some #(let [icns (fs/path % "Contents" "Resources" "Emacs.icns")]
             (when (fs/regular-file? icns) icns))
          candidates)))

(defn- build-client! []
  (let [emacs (fs/which "emacs")
        plist-dest (fs/path app-path "Contents" "Info.plist")]
    (fs/delete-tree app-path)
    (let [compile-exit (sh "osacompile" "-o" app-path
                           (str (here "main.applescript")))]
      (if-not (zero? compile-exit)
        compile-exit
        (do
          (fs/copy (here "Info.plist") plist-dest {:replace-existing true})
          (if-let [icns (find-emacs-icns emacs)]
            (do
              (fs/copy icns
                       (fs/path app-path "Contents" "Resources" "Emacs.icns")
                       {:replace-existing true})
              (sh "plutil" "-replace" "CFBundleIconFile" "-string" "Emacs"
                  (str plist-dest)))
            (when-let [fallback (first (sort (fs/glob (fs/path app-path "Contents" "Resources")
                                                      "*.icns")))]
              (let [icon-name (str/replace (str (fs/file-name fallback)) #"\.icns$" "")]
                (sh "plutil" "-replace" "CFBundleIconFile" "-string" icon-name
                    (str plist-dest)))))
          (sh "codesign" "--force" "--deep" "-s" "-" app-path))))))

(defn- install-agent! []
  (let [emacs (str (fs/which "emacs"))
        target (str "gui/" (uid))
        agent-path (home "Library" "LaunchAgents" "org.gnu.Emacs.plist")
        plist (str/replace (slurp (str (here "org.gnu.Emacs.plist")))
                           "@EMACS@" emacs)]
    (fs/create-dirs (fs/parent agent-path))
    (spit (str agent-path) plist)
    (sh "launchctl" "bootout" (str target "/org.gnu.Emacs"))
    (sh "launchctl" "bootstrap" target (str agent-path))
    0))
