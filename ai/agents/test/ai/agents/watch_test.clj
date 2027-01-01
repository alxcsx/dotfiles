(ns ai.agents.watch-test
  (:require [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.watch :as watch]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare watch!)

(def ^:private live {"name" "kid" "address" "t2" "parent" "boss" "state" "live" "turn" 1})
(defn- in-state [state] (assoc live "status" {"state" state "msg" "note"}))

(deftest reports-a-stall-once-and-again-after-new-work
  (let [{:keys [calls]} (watch! (concat (repeat 9 (in-state "idle")) [(in-state "working")]
                                        (repeat 9 (in-state "idle")) [::reported]))]
    (is (= ["stalled" "stalled"] (map #(get % "kind") calls)))
    (is (str/includes? (get (first calls) "message") "No model selected"))))

(deftest a-told-failure-is-not-told-again-when-the-child-exits
  (is (= ["stalled"] (map #(get % "kind") (:calls (watch! (concat (repeat 9 (in-state "idle")) [nil nil nil])))))))

(deftest leaves-healthy-children-alone-and-ends
  (doseq [looks [(concat (repeat 3 (in-state "working")) [::reported])
                 (concat (repeat 40 (in-state "blocked")) [::reported])
                 (concat (repeat 2 (in-state "working")) (repeat 2 nil) [(in-state "working") ::reported])
                 [(in-state "working") ::closed nil nil nil]
                 [(in-state "working") ::orphan]]
          :let [{:keys [calls code left]} (watch! looks)]]
    (is (= [[] 0 0] [calls code left]))))

(deftest reports-errors-exits-and-check-ins
  (is (= [{"message" "note"}] (:calls (watch! (concat (repeat 9 (in-state "error")) [::reported])))))
  (is (= ["exited"] (map #(get % "kind") (:calls (watch! [(in-state "working") nil nil nil])))))
  (is (= ["exited"] (map #(get % "kind") (:calls (watch! [(in-state "working") (assoc live "state" "finished")])))))
  (is (= [1.0 2.0] (map #(get % "minutes") (:calls (watch! (concat (repeat 10 (in-state "working")) [::reported])))))))

(defn- watch!
  "Run a watcher over scripted looks, one per poll; :left counts the unused ones."
  [looks]
  (fs/with-temp-dir [root {}]
    (let [now (atom 1.0e9)
          looks (atom looks)
          calls (atom [])
          marker (str (fs/path root "marker"))
          ctx {:env {"HOME" (str root)} :hc "hc" :now-fn #(deref now) :sleep-fn #(swap! now + %)}
          told (watch/told-path (:env ctx) "kid")
          call! (fn [child packet]
                  (is (= "kid" (get child "name")))
                  (when-not (get packet "minutes")
                    (fs/create-dirs (fs/parent told))
                    (spit told "")
                    (fs/set-last-modified-time told (long (* 1000 @now))))
                  (swap! calls conj packet))
          orphan (atom false)]
      (with-redefs [spec/run (fn [& _] {:exit 0 :out "x\nError: No model selected\n"})
                    spawn/terminal
                    (fn [_ ref]
                      (if (= "boss" ref)
                        {"state" (if @orphan "finished" "live")}
                        (let [look (first @looks)]
                          (when (empty? @looks) (throw (AssertionError. "the watcher did not end")))
                          (swap! looks rest)
                          (case look
                            ::reported (do (spit marker "") live)
                            ::closed (do (spec/log ctx "done" "kid" "closed") nil)
                            ::orphan (do (reset! orphan true) (in-state "idle"))
                            look))))]
        (let [code (watch/run ctx {:name "kid" :idle-s 60 :checkin-m 1.0 :marker marker :fail! call! :checkin! call!})]
          (is (not (fs/exists? told)) "nothing is left behind")
          {:calls @calls :code code
           :left (count (remove nil? @looks))})))))
