(ns dot.catalog-test
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.catalog :as catalog]
            [dot.module :as module]
            [dot.state :as state]))

(declare put!)

(deftest discovers-modules-at-any-depth
  (fs/with-temp-dir [root {}]
    (doseq [dir ["b" "group/a" "src/no" "test/fixtures/no" ".hidden/no" "group/src"]]
      (put! (fs/path root dir "module.clj") ""))
    (let [found (catalog/discover root)]
      (is (= ["b" "group/a" "group/src"] (map :id found)))
      (is (= [(str (fs/path (fs/normalize root) "group" "a"))] (keep #(when (= "group/a" (:id %)) (:dir %)) found)))
      (is (= #{(str (fs/normalize root))} (set (map :source found)))))))

(deftest a-module-requires-its-own-src
  (fs/with-temp-dir [root {}]
    (put! (fs/path root "own" "src" "own_src" "greeting.clj") "(ns own-src.greeting) (def text \"hi\")")
    (put! (fs/path root "own" "module.clj")
          "(dot.module/defmodule own {:require [[own-src.greeting :as greeting]]})\n(install (step greeting/text (sh \"true\")))")
    (let [{:keys [install]} (module/load-module (str (fs/path root "own")))]
      (is (= ["hi"] (map :desc (install {}))))
      (is (str/includes? (cp/get-classpath) (str (fs/path root "own" "src")))))))

(deftest unknown-header-keys-are-rejected
  (fs/with-temp-dir [root {}]
    (put! (fs/path root "typo" "module.clj") "(dot.module/defmodule typo {:need [x]})\n(install)")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown header keys in typo: :need"
                          (module/load-module (str (fs/path root "typo")))))))

(deftest installed-rows-of-missing-modules-stay
  (fs/with-temp-dir [root {}]
    (put! (fs/path root "here" "module.clj") "")
    (put! (fs/path root "state.txt") "gone/away|installed|abc\n")
    (let [env {:repo (str root) :state-file (str (fs/path root "state.txt"))}]
      (state/write-installed! env "here")
      (is (= ["gone/away" "here"] (map state/row-module (state/read-state env)))))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))
