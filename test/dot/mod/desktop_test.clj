(ns dot.mod.desktop-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.systemd :as systemd]
            [dot.ui :as ui]))

(declare manifest context unexpected ordered? write!)

(deftest manifest-and-plan
  (fs/with-temp-dir [root {}]
    (doseq [[host module deps expected]
            [["janga" "arch_desktop" [{:to "unix_base" :kind :hard} {:to "kitty" :kind :hard}]
              ["zsh" "dev" "kitty" "emacs" "unix_base" "arch_desktop" "ai" "local-ai"]]
             ["derby" "arch_server" [{:to "unix_base" :kind :hard} {:to "zsh" :kind :order-only}]
              ["zsh" "dev" "ai" "local-ai" "unix_base" "arch_server"]]]]
      (testing host
        (with-redefs [proc/process unexpected pkg/require-pkgs unexpected ui/ask-yn unexpected]
          (let [m (manifest module)
                ctx (context root host module)
                err (java.io.StringWriter.)
                exit (volatile! nil)
                out (binding [*err* err]
                      (with-out-str
                        (vreset! exit (main/run-cli! ["--plan" "install"] (constantly ctx)))))]
            (is (= deps (:depends m)))
            (is (= ["linux"] (:os m)))
            (is (every? fn? ((juxt :requires :install) m)))
            (is (= 0 @exit) (str err))
            (is (= expected (str/split-lines out)))
            (is (empty? (fs/list-dir root)))))))))

(deftest dry-run-step-order
  (fs/with-temp-dir [root {}]
    (doseq [[host module expected]
            [["janga" "arch_desktop"
              ["Install packages: hyprland" "Configure optional OpenSSH server"
               "Symlink xdph.conf" "Link palettes/" "Link config.toml" "Link fonts.conf"
               "Link mpv.conf" "Build Hyprland config" "Reload Hyprland config"
               "Seed Noctalia settings for janga" "Remove stale links"
               "Disable the old noctalia-sync.path watcher" "Link locale.conf" "Link XCompose"
               "Set mpv as default video player"
               "Set Nemo as default directory handler" "Reload systemd user units"]]
             ["derby" "arch_server"
              ["Install packages: tailscale openssh tmux yazi btop micro" "Enable tailscaled"
               "Sync or authenticate Tailscale" "Enable sshd" "Install logind server power config"
               "Reload systemd-logind" "Add consoleblank=60" "Install network submodule"
               "Install backup submodule" "Install static-sites submodule"
               "Configure STATIC_SITES_DOMAIN" "Symlink maint" "Shell module 'maint_console'"]]]]
      (testing host
        (let [ctx (assoc (context root host module) :dry-run true)
              {:keys [requires install]} (manifest module)
              log (java.io.StringWriter.)]
          (with-redefs [fs/which (constantly nil) proc/process unexpected
                        ui/ask-yn unexpected ui/ask-input unexpected]
            (let [actions (into (requires ctx) (install ctx))
                  result (binding [*err* log] (step/run-steps! :dry-run ctx actions))
                  descs (mapv :desc (:results result))]
              (is (zero? (:exit result)) (str log))
              (is (ordered? descs expected) (pr-str descs))
              (is (empty? (fs/list-dir root))))))))))

(deftest desktop-directory-links-preserve-existing-config
  (fs/with-temp-dir [root {}]
    (let [module-dir (fs/create-dirs (fs/path root "module"))
          ctx (assoc (context root "janga" "arch_desktop") :module-dir (str module-dir))
          config (get-in ctx [:dirs :config])
          files ["noctalia/palettes/test.json" "satty/config.toml" "fontconfig/fonts.conf"
                 "mpv/mpv.conf" "environment.d/locale.conf"]
          destinations (into #{} (map (fn [file] (str (fs/path config file)))) files)]
      (fs/create-dirs (fs/path module-dir "hypr"))
      (doseq [file files]
        (write! module-dir file "managed")
        (write! config file "local"))
      (let [actions (filter #(destinations (peek (step/command % ctx)))
                            ((:install (manifest "arch_desktop")) ctx))]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx actions)))))
        (doseq [dest destinations]
          (is (= "managed" (slurp dest)))
          (is (= "local" (slurp (str (:state-dir ctx) "/backups" dest)))))))))

(deftest hypr-build-stages-and-publishes
  (fs/with-temp-dir [root {}]
    (let [module "arch_desktop"
          module-dir (fs/path root "module")
          config (fs/path root "config")
          live (write! config "hypr/host.lua" "last good\n")
          base (fs/path module-dir "hypr")
          overlay (fs/path module-dir "hosts" "janga" "hypr")
          _ (doseq [dir ["noctalia" "satty" "fontconfig" "mpv" "environment.d"]]
              (fs/create-dirs (fs/path module-dir dir)))
          _ (write! base "host.fnl" "base\n")
          _ (write! base "nested/input.fnl" "input\n")
          _ (write! base "macros.fnl" "compile error\n")
          _ (write! overlay "host.fnl" "overlay\n")
          compiler (write! root "fennel" (str "#!/bin/sh\n"
                                              "[ \"$1 $2\" = '--correlate --compile' ] || exit 1\n"
                                              "case $3 in \"$PWD\"/*) ;; *) exit 2 ;; esac\n"
                                              "grep -q 'compile error' \"$3\" && exit 3\n"
                                              "cat \"$3\"\n"))
          checker-script (fn [flag]
                           (str "#!/bin/sh\n"
                                "[ \"$1\" = '" flag "' ] || exit 1\n"
                                "case $2 in '" config "'/.hypr-build.*/lua/*.lua) ;; *) exit 2 ;; esac\n"
                                "! grep -q 'syntax error' \"$2\"\n"))
          luajit (write! root "luajit" (checker-script "-bl"))
          luac (write! root "luac" (checker-script "-p"))
          ctx (assoc (context root "janga" module) :module-dir (str module-dir))
          build (first (filter #(str/starts-with? (:desc %) "Build Hyprland config")
                               ((:install (manifest module)) ctx)))
          cleaned? #(not-any? (fn [p] (str/starts-with? (str (fs/file-name p)) ".hypr-build."))
                              (fs/list-dir config))]
      (doseq [path [compiler luajit luac]] (.setExecutable (fs/file path) true))
      (with-redefs [fs/which {"fennel" compiler "luajit" luajit "luac" luac}]
        (with-open [old (java.io.FileInputStream. (fs/file live))]
          ((:fn build) ctx)
          (is (= "last good\n" (slurp old)) "publication replaces the inode, not its contents"))
        (is (= "overlay\n" (slurp (fs/file live))))
        (is (= "input\n" (slurp (fs/file config "hypr" "nested" "input.lua"))))
        (is (not (fs/exists? (fs/path config "hypr" "macros.lua"))))
        (is (cleaned?))
        (doseq [[contents message] [["compile error\n" "Fennel compile failed"]
                                    ["syntax error\n" "Lua syntax check failed"]]]
          (testing message
            (write! base "host.fnl" "new base\n")
            (write! overlay "host.fnl" contents)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  (re-pattern (str message ": .*hosts/janga/hypr/host\\.fnl"))
                                  ((:fn build) ctx)))
            (is (= "overlay\n" (slurp (fs/file live))))
            (is (cleaned?)))))
      (with-redefs [fs/which {"fennel" compiler "luac" luac}]
        (write! overlay "host.fnl" "fallback\n")
        ((:fn build) ctx)
        (is (= "fallback\n" (slurp (fs/file live))))
        (testing "failed publication rolls back files already moved"
          (write! overlay "host.fnl" "not installed\n")
          (let [move fs/move]
            (with-redefs [fs/move (fn [source dest opts]
                                    (if (= "input.lua" (str (fs/file-name source)))
                                      (throw (java.io.IOException. "Injected move failure"))
                                      (move source dest opts)))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"Could not install compiled Hyprland file: .*nested/input\.lua"
                                    ((:fn build) ctx)))))
          (is (= "fallback\n" (slurp (fs/file live))))
          (is (= "input\n" (slurp (fs/file config "hypr" "nested" "input.lua"))))
          (is (cleaned?)))))))

(deftest static-sites-domain-follows-quadlet-install
  (fs/with-temp-dir [root {}]
    (let [ctx (context root "derby" "arch_server")
          config (get-in ctx [:dirs :config])
          actions (filter #(re-find #"static-sites|STATIC_SITES_DOMAIN" (:desc %))
                          ((:install (manifest "arch_server")) ctx))
          log (java.io.StringWriter.)]
      (with-redefs [ui/ask-yn (constantly true) ui/ask-input (constantly "sites.example.test")
                    systemd/user-bus? (constantly false)]
        (is (zero? (:exit (binding [*err* log] (step/run-steps! :run ctx actions)))) (str log)))
      (doseq [file ["static-sites.container" "site-uploads.container"]]
        (is (fs/sym-link? (fs/path config "containers" "systemd" file))))
      (let [env-file (fs/path config "static-sites" "env")]
        (is (= "STATIC_SITES_DOMAIN=sites.example.test\n" (slurp (fs/file env-file))))
        (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                            (fs/posix-file-permissions env-file))))))))

(def ^:private repo (str (fs/canonicalize ".")))

(defn- manifest [mod]
  (module/load-module (str (fs/path repo mod))))

(defn- context [root host module]
  (assoc (os/platform {"HOME" (str (fs/path root "home"))
                       "XDG_CONFIG_HOME" (str (fs/path root "config"))
                       "XDG_STATE_HOME" (str (fs/path root "state"))
                       "DOT_OS" "linux" "DOT_DISTRO" "arch"})
         :host host :repo repo :module module :module-dir (str (fs/path repo module))
         :env (constantly nil)))

(defn- unexpected [& _]
  (throw (ex-info "Unexpected side effect" {})))

(defn- ordered? [actual expected]
  (loop [remaining (seq actual), wanted (seq expected)]
    (if-let [item (first wanted)]
      (when-let [matches (seq (drop-while #(not (str/starts-with? % item)) remaining))]
        (recur (next matches) (next wanted)))
      true)))

(defn- write! [root name contents]
  (let [file (fs/path root name)]
    (fs/create-dirs (fs/parent file))
    (spit (str file) contents)
    file))
