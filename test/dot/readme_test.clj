(ns dot.readme-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.catalog :as catalog]))

(deftest every-module-has-a-linked-readme
  (let [index (slurp "README.md")
        modules (map :id (catalog/discover "."))]
    (is (seq modules))
    (doseq [module modules
            :let [readme (str module "/README.md")]]
      (is (fs/exists? readme) (str module " has no README.md"))
      (is (str/includes? index (str "](" readme ")")) (str "README.md does not link " readme)))))
