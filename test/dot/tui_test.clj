(ns dot.tui-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.answers :as answers]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.tui.view :as view]))

(declare model opened press toggle-row env put! module!)

(deftest opening-ticks-the-list-and-asks-for-its-options
  (let [screen (state/start (state/initial model false))]
    (is (= #{"b" "a"} (:ticked screen)))
    (is (= {:kind :options :modules ["b" "a"]} (:effect screen)))))

(deftest toggling-a-module-refreshes-options-once-idle
  (let [screen (press (opened) " ")]
    (is (= {:kind :options :modules ["b"]} (:effect screen)))
    (testing "a change made while busy is asked for after the result"
      (let [again (press screen " ")]
        (is (nil? (:effect again)))
        (is (= {:kind :options :modules ["b" "a"]}
               (:effect (state/update-state again {:type :options :modules ["b"] :options []}))))))
    (testing "install and doctor wait for the running work"
      (is (nil? (:effect (toggle-row screen [:install nil]))))
      (is (nil? (:effect (toggle-row screen [:doctor nil])))))))

(deftest install-carries-the-ticks-and-every-option-answer
  (let [screen (-> (opened)
                   (toggle-row [:module "c"])
                   (state/update-state {:type :options
                                        :modules ["b" "a" "c"]
                                        :options [{:id "saved-no" :default true :saved false}
                                                  {:id "default-yes" :default true :saved nil}
                                                  {:id "chosen" :default false :saved nil}]})
                   (toggle-row [:option "chosen"])
                   (toggle-row [:dry-run nil])
                   (toggle-row [:install nil]))]
    (is (= {:kind :install
            :modules ["b" "a" "c"]
            :answers {"chosen" true "default-yes" true "saved-no" false}
            :dry-run? true}
           (:effect screen)))
    (testing "keys after leaving change nothing"
      (is (= screen (press screen "q"))))))

(deftest nothing-ticked-installs-nothing
  (let [screen (-> (state/initial (assoc model :listed []) false)
                   (assoc :options-for [])
                   (toggle-row [:install nil]))]
    (is (nil? (:effect screen)))
    (is (= "Tick a module first." (:message screen)))))

(deftest tabs-run-reports-on-first-visit
  (let [screen (press (opened) :tab)]
    (is (= :doctor (:tab screen)))
    (is (= {:kind :doctor :modules ["b" "a"]} (:effect screen)))
    (let [done (state/update-state screen {:type :doctor :lines ["[!] one"]})]
      (is (nil? (:effect (-> done (press "1") (press "2")))))
      (is (= :doctor (:kind (:effect (press done "r")))))))
  (is (= :log (:tab (state/update-state (opened) {:type :key-press :key :tab :shift true}))))
  (is (= :quit (:kind (:effect (press (opened) "q")))))
  (is (= :quit (:kind (:effect (state/update-state (opened) {:type :key-press :key "c" :ctrl true}))))))

(deftest report-scroll-stops-at-both-ends
  (let [screen (assoc (opened) :tab :log :height 8 :log (mapv str (range 10)))
        down (nth (iterate #(press % :down) screen) 30)]
    (is (= 6 (:scroll down)))
    (is (= 0 (:scroll (nth (iterate #(press % :up) down) 30))))))

(deftest install-result-returns-to-the-screen
  (let [screen (state/installed (assoc (opened) :effect {:kind :install}) 1 ["boom"]
                                {:modules (:modules model) :listed ["a"]} ["a"])]
    (is (nil? (:effect screen)))
    (is (= #{"a"} (:ticked screen)))
    (is (= ["boom"] (:log screen)))
    (is (= "Install failed (exit 1); see the Log tab." (:message screen)))
    (testing "the result outlives the options refresh, until a key is pressed"
      (let [refreshed (state/update-state (state/start screen) {:type :options :modules ["a"] :options []})]
        (is (= (:message screen) (:message refreshed)))
        (is (= "" (:message (press refreshed :down))))))))

(deftest renders-modules-options-and-hints
  (let [screen (state/update-state (opened) {:type :options :modules ["b" "a"]
                                             :options [{:id "sshd" :module "a" :text "Serve?" :default false}]})
        text (view/view screen)]
    (is (str/includes? text "[1 Modules]"))
    (is (str/includes? text "> [x] a"))
    (is (str/includes? text "  [ ] c               not installed"))
    (is (str/includes? text "[ ] sshd: Serve? (a)"))
    (is (str/includes? text "[ Install ]"))
    (is (str/includes? text "q quit"))
    (is (= 24 (count (str/split-lines text))))))

(deftest a-short-screen-keeps-the-cursor-in-view-and-lines-in-width
  (let [screen (assoc (opened) :height 7 :width 20)
        bottom (press screen :up)
        text (view/view bottom)]
    (is (str/includes? text "> [ Doctor ]"))
    (is (not (str/includes? text "[x] a")))
    (is (= 7 (count (str/split-lines text))))
    (is (every? #(<= (count %) 20) (rest (str/split-lines text))))))

(deftest captured-output-loses-escapes
  (is (= ["[a:1] ok" "    x"] (state/clean-lines "\u001b[0;34m[a:1]\u001b[0m ok\n\tx\r\n")))
  (is (= [] (state/clean-lines ""))))

(deftest a-dry-run-writes-nothing-and-a-real-one-keeps-selection-and-answers
  (fs/with-temp-dir [root {}]
    (let [e (env root)
          request {:kind :install :modules ["asks"] :answers {"greet" false} :dry-run? true}]
      (module! e "asks")
      (binding [*err* (java.io.StringWriter.)]
        (testing "dry run"
          (is (zero? (effects/install e request)))
          (is (not (fs/exists? (:state-dir e)))))
        (testing "real run"
          (is (zero? (effects/install e (assoc request :dry-run? false))))
          (is (= ["asks"] (resolve/host-modules e)))
          (is (= {"greet" false} (answers/saved e)))
          (is (not (fs/exists? (answers/host-file e))))))
      (testing "the model shows it installed"
        (is (= [{:name "asks" :state "installed"}] (:modules (effects/load-model e)))))
      (testing "options come from the plan"
        (is (= [["greet" false]]
               (mapv (juxt :id :saved) (:options (effects/perform e {:kind :options :modules ["asks"]})))))))))

(deftest a-failing-effect-becomes-part-of-the-result
  (fs/with-temp-dir [root {}]
    (let [message (effects/perform (env root) {:kind :doctor :modules ["absent"]})]
      (is (= ["[!] Unknown module: absent"] (:lines message))))))

(deftest dotsh-passes-arguments-to-dot-and-prints-usage-without-a-terminal
  (fs/with-temp-dir [root {}]
    (let [link (str (fs/path root "dotsh"))
          run (fn [cmd & [extra]]
                (select-keys @(proc/process {:cmd cmd :dir (str root) :in "" :out :string :err :string
                                             :extra-env (or extra {})})
                             [:exit :out :err]))
          dot (str (fs/absolutize "dot"))
          stray {"DOT_MAIN" "no.such.namespace"}]
      (fs/create-sym-link link (fs/absolutize "dotsh"))
      (testing "through a symlink, from another folder"
        (is (= (run [dot "help"]) (run [link "help"] stray)))
        (is (= (run [dot "--bogus"]) (run [link "--bogus"] stray))))
      (testing "no arguments and no terminal"
        (let [result (run [link] stray)]
          (is (= 1 (:exit result)))
          (is (str/includes? (:err result) "Usage: ./dot")))))))

(def ^:private model
  {:modules [{:name "a" :state "installed"} {:name "b" :state "missing"} {:name "c" :state "not installed"}]
   :listed ["b" "a"]})

(defn- opened
  "The screen once the first options have arrived."
  []
  (state/update-state (state/start (state/initial model false)) {:type :options :modules ["b" "a"] :options []}))

(defn- press [screen key]
  (state/update-state screen {:type :key-press :key key}))

(defn- toggle-row [screen row]
  (press (assoc screen :cursor (.indexOf (state/rows screen) row)) :enter))

(defn- env [root]
  (let [repo (str (fs/path root "repo"))]
    (assoc (os/platform {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch"})
           :repo repo :host "testhost" :env {} :color? false
           :requested [] :halt? true :dry-run false :verbose false)))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit (str file) content))

(defn- module! [{:keys [repo]} name]
  (put! (fs/path repo name "module.clj")
        (str "(dot.module/defmodule " name " {})\n"
             "(install (step \"Greet\" :ask {:id \"greet\" :question \"Greet?\" :default true} (sh \"true\")))\n")))
