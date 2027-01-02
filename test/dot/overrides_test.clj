(ns dot.overrides-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [dot.module :as module]))

(declare put! load!)

(deftest files-resolve-host-then-override-then-module
  (fs/with-temp-dir [root {}]
    (let [dir (fs/path root "modules" "g" "app")
          config (fs/path root "config")
          ctx {:module "g/app" :config-root (str config) :host "box"}
          own (fs/path dir "a.conf")
          shared (fs/path config "overrides" "g" "app" "a.conf")
          hosted (fs/path config "hosts" "box" "g" "app" "a.conf")]
      (put! (fs/path dir "module.clj")
            "(dot.module/defmodule g.app {})\n(install (link \"a.conf\" :into (config \"app\")) (link-tree \"tree\" (config \"app\")))")
      (put! own "own")
      (put! (fs/path dir "tree" "one") "own")
      (put! (fs/path dir "tree" "two") "own")
      (let [sources (fn [ctx]
                      (into {} (for [{:keys [cmd]} (load! dir ctx root)
                                     :when (= "ln" (first cmd))]
                                 [(str (fs/file-name (peek cmd))) (nth cmd 2)])))]
        (is (= (str own) (get (sources ctx) "a.conf")))
        (put! shared "override")
        (is (= (str shared) (get (sources ctx) "a.conf")))
        (put! hosted "host")
        (is (= (str hosted) (get (sources ctx) "a.conf")))
        (is (= (str shared) (get (sources (assoc ctx :host "other")) "a.conf")))
        (testing "a folder is combined file by file"
          (put! (fs/path config "overrides" "g" "app" "tree" "two") "override")
          (put! (fs/path config "hosts" "box" "g" "app" "tree" "three") "host")
          (let [links (sources ctx)]
            (is (= ["own" "override" "host"] (map #(slurp (get links %)) ["one" "two" "three"])))))))))

(deftest json-settings-layer-override-and-host
  (fs/with-temp-dir [root {}]
    (let [dir (fs/path root "modules" "app")
          config (fs/path root "config")
          dest (fs/path root "out.json")
          ctx {:module "app" :module-dir (str dir) :config-root (str config) :host "box"}
          merged (fn []
                   (let [{:keys [skip-if] run :fn} (module/merge-json-step "Merge" "s.json" dest)]
                     (when-not (skip-if ctx) (run ctx))
                     (json/parse-string (slurp (str dest)))))]
      (put! (fs/path dir "s.json") "{\"from\": \"module\", \"kept\": 1}")
      (put! (fs/path config "overrides" "app" "s.json") "{\"from\": \"override\"}")
      (is (= {"from" "override"} (merged)))
      (put! (fs/path config "hosts" "box" "app" "s.json") "{\"extra\": true}")
      (is (= {"from" "override" "extra" true} (merged))))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))

(defn- load! [dir ctx root]
  (let [{:keys [install]} (module/load-module (str dir))]
    (install (assoc ctx :dirs {:config (str (fs/path root "xdg"))}))))
