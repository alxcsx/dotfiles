(ns dot.systemd-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is]]
            [dot.step :as step]
            [dot.systemd :as systemd]))

(deftest user-enablement-checks-both-state-and-bus
  (let [ctx {:repo "."}
        unit "test.timer"
        calls (atom [])
        unavailable (atom #{"show-environment" "is-active"})]
    (with-redefs [fs/which identity
                  proc/process (fn [{:keys [cmd]}]
                                 (swap! calls conj cmd)
                                 (delay {:exit (if (some @unavailable cmd) 1 0)}))]
      (let [enable (systemd/systemd-enable ctx {:user? true} unit)
            run (fn []
                  (let [status (atom nil)]
                    (with-out-str (reset! status (:status (first (:results (step/run-steps! :run ctx [enable]))))))
                    @status))]
        (is (empty? @calls))
        (is (= :noop (run)))
        (is (= [["systemctl" "--user" "is-enabled" "--quiet" unit]
                ["systemctl" "--user" "is-active" "--quiet" unit]
                ["systemctl" "--user" "show-environment"]] @calls))
        (reset! unavailable #{"is-active"})
        (is (= :ok (run)))
        (is (= ["systemctl" "--user" "enable" "--now" unit] (peek @calls)))
        (reset! unavailable #{})
        (is (= :skipped (run)))))))

(deftest reload-and-system-scope
  (is (= ["sudo" "systemctl" "enable" "--now" "demo.service"]
         (:cmd (systemd/systemd-enable {} "demo.service"))))
  (is (= ["sudo" "systemctl" "daemon-reload"] (:cmd (systemd/systemd-reload {}))))
  (is (= ["sudo" "systemctl" "reload" "demo.service"]
         (:cmd (systemd/systemd-reload {} {} "demo.service"))))
  (with-redefs [fs/which (constantly nil)]
    (let [reload (systemd/systemd-reload {} {:user? true})]
      (is (= ["systemctl" "--user" "daemon-reload"] (:cmd reload)))
      (is (false? ((:run-if reload) {}))))))
