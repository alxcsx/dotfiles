(ns dot.doctor-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.exec :as exec]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]))

(declare make-env cli put! link! snapshot pending)

(def ^:private tool-module
  "(dot.module/defmodule tool {:needs [lib] :require [[babashka.fs :as fs] [dot.systemd :as systemd]]})
   (install
     (systemd/systemd-enable (ctx) {:user? true} \"user.timer\")
     (step \"never run\" (spit (str (home \"ran\")) \"\")))
   (dot.module/checks {:desc \"touch done\" :ok (fs/exists? (home \"done\"))})")

(def ^:private lib-module
  "(dot.module/defmodule lib {:require [[dot.systemd :as systemd]]})
   (install (systemd/systemd-enable (ctx) \"system.service\"))")

(deftest reports-each-kind-of-problem
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          {:keys [home config bin units]} (:dirs env)
          repo (:repo env)
          gone (str (fs/path repo "gone"))
          calls (atom [])
          down (atom #{})]
      (put! (fs/file repo "tool" "module.clj") tool-module)
      (put! (fs/file repo "lib" "module.clj") lib-module)
      (put! (fs/file repo "hosts" "testhost" "modules") "tool\n")
      (put! (fs/file home "done") "")
      (with-redefs [exec/probe-ok? (fn [cmd]
                                     (swap! calls conj cmd)
                                     (not-any? @down cmd))]
        (testing "a healthy host, and links doctor must leave out"
          (link! (fs/path home ".outside") (str (fs/path root "elsewhere")))
          (link! (fs/path config "a" "b" "c" "d" "e" "too-deep") gone)
          (link! (fs/path home "sub" "below-home") gone)
          (link! (fs/path bin "fine") (str (fs/path repo "tool" "module.clj")))
          (is (= {:exit 0 :out "[OK] No problems found.\n" :err ""} (cli env "doctor"))))
        (testing "dangling links in every scanned directory"
          (let [links [(fs/path home ".top")
                       (fs/path config "a" "b" "deep")
                       (fs/path bin "tool")
                       (fs/path units "x.service")
                       (fs/path config "zsh" "conf.d" "rc" "tool.zsh")]]
            (doseq [link links]
              (link! link gone))
            (link! (fs/path home ".relative") "../repo/gone")
            (let [{:keys [exit out]} (cli env "doctor")]
              (is (= 1 exit))
              (is (= 6 (count (str/split-lines out))))
              (doseq [link (conj links (fs/path home ".relative"))]
                (is (str/includes? out (str "dangling link " link " -> ")))))
            (doseq [link (conj links (fs/path home ".relative"))]
              (fs/delete link))))
        (testing "units of listed modules and their dependencies"
          (reset! calls [])
          (reset! down #{"is-active"})
          (let [{:keys [exit out]} (cli env "doctor")]
            (is (= 1 exit))
            (is (= "[!] unit system.service is not active\n[!] unit user.timer (user) is not active\n" out)))
          (is (some #{["systemctl" "--user" "is-enabled" "--quiet" "user.timer"]} @calls))
          (is (some #{["systemctl" "is-enabled" "--quiet" "system.service"]} @calls))
          (reset! down #{"is-enabled"})
          (is (str/includes? (:out (cli env "doctor")) "unit user.timer (user) is not enabled\n"))
          (reset! down #{"show-environment" "is-active"})
          (is (= "[!] cannot check user units: no user session bus\n[!] unit system.service is not active\n"
                 (:out (cli env "doctor"))))
          (reset! down #{}))
        (testing "pending manual steps, without writing or running steps"
          (fs/delete (fs/path home "done"))
          (let [before (snapshot root)
                {:keys [exit out]} (cli env "doctor")]
            (is (= 1 exit))
            (is (= "[!] tool: pending: touch done\n" out))
            (is (= before (snapshot root)))))))))

(deftest rejects-arguments
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (doseq [command ["doctor" "drift"]]
        (is (str/includes? (:err (cli env command "tool")) "does not accept module names"))
        (is (str/includes? (:err (cli env "--plan" command)) "--plan requires"))
        (is (str/includes? (:out (cli env "help")) (str "\n  " command " ")))))))

(deftest server-and-backup-manual-steps
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          {:keys [config bin units]} (:dirs env)
          server (fs/canonicalize "arch/server")]
      (with-redefs [exec/probe-ok? (constantly false)]
        (is (= 3 (count (pending env "arch/server"))))
        (is (= 4 (count (pending env "extra/backup")))))
      (link! (fs/path bin "svc") (str (fs/path server "bin" "svc")))
      (link! (fs/path config "containers" "systemd" "caddy.container")
             (str (fs/path server "services" "caddy" "caddy.container")))
      (link! (fs/path units "cloudflared.service")
             (str (fs/path server "services" "cloudflared" "cloudflared.service")))
      (put! (fs/file config "restic" "backup.conf") "export RESTIC_REPOSITORY=rclone:a:b\n")
      (put! (fs/file config "restic" "password") "x")
      (with-redefs [exec/probe-ok? (constantly true)]
        (is (= [] (pending env "arch/server")))
        (is (= [] (pending env "extra/backup"))))
      (put! (fs/file config "restic" "backup.conf") "# RESTIC_REPOSITORY=\n")
      (with-redefs [exec/probe-ok? (constantly true)]
        (is (= ["Write ~/.config/restic/backup.conf with RESTIC_REPOSITORY"] (pending env "extra/backup")))))))

(defn- make-env [root]
  (let [vars {"HOME" (str (fs/path root "home"))
              "XDG_STATE_HOME" (str (fs/path root "state"))
              "DOT_OS" "linux"
              "DOT_DISTRO" "arch"}
        repo (str (fs/path root "repo"))]
    (fs/create-dirs repo)
    (assoc (os/platform vars) :repo repo :host "testhost" :env vars)))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))

(defn- link! [link target]
  (fs/create-dirs (fs/parent link))
  (fs/create-sym-link link target))

(defn- snapshot [root]
  (set (map str (fs/glob root "**" {:hidden true}))))

(defn- pending [env module]
  (let [checks (:checks (module/load-module module))]
    (mapv :desc (remove :ok (checks (assoc env :module module))))))
