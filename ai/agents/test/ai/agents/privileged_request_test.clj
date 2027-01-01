(ns ai.agents.privileged-request-test
  "The launcher resolves symlinks but never runs an unreviewed script."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private launcher (fs/real-path "ai/agents/bin/privileged-request"))

(declare invoke)

(deftest check-through-symlink
  (fs/with-temp-dir [root {}]
    (let [link (fs/create-sym-link (fs/path root "request") launcher)
          {:keys [exit out err]} (invoke root link ["check"] "")]
      (is (= [1 ""] [exit err]))
      (is (str/includes? out "Polkit")))))

(deftest rejects-empty-and-headless-requests
  (fs/with-temp-dir [root {}]
    (let [marker (str (fs/path root "ran"))
          script (str "echo ran > '" marker "'")]
      (is (= 2 (:exit (invoke root launcher ["run" "empty"] " \t\n\n"))))
      (let [{:keys [exit err]} (invoke root launcher ["run" "review this"] (str script "\n"))]
        (is (= 1 exit) err)
        (is (str/includes? err "review this"))
        (is (str/includes? err script)))
      (is (not (fs/exists? marker)))
      (is (empty? (fs/list-dir root)) "no privileged script is left on disk"))))

(defn- invoke [root tool args stdin]
  @(proc/process {:cmd (into [(str tool)] args)
                  :dir (str root)
                  :env {"PATH" (str (fs/parent (fs/real-path (fs/which "bb"))))
                        "OSTYPE" "linux-gnu" "SSH_CONNECTION" "test" "TMPDIR" (str root)}
                  :in stdin :out :string :err :string}))
