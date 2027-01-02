(ns dot.drift-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.exec :as exec]
            [dot.main :as main]
            [dot.os :as os]
            [dot.pkg :as pkg]))

(declare make-env cli module! fixture!)

(deftest arch-lists-only-undeclared-packages
  (fs/with-temp-dir [root {}]
    (let [env (make-env root "linux" "arch")
          calls (atom [])
          installed "zz-manual\nheader\nscoped\naur-one\nttf-jetbrains-mono\nrequired\nin-install\nstarship\nmac-only\neditor\n"]
      (fixture! (:repo env))
      (with-redefs [exec/probe (fn [cmd _]
                                 (swap! calls conj cmd)
                                 {:exit 0 :out installed})]
        (is (= {:exit 0 :out "editor\nmac-only\nzz-manual\n" :err ""} (cli env "drift"))))
      (is (= [["pacman" "-Qqe"]] @calls))
      (is (not (fs/exists? (fs/path root "state")))))))

(deftest macos-compares-leaves-and-casks
  (fs/with-temp-dir [root {}]
    (let [env (make-env root "darwin" "macos")]
      (fixture! (:repo env))
      (with-redefs [pkg/brew-executable (constantly "/brew")
                    exec/probe (fn [cmd _]
                                 {:exit 0
                                  :out (if (= "leaves" (second cmd))
                                         "header\nsomeone/tap/tapped\nmac-only@3\ncoreutils\nd12frosted/emacs-plus/emacs-plus@30\neditor\n"
                                         "editor\nheader\nfont-jetbrains-mono\n")})]
        (is (= {:exit 0 :out "cask:header\neditor\n" :err ""} (cli env "drift")))))))

(deftest failures-exit-one
  (fs/with-temp-dir [root {}]
    (with-redefs [exec/probe (constantly {:exit 2 :out ""})]
      (let [{:keys [exit err]} (cli (make-env root "linux" "arch") "drift")]
        (is (= 1 exit))
        (is (str/includes? err "Package query failed: pacman -Qqe"))))
    (with-redefs [exec/probe (constantly nil)]
      (is (= 1 (:exit (cli (make-env root "linux" "arch") "drift")))))
    (is (str/includes? (:err (cli (make-env root "linux" "fedora") "drift")) "drift supports arch and macos"))))

(deftest a-broken-module-is-skipped-with-its-name
  (fs/with-temp-dir [root {}]
    (let [env (make-env root "linux" "arch")]
      (module! (:repo env) "good" {:packages ["header"]} "(install)")
      (module! (:repo env) "bad" {} "(install (nope))")
      (with-redefs [exec/probe (fn [_ _] {:exit 0 :out "header\neditor\n"})]
        (let [{:keys [exit out err]} (cli env "drift")]
          (is (zero? exit))
          (is (= "editor\n" out))
          (is (str/includes? err "[WARNING] bad: skipped: ")))))))

(defn- fixture! [repo]
  (module! repo "base" {:packages ["header" "linux:scoped" "aur:aur-one" "jetbrains-mono" "cask:editor"
                                   "macos:someone/tap/tapped"]}
           "(requires (packages \"arch:required\" \"macos:mac-only\"))\n(install (packages \"arch:in-install\"))")
  (module! repo "desktop/mac" {:os #{:macos}} "(install)")
  (module! repo "other/linux" {:os #{:linux}} "(install)")
  (module! repo "test/fixture" {:packages ["zz-manual"]} "(install)"))

(defn- module! [repo module header body]
  (let [file (fs/file repo module "module.clj")]
    (fs/create-dirs (fs/parent file))
    (spit file (str "(dot.module/defmodule " (str/replace module "/" ".") " " (pr-str header) ")\n" body))))

(defn- make-env [root os-name distro]
  (let [vars {"HOME" (str (fs/path root "home"))
              "XDG_STATE_HOME" (str (fs/path root "state"))
              "DOT_OS" os-name
              "DOT_DISTRO" distro}]
    (assoc (os/platform vars) :repo (str (fs/path root "repo")) :host "testhost" :env vars)))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))
