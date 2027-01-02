(ns core.zsh.plugins-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.exec :as exec]
            [dot.module :as module]
            [dot.step :as step]))

(declare plugins entry-file)

(deftest provisions-zsh-plugins-in-source-order
  (fs/with-temp-dir [root {}]
    (let [repo (str (fs/canonicalize "."))
          manifest (module/load-module (str (fs/path repo "core/zsh")))
          config (fs/path root "config with spaces")
          dest (fs/path config "zsh" "plugins")
          ctx {:repo repo :module "core/zsh" :module-dir (str (fs/path repo "core/zsh")) :os "linux" :distro "arch"
               :dirs {:config config :home root :bin (fs/path root "bin")
                      :cache (fs/path root "cache") :state-home (fs/path root "state")}}
          mkdir ["mkdir" "-p" (str dest)]
          steps (filterv #(let [cmd (step/command % ctx)] (or (= mkdir cmd) (= "git" (first cmd))))
                         ((:install manifest) ctx))
          checkout (fs/path dest (first plugins))
          partial (fs/path checkout "keep-me")
          clones (atom [])
          process! exec/process
          run! (fn [mode]
                 (binding [*err* (java.io.StringWriter.)]
                   (step/run-steps! mode (assoc ctx :dry-run (= mode :dry-run)) steps)))]
      (with-redefs [exec/process (fn [{:keys [cmd] :as opts}]
                                   (if (= mkdir cmd)
                                     (process! opts)
                                     (let [[_ _ _ _ _ target] cmd
                                           plugin (str (fs/file-name target))]
                                       (swap! clones conj cmd)
                                       (if (fs/exists? partial)
                                         ;; Use a local URL to exercise Git's non-empty checkout error without network.
                                         (process! (assoc opts :cmd (assoc cmd 4 (str (fs/path root "unused-source")))))
                                         (do (is (fs/directory? dest))
                                             (fs/create-dirs target)
                                             (spit (str (entry-file dest plugin)) "# fixture\n")
                                             (delay {:exit 0}))))))]
        (is (zero? (:exit (run! :dry-run))))
        (is (not (fs/exists? dest)))
        (is (empty? @clones))
        (fs/create-dirs checkout)
        (spit (str partial) "existing data")
        (is (= 1 (:exit (run! :run))))
        (is (= "existing data" (slurp (str partial))))
        (is (= [(str checkout)] (mapv peek @clones)))
        (fs/delete partial)
        (reset! clones [])
        (is (zero? (:exit (run! :run))))
        (is (= (mapv (fn [owner plugin]
                       ["git" "clone" "--depth" "1" (str "https://github.com/" owner "/" plugin ".git")
                        (str (fs/path dest plugin))])
                     ["zsh-users" "zsh-users" "zdharma-continuum"] plugins)
               @clones))
        (is (every? #(fs/regular-file? (entry-file dest %)) plugins))
        (reset! clones [])
        (is (zero? (:exit (run! :run))))
        (is (empty? @clones))))))

(deftest sourcing-plugins-is-offline-and-updates-are-explicit
  (when-let [zsh (fs/which "zsh")]
    (fs/with-temp-dir [root {}]
      (let [zdot (fs/path root "zsh config")
            dest (fs/path zdot "plugins")
            module (fs/absolutize "core/zsh/modules/plugins.zsh")
            run! (fn [script]
                   (let [{:keys [exit out err]}
                         @(proc/process {:cmd [(str zsh) "-fc"
                                               (str "ZDOTDIR=$2; git() { print -r -- \"git $*\"; }; source \"$1\"; " script)
                                               "zsh" (str module) (str zdot)]
                                         :out :string :err :string})]
                     (is (zero? exit) err)
                     (is (str/blank? err))
                     (if (empty? out) [] (str/split-lines out))))]
        (is (empty? (run! "zplugin-update")))
        (is (not (fs/exists? dest)))
        (doseq [plugin plugins]
          (let [entry (entry-file dest plugin)]
            (fs/create-dirs (fs/parent entry))
            (spit (str entry) (str "print -r -- " plugin "\n"))))
        (is (= plugins (run! ":")))
        (fs/delete (entry-file dest (second plugins)))
        (is (= [(first plugins) (peek plugins)] (run! ":")))
        (is (= (set (map #(str "git -C " (fs/path dest %) " pull --ff-only") plugins))
               (set (filter #(str/starts-with? % "git ") (run! "zplugin-update")))))))))

(deftest editor-and-vim-need-their-commands
  (when-let [zsh (fs/which "zsh")]
    (fs/with-temp-dir [root {}]
      (let [bin (fs/create-dirs (fs/path root "bin"))
            run! (fn []
                   (:out @(proc/process
                           {:cmd [(str zsh) "-fc"
                                  (str "unset EDITOR VISUAL; path=($1); source core/zsh/.zshenv; compdef() { :; };"
                                       " source core/zsh/modules/aliases.zsh; print -r -- \"[$EDITOR][${aliases[vim]}]\"")
                                  "zsh" (str bin)]
                            :extra-env {"HOME" (str root) "ZDOTDIR" (str root)}
                            :out :string :err :string})))]
        ;; .zshenv also accepts Homebrew's emacs, which exists outside PATH.
        (when-not (fs/exists? "/opt/homebrew/bin/emacs")
          (is (= "[][]\n" (run!))))
        (doseq [command ["emacs" "nvim"]]
          (spit (str (fs/path bin command)) "#!/bin/sh\n")
          (.setExecutable (fs/file bin command) true))
        (is (= "[emacs -nw][nvim]\n" (run!)))))))

(def ^:private plugins
  ["zsh-autosuggestions" "zsh-history-substring-search" "fast-syntax-highlighting"])

(defn- entry-file [root plugin]
  (fs/path root plugin (str plugin ".plugin.zsh")))
