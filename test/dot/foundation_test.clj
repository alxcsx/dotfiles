(ns dot.foundation-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.main :as main]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.resolve :as resolve]
            [dot.state :as state]))

(declare put! env module! raw-module! native! resolved cli)

(deftest platform-plans
  (fs/with-temp-dir [root {}]
    (let [janga (env root) derby (assoc janga :host "derby")
          mac (assoc janga :host "mac" :os "darwin" :distro "macos")]
      (native! janga)
      (module! janga "base" {})
      (raw-module! janga "term" {:depends [{:to "tiny" :kind :order-only :os "linux"}]})
      (doseq [[target selection] [[janga "term\n  tiny # desktop\n"]
                                  [derby "tiny\n"]
                                  [mac "term\ntiny\n"]]]
        (put! (resolve/host-file target) selection))
      (is (= {:exit 0 :out "base\ntiny\nterm\n" :err "+ base (required by tiny)\n"}
             (cli janga "--plan" "install")))
      (is (= {:exit 0 :out "base\ntiny\n" :err "+ base (required by tiny)\n"}
             (cli derby "--plan" "update")))
      (is (= {:exit 0 :out "term\ntiny\n" :err ""}
             (cli mac "--plan" "install")))
      (is (not (fs/exists? (:state-dir janga))))
      (is (not (fs/exists? (fs/path (:repo janga) "tiny" "marker")))))))

(deftest dependency-closure-and-order
  (fs/with-temp-dir [root {}]
    (let [e (env root) mac (assoc e :os "darwin" :distro "macos")]
      (raw-module! e "app" {:depends [{:to "helper" :kind :hard}
                                      {:to "shell" :kind :order-only}
                                      {:to "other" :kind :order-only :os "arch"}
                                      {:to "mac" :kind :hard :os "macos"}]})
      (module! e "helper" {:needs ["base"]})
      (doseq [m ["base" "shell" "other" "independent"]] (module! e m {}))
      (module! e "mac" {:os #{:macos :ubuntu}})
      (testing "closure preserves first-ready order, not DFS order"
        (is (= ["base" "helper" "app" "independent"] (resolved e ["app" "independent" "app"])))
        (is (= ["shell" "other" "app" "independent"]
               (resolved (assoc e :no-deps true) ["app" "shell" "other" "independent"])))
        (is (= ["app"] (resolved e ["app"] ["helper|installed|old"])))
        (is (= ["base" "helper" "mac" "app" "other"] (resolved mac ["app" "other"]))))
      (testing "explicit selection overrides installed dependency suppression"
        (is (= ["base" "helper" "app"] (resolved e ["app" "helper"] ["helper|installed"]))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Module mac only works on macos or ubuntu$"
                            (resolved e ["mac"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown module: absent$" (resolved e ["absent"])))
      (raw-module! e "bad" {:depends [{:to "absent" :kind :order-only :os "macos"}]})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown module: absent \(required by bad\)$"
                            (resolved (assoc e :no-deps true) ["bad"])))
      (module! e "base" {:after ["app"]})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Dependency cycle prevents ordering: app helper base$"
                            (resolved e ["app" "independent"]))))))

(deftest state-and-status
  (fs/with-temp-dir [root {}]
    (let [{:keys [state-file state-dir] :as e} (env root)
          e (assoc e :state-file (str (fs/path root "override" "state.txt")))
          file (:state-file e)]
      (doseq [m ["kept" "tiny" "new"]] (module! e m {}))
      (put! file "kept|pending\n\nold|installed\ntiny|missing\ntiny|installed|extra\nkept|installed-custom")
      (state/write-installed! e "tiny")
      (is (= ["kept|pending" "kept|installed-custom" "tiny|installed"] (state/read-state e)))
      (is (= "kept|pending\nkept|installed-custom\ntiny|installed\n" (slurp file)))
      (is (not (fs/exists? state-file)))
      (put! (resolve/host-file e) "tiny\nnew\n")
      (is (= {:exit 0 :err "" :out (str "module         | state\ntiny           | installed\n"
                                        "new            | missing\nkept           | extra\nkept           | extra\n")}
             (cli e "status" "ignored")))
      (let [missing (assoc e :host "missing")
            message (str "No module list for missing; create " (resolve/host-file missing) "\n")]
        (is (= {:exit 1 :out "" :err (str "[!] " message)} (cli missing "--plan" "install")))
        (is (= (str "[WARNING] " message) (:err (cli missing "status")))))
      (is (not (fs/exists? state-dir)))
      (state/remember-host! e)
      (state/remember-host! (assoc e :host "derby"))
      (is (= "janga\n" (slurp (fs/file state-dir "host")))))))

(deftest host-lookup-priority
  (fs/with-temp-dir [root {}]
    (let [mac (assoc (env root) :os "darwin" :distro "macos")
          host-file (fs/file (:state-dir mac) "host")
          scutil ["scutil" "--get" "LocalHostName"]
          hostname ["hostname" "-s"]
          uname ["uname" "-n"]]
      (put! host-file " DeRBy .example\nignored")
      (is (= "janga" (os/host mac " JAN GA.site " #(throw (ex-info "unexpected probe" {:argv %})))))
      (is (= "derby" (os/host mac nil #(throw (ex-info "unexpected probe" {:argv %})))))
      (fs/delete host-file)
      (is (= "mac" (os/host mac nil {scutil "MAC.local" hostname "wrong"})))
      (is (= "short" (os/host mac nil {scutil "" hostname "SHORT.site" uname "wrong"})))
      (is (= "last" (os/host mac nil {uname "LAST.site"})))
      (is (= "short" (os/host (assoc mac :os "linux") nil {scutil "wrong" hostname "SHORT.site"})))
      (is (nil? (os/host mac nil {hostname "" uname "wrong"})))
      (is (= "darwin" (:os (os/platform {"DOT_OS" "macos"})))))))

(deftest dry-run-previews-without-installing
  (fs/with-temp-dir [root {}]
    (let [{:keys [repo state-dir state-file] :as e} (env root)
          marker (fs/file repo "tiny" "marker")]
      (native! e)
      (module! e "base" {})
      (let [result (cli e "--no-deps" "--dry-run" "install" "tiny")]
        (is (zero? (:exit result)))
        (is (str/includes? (:err result) "[DRY-RUN] Would execute: Write a fixture marker")))
      (is (not (fs/exists? marker)))
      (is (not (fs/exists? state-dir)))
      (is (zero? (:exit (cli e "--no-deps" "install" "tiny"))))
      (is (= "ran\n" (slurp marker)))
      (is (= "tiny|installed\n" (slurp state-file))))))

(deftest zsh-migrations-respect-zdotdir-and-back-up-config
  (fs/with-temp-dir [root {}]
    (let [zdot (str (fs/path root "custom zsh"))
          e (assoc (env root) :env {"ZDOTDIR" zdot})
          rc (fs/file zdot ".zshrc.local")
          snippet (fs/file zdot ".dotsh" "old.sh")
          default-snippet (fs/file (get-in e [:dirs :config]) "zsh" ".dotsh" "untouched.sh")
          original (str "keep before\n# >>> dotfiles tiny module >>>\nsource old.sh\n"
                        "# <<< dotfiles tiny module <<<\nkeep after\n")
          backup (str (:state-dir e) "/backups" rc)
          marker (fs/file (:repo e) "tiny" "marker")
          args ["--no-deps" "install" "tiny"]]
      (native! e)
      (module! e "base" {})
      (put! rc original)
      (put! snippet "old")
      (put! default-snippet "untouched")
      (is (= {:exit 0 :err "" :out "tiny\n"} (apply cli e "--plan" args)))
      (let [{:keys [exit err]} (apply cli e "--dry-run" args)]
        (is (zero? exit))
        (is (re-find #"(?s)\[migrations:1\].*Would execute:.*\[migrations:2\].*Would backup target.*\[tiny:1\]" err)))
      (is (= original (slurp rc)))
      (is (fs/exists? snippet))
      (is (not (fs/exists? (:state-dir e))))
      (is (not (fs/exists? marker)))
      (is (zero? (:exit (apply cli e args))))
      (is (= "keep before\nkeep after\n" (slurp rc)))
      (is (= original (slurp backup)))
      (is (not (fs/exists? snippet)))
      (is (= "untouched" (slurp default-snippet)))
      (is (= "ran\n" (slurp marker)))
      (let [{:keys [exit err]} (apply cli e args)]
        (is (zero? exit))
        (is (= 2 (count (re-seq #"\[NOOP\]" err)))))
      (is (= original (slurp backup))))))

(deftest macos-compat-runs-before-migrations
  (fs/with-temp-dir [root {}]
    (let [e (assoc (env root) :os "darwin" :distro "macos")
          args ["--no-deps" "install" "tiny"]
          brew "/opt/homebrew/bin/brew"
          calls (atom [])
          process (fn [{:keys [cmd]}]
                    (swap! calls conj cmd)
                    (delay (case (first cmd)
                             "/bin/sh" {:exit 1}
                             "curl" {:exit 0 :out "fixture installer"}
                             "/bin/bash" {:exit 0}
                             "/opt/homebrew/bin/brew" {:exit (if (= "ls" (second cmd)) 1 0)}
                             (throw (ex-info "Unexpected command" {:cmd cmd})))))]
      (native! e)
      (module! e "base" {})
      (with-redefs [os/arch (constantly "arm64")
                    pkg/brew-executable #(when (some (fn [cmd] (= "/bin/bash" (first cmd))) @calls) brew)
                    fs/which (fn [program & _] (when (= brew program) brew))
                    proc/process process]
        (is (= {:exit 0 :err "" :out "tiny\n"} (apply cli e "--plan" args)))
        (let [{:keys [exit err]} (apply cli e "--dry-run" args)]
          (is (zero? exit))
          (is (re-find (re-pattern (str "(?s)macOS Requirements.*\\[core:1\\].*Install Homebrew.*\\[core:2\\].*gnu-sed"
                                        ".*Migrations.*\\[migrations:1\\].*\\[tiny:1\\]"))
                       err))
          (is (empty? @calls))
          (is (not (fs/exists? (:state-dir e)))))
        (let [{:keys [exit err]} (apply cli e args)]
          (is (zero? exit) err)
          (is (re-find #"(?s)\[core:2\].*\[OK\] \[core:2\].*\[migrations:1\].*\[tiny:1\]" err))
          (is (= ["curl" "/bin/sh" "/bin/bash"] (mapv first (take 3 @calls))))
          (is (= [brew "install" "gnu-sed" "coreutils" "grep" "gnu-tar" "findutils" "gawk" "make"]
                 (peek @calls))))))))

(deftest failed-module-is-not-recorded
  (fs/with-temp-dir [root {}]
    (let [{:keys [repo] :as e} (env root)]
      (put! (fs/file repo "fails" "module.clj")
            (str "(dot.module/defmodule fails {})\n"
                 "(install (step \"Fail the module\" false))"))
      (native! e)
      (module! e "base" {})
      (is (= 1 (:exit (cli e "--no-deps" "install" "fails" "tiny"))))
      (is (empty? (state/read-state e)))
      (let [{:keys [exit err]} (cli e "--no-deps" "--no-halt" "install" "fails" "tiny")]
        (is (= 1 exit))
        (is (str/includes? err "[!] Failed modules: fails"))
        (is (= ["tiny|installed"] (state/read-state e)))))))

(deftest cli-rejects-invalid-arguments
  (let [unused #(throw (ex-info "environment should not be loaded" {}))]
    (doseq [[args message] [[["--bogus"] "Unknown global flag: --bogus"]
                            [["update" "tiny"] "update does not accept module names; use install instead."]
                            [["status" "--plan"] "--plan requires install or update."]]]
      (let [err (java.io.StringWriter.)]
        (is (= 1 (binding [*err* err] (main/run-cli! args unused))))
        (is (= (str "[!] " message "\n") (str err)))))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit file content))

(defn- env [root]
  (let [repo (str (fs/path root "repo"))]
    (assoc (os/platform {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch"})
           :repo repo :host "janga" :env {} :color? false)))

(defn- module! [{:keys [repo]} name header]
  (put! (fs/file repo name "module.clj")
        (str "(dot.module/defmodule " name " " (pr-str header) ")\n(install)")))

(defn- raw-module! [{:keys [repo]} name metadata]
  (put! (fs/file repo name "module.clj")
        (str "(dot.module/defmodule " name " {})\n"
             "(dot.module/declare-header! "
             (pr-str (assoc metadata :packages (or (:packages metadata) []))) ")\n"
             "(install)")))

(defn- native! [{:keys [repo]}]
  (put! (fs/file repo "tiny" "module.clj") (slurp "test/dot/fixtures/tiny/module.clj")))

(defn- resolved [env modules & [rows]]
  (:modules (resolve/plan env modules rows)))

(defn- cli [env & args]
  (let [err (java.io.StringWriter.)
        result (binding [*err* err *out* (java.io.StringWriter.)]
                 (let [exit (main/run-cli! args (constantly env))]
                   {:exit exit :out (str *out*)}))]
    (assoc result :err (str err))))
