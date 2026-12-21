(ns agent.privileged-request-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private launcher (fs/real-path "ai/bin/privileged-request"))

(declare invoke)

(deftest check-through-symlink
  (fs/with-temp-dir [root {}]
    (let [link (fs/create-sym-link (fs/path root "request") launcher)
          {:keys [exit out err]} (invoke root link ["check"] "")]
      (is (= 1 exit) err)
      (is (= "Linux: no Polkit dialog available\n" out)))))

(deftest rejects-empty-and-headless-requests
  (fs/with-temp-dir [root {}]
    (let [{:keys [exit out err]} (invoke root launcher ["run" "empty"] " \t\n\n")]
      (is (= 2 exit))
      (is (= "" out))
      (is (= "privileged-request: empty script\n" err)))
    (let [{:keys [exit out err]} (invoke root launcher ["run" "headless"] "id\n")]
      (is (= 1 exit))
      (is (= "" out))
      (is (str/includes? err "Privileged request: headless\n--- script ---\nid\n--- end script ---\n"))
      (is (str/includes? err "privileged-request: Polkit dialog unavailable"))
      (is (empty? (fs/list-dir root))))))

(defn- invoke [root tool args stdin]
  @(proc/process {:cmd (into [(str tool)] args)
                  :dir (str root)
                  :env {"PATH" (str (fs/parent (fs/real-path (fs/which "bb"))))
                        "OSTYPE" "linux-gnu" "SSH_CONNECTION" "test" "TMPDIR" (str root)}
                  :in stdin :out :string :err :string}))
