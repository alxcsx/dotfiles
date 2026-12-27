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
(def ^:private ai-dir (str (fs/path repo "ai")))
(def ^:private manifest (module/load-module ai-dir))

(declare make-env cli)

(deftest manifest-satisfies-contract
  (is (map? manifest))
  (is (= [{:to "dev" :kind :hard} {:to "zsh" :kind :order-only}] (:depends manifest)))
  (is (= [] (:os manifest)))
  (is (fn? (:requires manifest)))
  (is (fn? (:install manifest))))

(deftest plan-matches-expected-order
  (fs/with-temp-dir [root {}]
    (testing "janga"
      (let [{:keys [exit out err]} (cli (make-env root {:host "janga"}) "--plan" "install" "ai")]
        (is (zero? exit) err)
        (is (= "dev\nai\n" out))))
    (testing "derby"
      (let [{:keys [exit out err]} (cli (make-env root {:host "derby"}) "--plan" "install" "ai")]
        (is (zero? exit) err)
        (is (= "dev\nai\n" out))))))

(deftest dry-run-step-sequences
  (doseq [host ["janga" "derby"]]
    (testing (str "dry-run ai on " host)
      (fs/with-temp-dir [root {}]
        (let [env (make-env root {:host host})
              {:keys [exit err]} (cli env "--dry-run" "--no-deps" "install" "ai")
              ctx (assoc env :module "ai" :module-dir ai-dir :dry-run true)
              req (step/run-steps! :dry-run ctx ((:requires manifest) ctx))
              inst (step/run-steps! :dry-run ctx (:next-number req) ((:install manifest) ctx))
              req-descs (mapv :desc (:results req))
              inst-descs (mapv :desc (:results inst))]
          (is (zero? exit) err)
          (is (str/includes? err "=== [ Module: ai ] ==="))
          (is (zero? (:exit req)))
          (is (zero? (:exit inst)))
          (is (some #(str/includes? % "claude-code") req-descs))
          (is (some #(str/includes? % "ast-grep@latest") req-descs))
          (is (some #(str/includes? % "pgcli") req-descs))
          (is (some #(str/includes? % "gdtoolkit==4.*") req-descs))
          (is (some #(= "Install or update omp" %) inst-descs))
          (is (some #(= "Merge Claude Code settings" %) inst-descs))
          (is (some #(= "Install Claude Code plugins" %) inst-descs))
          (is (some #(= "Sync agent kits" %) inst-descs))
          (is (some #(= "Remove stale links" %) inst-descs))
          (is (some #(= "Log in to OpenCode Go (omp)" %) inst-descs)))))))

(deftest deep-merge-patch-semantics
  (testing "recursive map merge and vector/scalar replacement"
    (is (= {"a" {"x" 1 "y" 2 "z" 3} "v" [3 4] "s" "new"}
           (ai/deep-merge-patch
            {"a" {"x" 1 "y" 0} "v" [1 2] "s" "old"}
            {"a" {"y" 2 "z" 3} "v" [3 4] "s" "new"}))))
  (testing "nil removes keys top-level and nested"
    (is (= {"keep" 1 "nested" {"a" 1}}
           (ai/deep-merge-patch
            {"keep" 1 "drop" 2 "nested" {"a" 1 "b" 2}}
            {"drop" nil "nested" {"b" nil}}))))
  (testing "non-map target replaced by map patch"
    (is (= {"a" {"x" 1}}
           (ai/deep-merge-patch {"a" 42} {"a" {"x" 1 "y" nil}})))))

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

      (let [{:keys [desc skip-if fn]} (ai/merge-json-step "Merge test settings" "claude/settings.json" dest)]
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
              {:keys [skip-if fn]} (ai/merge-json-step "Merge derby" "claude/settings.json" derby-dest)]
          (is (false? (skip-if derby-ctx)))
          (fn derby-ctx)
          (is (= {"model" "opus" "nested" {"b" 20 "c" 30} "arr" [1 2]}
                 (json/parse-string (slurp (str derby-dest)))))
          (is (true? (skip-if derby-ctx)))))

      (testing "no-op skip when destination already matches"
        (let [noop-dest (fs/path root "dest" "noop.json")
              _ (spit (str noop-dest) (json/generate-string {"model" "sonnet" "nested" {"b" 20 "d" 40} "arr" [3] "extra" 1}))
              {:keys [skip-if]} (ai/merge-json-step "Noop" "claude/settings.json" noop-dest)]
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
           :host (or host "janga"))))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))
