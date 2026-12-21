(ns macos.emacs-client
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.exec :as exec]
            [dot.system :as system]))

(def ^:private app-path "/Applications/Emacs Client.app")

(defn- uid []
  (str/trim (or (system/command-output ["id" "-u"]) "")))

(defn- launchctl-loaded? []
  (exec/probe-ok? ["launchctl" "print" (str "gui/" (uid) "/org.gnu.Emacs")]))

(defn- find-emacs-icns [emacs-bin]
  (let [emacs-app (fs/path (fs/parent (fs/parent (fs/real-path emacs-bin))) "Emacs.app")
        prefix (compat/brew-prefix)
        candidates (cond-> [emacs-app]
                     prefix (conj (fs/path prefix "opt" "emacs-plus" "Emacs.app")))]
    (some #(let [icns (fs/path % "Contents" "Resources" "Emacs.icns")]
             (when (fs/regular-file? icns) icns))
          candidates)))

{:depends []
 :os ["macos"]
 :requires (fn [_ctx] [])
 :install (fn [{:keys [dirs module-dir]}]
            (let [agent-path (fs/path (:home dirs) "Library" "LaunchAgents" "org.gnu.Emacs.plist")]
              [{:desc "Build and sign Emacs Client.app"
                :run-if (fn [_] (boolean (and (fs/which "emacsclient") (fs/which "emacs"))))
                :skip-if (fn [_] (fs/directory? app-path))
                :fn (fn [_]
                      (let [emacs (fs/which "emacs")
                            plist-dest (fs/path app-path "Contents" "Info.plist")]
                        (fs/delete-tree app-path)
                        (let [compile-exit (exec/run! ["osacompile" "-o" app-path
                                                       (str (fs/path module-dir "main.applescript"))] {:in ""})]
                          (if-not (zero? compile-exit)
                            compile-exit
                            (do
                              (fs/copy (fs/path module-dir "Info.plist") plist-dest {:replace-existing true})
                              (if-let [icns (find-emacs-icns emacs)]
                                (do (fs/copy icns (fs/path app-path "Contents" "Resources" "Emacs.icns")
                                             {:replace-existing true})
                                    (exec/run! ["plutil" "-replace" "CFBundleIconFile" "-string" "Emacs" (str plist-dest)] {:in ""}))
                                (when-let [fallback (first (sort (fs/glob (fs/path app-path "Contents" "Resources") "*.icns")))]
                                  (let [icon-name (str/replace (str (fs/file-name fallback)) #"\.icns$" "")]
                                    (exec/run! ["plutil" "-replace" "CFBundleIconFile" "-string" icon-name (str plist-dest)] {:in ""}))))
                              (exec/run! ["codesign" "--force" "--deep" "-s" "-" app-path] {:in ""}))))))}
               {:desc "Install and load org.gnu.Emacs LaunchAgent"
                :run-if (fn [_] (boolean (and (fs/which "emacsclient") (fs/which "emacs"))))
                :skip-if (fn [_] (and (fs/regular-file? agent-path) (launchctl-loaded?)))
                :fn (fn [_]
                      (let [emacs (str (fs/which "emacs"))
                            target (str "gui/" (uid))
                            plist (str/replace (slurp (str (fs/path module-dir "org.gnu.Emacs.plist")))
                                               "@EMACS@" emacs)]
                        (fs/create-dirs (fs/parent agent-path))
                        (spit (str agent-path) plist)
                        (exec/run! ["launchctl" "bootout" (str target "/org.gnu.Emacs")] {:in ""})
                        (exec/run! ["launchctl" "bootstrap" target (str agent-path)] {:in ""})
                        0))}]))}
