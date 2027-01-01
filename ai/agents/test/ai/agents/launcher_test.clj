(ns ai.agents.launcher-test
  "Launchers must load outside this repo, where bb.edn does not supply malli."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is testing]]))

(deftest launchers-load-outside-the-repo
  (fs/with-temp-dir [dir {}]
    (let [tools ["agent-quota" "agent-analytics" "agent-board" "agent-kit" "ask"]
          launch #(proc/process {:dir (str dir) :out :string :err :string :in ""
                                 :cmd [(str (fs/absolutize (fs/path "ai/agents/bin" %))) "--help"]})
          ;; The first one alone fills the dependency cache; several filling it at once break each other.
          warm (doto (launch (first tools)) deref)
          launches (into [warm] (map launch) (rest tools))]
      (doseq [[tool launched] (map vector tools launches)]
        (testing tool
          (let [{:keys [err]} @launched]
            (is (not (re-find #"Could not locate|FileNotFoundException" err)) err)))))))
