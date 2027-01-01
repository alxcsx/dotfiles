(ns dot.exec-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is testing]]
            [dot.exec :as exec]
            [dot.main :as main]
            [dot.os :as os]
            [dot.step :as step]))

(declare put! fixture cli)

(deftest newly-installed-tools-resolve-in-later-steps-and-modules
  (fs/with-temp-dir [root {}]
    (let [ctx (fixture root)
          report (str (fs/path root "report"))]
      (doseq [module ["base" "backend"]]
        (fs/create-dirs (fs/path root module "shell"))
        (fs/copy (fs/path "dev" module "shell" "env.zsh") (fs/path root module "shell" "env.zsh")))
      (put! (fs/path root "tools" "module.clj")
            (str "(dot.module/defmodule tools {})\n"
                 "(install (step \"Install mise and a shim\" (sh \"/bin/sh\" \"setup.sh\"))\n"
                 "         (step \"Run newly installed mise\" (sh \"mise\" " (pr-str report) ")))"))
      (put! (fs/path root "setup.sh")
            (str "set -eu\nmkdir -p \"$XDG_BIN_HOME\" \"$MISE_DATA_DIR/shims\"\n"
                 "cat > \"$XDG_BIN_HOME/mise\" <<'SH'\n#!/bin/sh\nprintf '%s\\n' \"$CARGO_HOME\" > \"$1\"\nSH\n"
                 "cat > \"$MISE_DATA_DIR/shims/uv\" <<'SH'\n#!/bin/sh\n"
                 "printf '%s\\n' \"$UV_PYTHON_PREFERENCE\" \"$NPM_CONFIG_CACHE\" >> \"$1\"\nSH\n"
                 "chmod +x \"$XDG_BIN_HOME/mise\" \"$MISE_DATA_DIR/shims/uv\"\n"))
      (put! (fs/path root "consumer" "module.clj")
            (str "(dot.module/defmodule consumer {:needs [tools] :require [[dot.exec :as exec]]})\n"
                 "(requires (step \"Resolve and run mise tool\"\n"
                 "                 :when (exec/which \"uv\")\n"
                 "                 (sh \"uv\" " (pr-str report) ")))\n"
                 "(install)"))
      (let [{:keys [exit err]} (cli ctx "install" "consumer")]
        (is (zero? exit) err)
        (is (= (str (get-in ctx [:dirs :data]) "/cargo\n"
                    "system\n" (get-in ctx [:dirs :cache]) "/npm\n")
               (slurp report)))))))

(deftest elevation-is-lazy-and-keeps-the-tty-cache-alive
  (fs/with-temp-dir [root {}]
    (let [ctx (fixture root)
          normal {:desc "User action" :cmd ["true"]}
          elevated {:desc "Admin action" :cmd ["sudo" "id"]}
          skipped (assoc elevated :skip-if (constantly true))
          calls (atom [])
          renewed (promise)
          stopped (promise)
          tty? (atom true)
          auth-exit (atom 0)
          run! (fn [mode steps]
                 (binding [*err* (java.io.StringWriter.)]
                   (exec/with-session (assoc ctx :dry-run (= :dry-run mode))
                     #(step/run-steps! mode ctx steps))))]
      (with-redefs-fn
        {(ns-resolve 'dot.exec 'refresh-ms) 5
         #'proc/process (fn [{:keys [cmd in inherit]}]
                          (swap! calls conj cmd)
                          (delay
                            (case cmd
                              ["/bin/sh" "-c" "test -t 0"] (do (is (= :inherit in)) {:exit (if @tty? 0 1)})
                              ["sudo" "-v"] (do (is inherit) {:exit @auth-exit})
                              ["sudo" "-n" "-v"] (do (deliver renewed true)
                                                     (try @(promise)
                                                          (catch InterruptedException _ (deliver stopped true)))
                                                     {:exit 0})
                              {:exit 0})))}
        (fn []
          (testing "plan, dry-run, and satisfied steps do not touch sudo"
            (is (zero? (:exit (run! :plan [elevated]))))
            (is (zero? (:exit (run! :dry-run [elevated]))))
            (is (zero? (:exit (run! :run [normal skipped]))))
            (is (= [["true"]] @calls)))
          (testing "headless sudo never waits for a password"
            (reset! tty? false)
            (reset! calls [])
            (is (zero? (:exit (run! :run [elevated]))))
            (is (= [["/bin/sh" "-c" "test -t 0"] ["sudo" "-n" "id"]] @calls)))
          (testing "failed validation never runs the elevated command"
            (reset! tty? true)
            (reset! auth-exit 1)
            (reset! calls [])
            (is (= 1 (:exit (run! :run [elevated]))))
            (is (= [["/bin/sh" "-c" "test -t 0"] ["sudo" "-v"]] @calls)))
          (testing "authenticate once before elevation, renew during the run, and cancel on failure"
            (reset! auth-exit 0)
            (reset! calls [])
            (is (= 1 (:exit (run! :run [elevated elevated
                                        {:desc "Wait for a renewal, then fail"
                                         :fn (fn [_] (is (= true (deref renewed 2000 :timeout))) 1)}]))))
            (is (= true (deref stopped 2000 :timeout)))
            (is (= [["/bin/sh" "-c" "test -t 0"] ["sudo" "-v"] ["sudo" "id"] ["sudo" "id"]]
                   (remove #{["sudo" "-n" "-v"]} @calls)))))))))

(defn- put! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content))

(defn- fixture [root]
  (let [vars {"HOME" (str (fs/path root "home"))
              "XDG_BIN_HOME" (str (fs/path root "custom bin"))
              "MISE_DATA_DIR" (str (fs/path root "custom mise"))
              "PATH" "/usr/bin:/bin" "DOT_OS" "linux" "DOT_DISTRO" "debian"}]
    (assoc (os/platform vars) :host "fixture" :repo (str root) :module "fixture" :env vars :color? false)))

(defn- cli [ctx & args]
  (let [err (java.io.StringWriter.)]
    (binding [*err* err *out* (java.io.StringWriter.)]
      {:exit (main/run-cli! args (constantly ctx)) :err (str err)})))
