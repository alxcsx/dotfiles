(ns ai.agents.grade-test
  (:require [ai.agents.ask :as ask]
            [ai.agents.grade :as grade]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]))

(declare context journal)

(deftest grade-words-keep-the-old-buckets
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)
          grade! (fn [& args] (ask/run-cli (into ["--grade" "kid"] args) ctx))]
      (is (= 0 (grade! "great")))
      (is (= 0 (grade! "good" "only" "nits")))
      (is (= 0 (grade! "ok" "--part" "skill:own/debunk" "--cause" "scope" "too" "wide")))
      (is (= 0 (grade! "poor" "--cause" "regression" "--part" "model")))
      (is (= 0 (grade! "partial" "as" "before")))
      (is (= 0 (grade! "fail")))
      (is (= [["pass" "great" nil nil ""]
              ["pass" "good" nil nil "only nits"]
              ["partial" "ok" "scope" "skill:own/debunk" "too wide"]
              ["fail" "poor" "regression" "model" ""]
              ["partial" nil nil nil "as before"]
              ["fail" nil nil nil ""]]
             (mapv (juxt #(get % "grade") #(get % "quality") #(get % "cause") #(get % "part") #(get % "text"))
                   (journal ctx))))
      (is (not (contains? (nth (journal ctx) 4) "quality"))))))

(deftest grades-that-need-a-cause-list-them
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)
          refused (fn [pattern & args]
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo pattern
                                          (ask/run-cli (into ["--grade" "kid"] args) ctx))))]
      (refused #"needs --cause \(regression, incomplete, scope" "ok")
      (refused #"needs --cause" "poor" "no good")
      (refused #"cause must be one of" "fail" "--cause" "mood")
      (refused #"part must be" "good" "--part" "weather")
      (refused #"--cause needs a value" "good" "--cause")
      (refused #"grade must be great\|good\|ok\|poor" "fine")
      (is (empty? (journal ctx))))))

(deftest a-weak-grade-of-a-run-with-a-kit-names-the-part-to-blame
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)
          start! (fn [& kvs] (apply spec/log ctx "start" "kid" "task" kvs))
          grade! (fn [& args] (ask/run-cli (into ["--grade" "kid"] args) ctx))
          refused? #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"kit \(elixir, ui\) needs --part"
                                          (grade! % "--cause" "scope")))]
      (start! "kit" ["elixir" "ui"])
      (refused? "ok")
      (refused? "poor")
      (is (= 0 (grade! "ok" "--cause" "scope" "--part" "model")))
      (is (= 0 (grade! "good")))
      (testing "only the latest run of that name counts"
        (start!)
        (is (= 0 (grade! "ok" "--cause" "scope")))))))

(deftest a-review-verdict-takes-either-set-of-words
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)]
      (grade/record-verdict! ctx "VERDICT ok needs a test\nmore" "kid" "rev")
      (grade/record-verdict! ctx "verdict PASS fine" "kid2" "rev")
      (grade/record-verdict! ctx "no verdict here" "kid3" "rev")
      (is (= [["kid" "partial" "ok" "needs a test"] ["kid2" "pass" nil "fine"]]
             (mapv (juxt #(get % "name") #(get % "grade") #(get % "quality") #(get % "text")) (journal ctx)))))))

(deftest a-follow-up-is-journaled-only-after-it-was-sent
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)
          child {"name" "kid" "address" "t2" "labels" {"run_id" "follow-up-run-0123456789"}}
          exit (atom 1)
          follow! #(ask/run-cli ["--to" "kid" (apply str (repeat 400 "x"))] ctx)]
      (with-redefs-fn {#'ask/own-child (fn [_ _] child)
                       #'spec/run (fn [& _] {:exit @exit :out "" :err "gone"})}
        (fn []
          (testing "a failed send"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"hc send failed" (follow!)))
            (is (empty? (journal ctx))))
          (reset! exit 0)
          (is (= 0 (follow!)))))
      (is (= [["followup" "kid" 300 "follow-up-run-0123456789"]]
             (mapv (juxt #(get % "event") #(get % "name") #(count (get % "text")) #(get % "run_id")) (journal ctx)))))))

(deftest a-follow-up-keeps-only-a-valid-run-id
  (fs/with-temp-dir [root {}]
    (let [ctx (context root)]
      (grade/log-follow-up! ctx {"name" "kid" "labels" {"run_id" "bad id"}} "text")
      (grade/log-follow-up! ctx {"address" "t2" "labels" {"run_id" "good-run-0123456789"}} "more")
      (is (= [["kid" "text" nil] ["t2" "more" "good-run-0123456789"]]
             (mapv (fn [event] (mapv #(get event %) ["name" "text" "run_id"])) (journal ctx)))))))

(defn- context [root]
  (ask/context {"HOME" (str root) "XDG_STATE_HOME" (str (fs/path root "state"))}
    {:cwd (str root) :now-fn (constantly 1000)}))

(defn- journal [ctx]
  (state/read-journal (state/history-path (:env ctx))))
