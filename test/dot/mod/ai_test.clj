(ns dot.mod.ai-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]
            [dot.step :as step]))
(def ^:private repo (str (fs/canonicalize ".")))

(declare make-env cli refuse-execution)

(deftest plan-matches-expected-order
  (fs/with-temp-dir [root {}]
    (doseq [host ["janga" "derby"]]
      (let [{:keys [exit out err]} (cli (make-env root {:host host}) "--plan" "install" "ai/agents")]
        (is (zero? exit) err)
        (is (= "dev/runtimes\nai/agents\n" out))))))

(deftest dry-run-covers-ai-steps-without-side-effects
  (doseq [host ["janga" "derby"]]
    (testing host
      (fs/with-temp-dir [root {}]
        (let [env (make-env root {:host host})
              {:keys [exit err]} (cli env "--dry-run" "--no-deps" "install" "ai/agents")]
          (is (zero? exit) err)
          (is (str/includes? err "=== [ Module: ai/agents ] ==="))
          (doseq [text ["Install packages: claude-code cc-switch"
                        "Install ast-grep@latest through mise"
                        "Install or update pgcli (uv)"
                        "Install or update gdtoolkit==4.* (uv)"
                        "Install or update omp"
                        "Merge Claude Code settings"
                        "Install Claude Code plugins"
                        "Sync agent kits"
                        "Remove stale links"
                        "Log in to OpenCode Go (omp)"
                        "Shell module 'ai-agents' (env)"]]
            (is (str/includes? err text) (str "missing " text)))
          (is (not (fs/exists? (fs/path root "state")))))))))

(deftest herdr-app-installer-runs-only-when-the-app-is-missing
  (fs/with-temp-dir [root {}]
    (let [env (make-env root {:host "janga"})
          dir (str (fs/path repo "extra/herdr"))
          ctx (assoc env :module "extra/herdr" :module-dir dir)
          app (first (filter #(= "Install or update Herdr app (GUI)" (:desc %))
                             ((:install (module/load-module dir)) ctx)))]
      (with-redefs [fs/which (fn [cmd] (when (= cmd "herdr-app") "/usr/bin/herdr-app"))]
        (is ((:skip-if app) ctx)))
      (with-redefs [fs/which (constantly nil)
                    fs/directory? (constantly false)]
        (is (not ((:skip-if app) ctx)))))))

(deftest herdr-needs-agents
  (fs/with-temp-dir [root {}]
    (let [{:keys [exit out err]} (cli (make-env root {:host "janga"}) "--plan" "install" "extra/herdr")]
      (is (zero? exit) err)
      (is (str/ends-with? out "ai/agents\nextra/herdr\n")))))

(deftest deep-merge-patch-semantics
  (testing "recursive map merge and vector/scalar replacement"
    (is (= {"a" {"x" 1 "y" 2 "z" 3} "v" [3 4] "s" "new"}
           (module/deep-merge-patch
            {"a" {"x" 1 "y" 0} "v" [1 2] "s" "old"}
            {"a" {"y" 2 "z" 3} "v" [3 4] "s" "new"}))))
  (testing "nil removes keys top-level and nested"
    (is (= {"keep" 1 "nested" {"a" 1}}
           (module/deep-merge-patch
            {"keep" 1 "drop" 2 "nested" {"a" 1 "b" 2}}
            {"drop" nil "nested" {"b" nil}}))))
  (testing "non-map target replaced by map patch"
    (is (= {"a" {"x" 1}}
           (module/deep-merge-patch {"a" 42} {"a" {"x" 1 "y" nil}})))))

(deftest merge-json-step-host-overlay-and-skip
  (fs/with-temp-dir [root {}]
    (let [mod-dir (fs/path root "mod")
          dest (fs/path root "dest" "settings.json")
          base-file (fs/path mod-dir "claude" "settings.json")
          overlay-file (fs/path mod-dir "hosts" "janga" "claude" "settings.json")
          ctx {:module-dir (str mod-dir) :host "janga"}]
      (fs/create-dirs (fs/parent base-file))
      (fs/create-dirs (fs/parent overlay-file))
      (fs/create-dirs (fs/parent dest))
      (spit (str dest) (json/generate-string {"existing" true "removeMe" "yes" "nested" {"a" 1 "b" 2}}))
      (spit (str base-file) (json/generate-string {"model" "opus" "removeMe" nil "nested" {"b" 20 "c" 30} "arr" [1 2]}))
      (spit (str overlay-file) (json/generate-string {"model" "sonnet" "nested" {"c" nil "d" 40} "arr" [3]}))

      (let [{:keys [desc skip-if fn]} (module/merge-json-step "Merge test settings" "claude/settings.json" dest)]
        (is (= "Merge test settings" desc))
        (is (false? (skip-if ctx)))
        (fn ctx)
        (is (= {"existing" true
                "model" "sonnet"
                "nested" {"a" 1 "b" 20 "d" 40}
                "arr" [3]}
               (json/parse-string (slurp (str dest)))))
        (is (true? (skip-if ctx))))

      (testing "other host without overlay ignores janga overlay"
        (let [derby-ctx {:module-dir (str mod-dir) :host "derby"}
              derby-dest (fs/path root "dest" "derby.json")
              {:keys [skip-if fn]} (module/merge-json-step "Merge derby" "claude/settings.json" derby-dest)]
          (is (false? (skip-if derby-ctx)))
          (fn derby-ctx)
          (is (= {"model" "opus" "nested" {"b" 20 "c" 30} "arr" [1 2]}
                 (json/parse-string (slurp (str derby-dest)))))
          (is (true? (skip-if derby-ctx)))))

      (testing "no-op skip when destination already matches"
        (let [noop-dest (fs/path root "dest" "noop.json")
              _ (spit (str noop-dest) (json/generate-string {"model" "sonnet" "nested" {"b" 20 "d" 40} "arr" [3] "extra" 1}))
              {:keys [skip-if]} (module/merge-json-step "Noop" "claude/settings.json" noop-dest)]
          (is (true? (skip-if ctx))))))))

(defn- make-env [root {:keys [os distro host]}]
  (let [vars {"HOME" (str (fs/path root "home"))
              "XDG_CONFIG_HOME" (str (fs/path root "config"))
              "XDG_CACHE_HOME" (str (fs/path root "cache"))
              "XDG_DATA_HOME" (str (fs/path root "data"))
              "XDG_BIN_HOME" (str (fs/path root "bin"))
              "XDG_STATE_HOME" (str (fs/path root "state"))
              "DOT_OS" (or os "linux")
              "DOT_DISTRO" (or distro "arch")}
        base (os/platform vars)]
    (assoc base
           :repo repo
           :host (or host "janga")
           :env vars)))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (with-redefs-fn {#'step/execute! refuse-execution}
               #(binding [*out* out *err* err]
                  (main/run-cli! (vec args) (constantly env))))]
    {:exit exit :out (str out) :err (str err)}))

(defn- refuse-execution
  "Stands in for step/execute!, so a broken dry run fails here instead of changing this machine."
  [_ {:keys [desc]}]
  (throw (ex-info (str "Dry run executed: " desc) {})))
