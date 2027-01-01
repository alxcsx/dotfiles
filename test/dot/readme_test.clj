(ns dot.readme-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest every-module-has-a-linked-readme
  (let [index (slurp "README.md")
        ;; glob skips hidden folders such as the lint hooks; test fixtures are not modules.
        modules (->> (fs/glob "." "**/module.clj")
                     (map (comp str #(fs/relativize "." %) fs/parent fs/normalize))
                     (remove #(str/starts-with? % "test/")))]
    (is (seq modules))
    (doseq [module modules
            :let [readme (str module "/README.md")]]
      (is (fs/exists? readme) (str module " has no README.md"))
      (is (str/includes? index (str "](" readme ")")) (str "README.md does not link " readme)))))
