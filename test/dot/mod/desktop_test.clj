(ns dot.mod.desktop-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.exec :as exec]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.ui :as ui]))

(declare manifest context unexpected ordered? write! run-steps)

(deftest manifest-and-plan
  (fs/with-temp-dir [root {}]
    (doseq [[host module deps expected]
            [["janga" "arch/desktop" [{:to "core/unix" :kind :hard} {:to "extra/kitty" :kind :hard}]
              ["core/zsh" "dev/base" "dev/backend" "dev/gamedev" "dev/devops" "extra/kitty" "extra/mntssh" "dev/emacs"
               "core/unix" "arch/desktop" "extra/syncthing" "ai/agents" "extra/herdr" "ai/local"]]
             ["derby" "arch/server" [{:to "core/unix" :kind :hard} {:to "core/zsh" :kind :order-only}]
              ["core/zsh" "dev/base" "extra/syncthing" "ai/agents" "ai/local" "core/unix" "arch/server" "extra/backup"]]]]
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
            [["janga" "arch/desktop"
              ["Install packages: hyprland" "Configure optional OpenSSH server"
               "Symlink xdph.conf" "Link palettes/" "Link config.toml" "Link fonts.conf"
               "Link mpv.conf" "Build Hyprland config" "Reload Hyprland config"
               "Seed Noctalia settings for janga" "Link locale.conf" "Link XCompose"
               "Link Discord launcher"
               "Set mpv as default video player"
               "Set Nemo as default directory handler" "Reload systemd user units"]]
             ["derby" "arch/server"
              ["Install packages: tailscale openssh tmux yazi btop micro" "Enable tailscaled"
               "Sync or authenticate Tailscale" "Enable sshd" "Install logind server power config"
               "Reload systemd-logind" "Add consoleblank=60" "Install network submodule"
               "Symlink maint" "Shell module 'maint_console'"]]]]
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
    (let [root (fs/real-path root) ; backups use real paths
          module-dir (fs/create-dirs (fs/path root "module"))
          ctx (assoc (context root "janga" "arch/desktop") :module-dir (str module-dir))
          config (get-in ctx [:dirs :config])
          files ["noctalia/palettes/test.json" "satty/config.toml" "fontconfig/fonts.conf"
                 "mpv/mpv.conf" "environment.d/locale.conf"]
          destinations (into #{} (map (fn [file] (str (fs/path config file)))) files)]
      (fs/create-dirs (fs/path module-dir "hypr"))
      (doseq [file files]
        (write! module-dir file "managed")
        (write! config file "local"))
      (let [actions (filter #(destinations (peek (step/command % ctx)))
                            ((:install (manifest "arch/desktop")) ctx))]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx actions)))))
        (doseq [dest destinations]
          (is (= "managed" (slurp dest)))
          (is (= "local" (slurp (str (:state-dir ctx) "/backups" dest)))))))))

(deftest aerospace-config-is-backed-up-not-deleted
  (fs/with-temp-dir [root {}]
    (let [ctx (context root "mac" "macos/desktop")
          home (:home (:dirs ctx))
          steps (filter #(str/starts-with? (:desc %) "Back up ~/.aerospace.toml") ((:install (manifest "macos/desktop")) ctx))]
      (write! home ".aerospace.toml" "mine")
      (is (zero? (:exit (run-steps ctx steps))))
      (is (= ["mine"] (mapv (comp slurp fs/file) (fs/glob home ".aerospace.toml.bak-*" {:hidden true}))))
      (is (not (fs/exists? (fs/path home ".aerospace.toml")))))))

(deftest services-restart-only-after-a-change
  (fs/with-temp-dir [root {}]
    (doseq [[current restarted?] [["current" false] ["stale" true] ["window-stale" true]]]
      (let [ctx (context root "mac" "macos/desktop")
            steps (filter #(re-find #"^(Set macOS default|Disable Window Recover|Restart affected)" (:desc %))
                          ((:install (manifest "macos/desktop")) ctx))
            wanted (into {} (for [s steps
                                  :let [[_ _ domain key type value] (step/command s ctx)]
                                  :when key]
                              [[domain key] (case [type value] ["-bool" "true"] "1" ["-bool" "false"] "0" value)]))
            ran (atom [])]
        (with-redefs [exec/probe (fn [[_ _ domain key] & _] {:exit 0 :out (case current
                                                                            "current" (wanted [domain key])
                                                                            "window-stale" (if (= "-g" domain) "1" (wanted [domain key]))
                                                                            "stale")})
                      exec/process (fn [{:keys [cmd]}]
                                     (swap! ran conj (vec cmd))
                                     (delay {:exit 0 :out "" :err ""}))]
          (is (zero? (:exit (run-steps ctx steps))))
          (is (= restarted?
                 (= :dry-run (:status (last (:results (binding [*err* (java.io.StringWriter.)]
                                                        (step/run-steps! :dry-run ctx steps)))))))
              current))
        (is (= restarted? (boolean (some #(= "killall" (first %)) @ran))) current)))))

(deftest hypr-build-stages-and-publishes
  (fs/with-temp-dir [root {}]
    (let [root (fs/real-path root) ; the fake tools compare against $PWD
          module "arch/desktop"
          module-dir (fs/path root "module")
          config (fs/path root "config")
          live (write! config "hypr/host.lua" "last good\n")
          base (fs/path module-dir "hypr")
          overlay (fs/path root "hosts" "janga" "arch" "desktop" "hypr")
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
          ;; The host's folder comes from the config root, here outside the module's tree.
          ctx (assoc (context root "janga" module) :module-dir (str module-dir) :config-root (str root))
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
                                  (re-pattern (str message ": .*hosts/janga/arch/desktop/hypr/host\\.fnl"))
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

(defn- run-steps [ctx steps]
  (binding [*err* (java.io.StringWriter.)]
    (step/run-steps! :run ctx steps)))
