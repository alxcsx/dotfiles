(ns ai.agents.private-test
  "Local-only mode: what turns it on, and what the parent may learn of a held report."
  (:require [ai.agents.ask :as ask]
            [ai.agents.private :as private]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest toggle-holds-per-terminal-and-env-cannot-be-switched-off
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root) "HC_TERMINAL_ID" "t1"}
          run (fn [env action] (with-out-str (ask/run-cli ["--local-only" action] (ask/context env {:cwd (str root)}))))]
      (is (not (private/on? env "t1")))
      (run env "on")
      (is (private/on? env "t1"))
      (is (not (private/on? env "t2")))
      (run env "off")
      (is (not (private/on? env "t1")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stays on" (run (assoc env "ASK_LOCAL_ONLY" "1") "off")))
      (is (private/on? (assoc env "ASK_LOCAL_ONLY" "1") "t1")))))

(deftest held-report-is-private-and-its-message-carries-no-text
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)}
          path (private/save! env "../kid" "SECRET line\nmore")
          message (private/held-message "kid" "SECRET line\nmore" {"passed" 1 "total" 2 "results" [{"command" "SECRET"}]})]
      (is (= (private/dir env) (str (fs/parent path))))
      (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions path))))
      (is (= "SECRET line\nmore" (slurp path)))
      (is (not (str/includes? message "SECRET")))
      (is (str/includes? message "2 lines, 16 chars, checks 1/2")))))

(deftest open-refuses-without-a-terminal
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root)}
          open (fn [tty?] (with-out-str (ask/run-cli ["--open" "kid"]
                                                     (ask/context env {:cwd (str root) :tty-fn (constantly tty?)}))))]
      (private/save! env "kid" "SECRET\u001b[2J")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"own terminal" (open false)))
      (is (= "SECRET[2J\n" (open true))))))

(deftest parent-gets-no-child-text-in-checkins-or-failures
  (fs/with-temp-dir [root {}]
    (let [env {"HOME" (str root) "HC_TERMINAL_ID" "t1"}
          ctx (ask/context env {:cwd (str root)})
          sent (atom [])
          child {"name" "kid" "address" "t1" "parent" "boss"
                 "labels" {"ask" "1" "local_only" "1" "agent" "omp" "model" "llamacpp/local-code"}}]
      (with-redefs [spec/run (fn [_ [_ command & args] & _]
                               (when (= "send" command) (swap! sent conj (last args)))
                               {:exit 0 :out (json/generate-string child)})]
        (ask/run-cli ["--progress" "2/5 SECRET"] ctx)
        (ask/checkin ctx "{\"minutes\":25,\"note\":\"SECRET\"}")
        (ask/failure ctx "{\"name\":\"Error\",\"message\":\"SECRET\"}"))
      (is (= 2 (count @sent)))
      (is (not-any? #(str/includes? % "SECRET") @sent))
      (is (not (str/includes? (slurp (state/history-path env)) "SECRET"))))))
