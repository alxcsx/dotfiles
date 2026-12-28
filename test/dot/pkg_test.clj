(ns dot.pkg-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is]]
            [dot.pkg :as pkg]))

(deftest translations-and-scope
  (let [ctx {:os "linux" :distro "debian"}
        calls (atom [])]
    (with-redefs [fs/which identity
                  proc/process (fn [{:keys [cmd]}]
                                 (swap! calls conj cmd)
                                 (delay {:exit 0 :out (if (= "fd-find" (peek cmd)) "ii  fd-find\n" "rc  wxwidgets\n")}))]
      (let [[step] (pkg/require-pkgs ctx "linux:fd" "debian:wxwidgets" "debian:wxwidgets"
                                     "arch:yay" "macos:brew" "ubuntu:foo" "aur:bar" "cask:editor")]
        (is (empty? @calls))
        (is ((:skip-if (first (pkg/require-pkgs ctx "linux:fd"))) ctx))
        (is (not ((:skip-if step) ctx)))
        (reset! calls [])
        (is (= 0 ((:fn step) ctx)))
        (is (= [["dpkg" "-l" "fd-find"] ["dpkg" "-l" "libwxgtk3.0-gtk3-dev"]
                ["sudo" "-n" "apt-get" "install" "-y" "libwxgtk3.0-gtk3-dev"]] @calls)))
      (is (= [] (pkg/require-pkgs ctx "arch:pkg" "cask:app")))
      (is (= [] (pkg/require-custom ctx {:os "macos"} "installer")))
      (is ((:skip-if (first (pkg/require-custom ctx {:cmd-check "checker" :os "linux"} "installer"))) ctx)))))

(deftest package-manager-dispatch
  (let [calls (atom [])]
    (with-redefs [fs/which identity
                  pkg/brew-executable (constantly "/brew/bin/brew")
                  proc/process (fn [{:keys [cmd]}]
                                 (swap! calls conj cmd)
                                 (delay {:exit (if (#{"-Qq" "ls"} (second cmd)) 1 0)}))]
      (doseq [[ctx pkgs expected]
              [[{:os "linux" :distro "arch"} ["jetbrains-mono" "victor-mono"]
                [["pacman" "-Qq" "ttf-jetbrains-mono"] ["pacman" "-Qq" "ttf-victor-mono"]
                 ["sudo" "-n" "pacman" "-S" "--needed" "--noconfirm" "ttf-jetbrains-mono"]
                 ["yay" "--sudoflags" "-n" "-S" "--needed" "--noconfirm" "ttf-victor-mono"]]]
               [{:os "darwin" :distro "macos"} ["formula" "macos:symbols-nerd-font"]
                [["/brew/bin/brew" "ls" "--formula" "formula"]
                 ["/brew/bin/brew" "ls" "--cask" "font-symbols-only-nerd-font"]
                 ["/brew/bin/brew" "install" "--cask" "font-symbols-only-nerd-font"] ["/brew/bin/brew" "install" "formula"]]]]]
        (reset! calls [])
        (is (= 0 ((:fn (first (apply pkg/require-pkgs ctx pkgs))) ctx)))
        (is (= expected @calls)))
      (is (pkg/pkg-installed?
           {:os "linux" :distro "other"} "command-on-path")))))

(deftest install-failure-stops-later-commands
  (let [calls (atom [])]
    (with-redefs [fs/which identity
                  proc/process (fn [{:keys [cmd]}]
                                 (swap! calls conj cmd)
                                 (delay (cond
                                          (#{"-Qq" "ls"} (second cmd)) {:exit 1}
                                          (some #{"pacman"} cmd) {:exit 7}
                                          :else {:exit 0})))]
      (let [step (first (pkg/require-pkgs {:os "linux" :distro "arch"} "foo" "aur:bar"))]
        (is (= 7 ((:fn step) {:os "linux" :distro "arch"}))))
      (is (= ["sudo" "-n" "pacman" "-S" "--needed" "--noconfirm" "foo"] (peek @calls)))
      (is (not-any? #(= "yay" (first %)) @calls)))))

(deftest tools-and-remote-actions
  (let [root (fs/create-temp-dir)
        calls (atom [])]
    (try
      (let [ctx {:repo (str root) :env {} :dirs {:data (str root) :bin (str (fs/path root "bin"))}}
            url "https://example.invalid/install"
            setup {:label "tool" :installed? :installed :install-cmd [url "--flag"]
                   :update-cmd ["updater"] :remote-script? true}]
        (with-redefs [fs/which identity
                      proc/process (fn [opts]
                                     (swap! calls conj opts)
                                     (delay {:exit 0 :out "script"}))]
          (is (= 0 ((:fn (pkg/install-or-update ctx setup)) ctx)))
          (is (= [["curl" "-fsSL" url] ["sh" "-s" "--" "--flag"]] (mapv :cmd @calls)))
          (is (= "script" (:in (peek @calls))))
          (is (= 0 ((:fn (pkg/install-or-update (assoc ctx :installed true) setup)) ctx)))
          (is (= ["updater"] (:cmd (peek @calls))))
          (with-redefs [proc/process (fn [{:keys [cmd]}]
                                       (is (= ["curl" "-fsSL" url] cmd))
                                       (delay {:exit 22 :out "partial"}))]
            (is (= 22 ((:fn (pkg/install-or-update ctx setup)) ctx))))
          (let [versioned (pkg/mise-install-step "node" "1.2.3")]
            (is ((:skip-if versioned) ctx))
            (is (= ["mise" "where" "node@1.2.3"] (:cmd (peek @calls))))
            (is (= ["mise" "use" "--global" "node@1.2.3"] (:cmd versioned))))
          (is (nil? (:skip-if (pkg/mise-install-step "node" "latest"))))
          (is (= ["uv" "tool" "install" "--upgrade" "app"] (:cmd (pkg/uv-tool-step "app"))))
          (let [[action :as steps] (pkg/dotnet-tool-step ctx "tool")
                binary (fs/path root "dotnet" ".dotnet" "tools" "tool")]
            (is (= 0 ((:fn action) ctx)))
            (is (= ["dotnet" "tool" "install" "--global" "tool"] (:cmd (peek @calls))))
            (is (= (str binary) (nth (:cmd (peek steps)) 2)))
            (fs/create-dirs (fs/parent binary))
            (spit (str binary) "tool")
            (fs/set-posix-file-permissions binary "rwx------")
            (is (= 0 ((:fn action) ctx)))
            (is (= ["dotnet" "tool" "update" "--global" "tool"] (:cmd (peek @calls)))))))
      (finally (fs/delete-tree root)))))
