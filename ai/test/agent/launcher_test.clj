(ns agent.launcher-test
  "Launchers must load outside this repo, where bb.edn does not supply malli."
  (:require [agent.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is testing]]))

(deftest launchers-load-outside-the-repo
  (fs/with-temp-dir [dir {}]
    (doseq [tool ["agent-quota" "agent-analytics" "agent-board" "agent-kit" "ask"]]
      (testing tool
        (let [{:keys [err]} (proc/shell {:dir (str dir) :out :string :err :string :in "" :continue true}
                                        (str (fs/absolutize (fs/path "ai" "bin" tool))) "--help")]
          (is (not (re-find #"Could not locate|FileNotFoundException" err)) err))))))

(deftest blank-json-uses-the-fallback
  (is (= {} (state/parse-json "" {})))
  (is (= {} (state/parse-json " \n" {}))))
