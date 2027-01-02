(ns dot.tui.state-test
  "The screen's state machine: keys, clicks and results."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.tui.fixtures-test :refer [click grouped logged model opened press toggle-row type-keys]]
            [dot.tui.state :as state]
            [dot.tui.theme :as theme]
            [dot.tui.view :as view]
            [dot.tui.view.report :as report]))

(declare with-prompts)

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
      (is (nil? (:effect (press screen "2")))))))

(deftest install-carries-the-ticks-and-every-option-answer
  (let [screen (-> (opened)
                   (toggle-row [:module "c"])
                   (state/update-state {:type :options
                                        :modules ["b" "a" "c"]
                                        :options [{:id "saved-no" :module "a" :default true :saved false}
                                                  {:id "default-yes" :module "a" :default true :saved nil}
                                                  {:id "chosen" :module "a" :default false :saved nil}]})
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
    (testing "the tab reports on the host, not on the ticks"
      (is (= {:kind :doctor} (:effect screen))))
    (let [done (state/update-state screen {:type :doctor :lines ["[!] one"]})]
      (is (nil? (:effect (-> done (press "1") (press "2")))))
      (is (= :doctor (:kind (:effect (press done "r")))))))
  (is (= :quit (:kind (:effect (press (opened) "q")))))
  (is (= :quit (:kind (:effect (state/update-state (opened) {:type :key-press :key "c" :ctrl true}))))))

(deftest about-is-after-log-and-wraps-to-modules
  (let [modules (opened)
        log (press modules "4")
        about (press log :tab)
        back #(state/update-state % {:type :key-press :key :tab :shift true})]
    (is (= :about (:tab (press modules "5"))))
    (is (= :about (:tab about)))
    (is (nil? (:effect about)))
    (is (= :modules (:tab (press about :tab))))
    (is (= :about (:tab (back modules))))
    (is (= :log (:tab (back about))))
    (is (= :about (:tab (click log "5 About"))))
    (is (= :about (:tab (click (assoc log :width 20) "5"))))))

(deftest progress-counts-steps-and-the-result-stays
  (let [screen (toggle-row (opened) [:install nil])
        running (state/update-state (dissoc screen :effect)
                                    {:type :progress :log ["one" "two"]
                                     :run {:done 2 :total 4 :module "a" :step "Build" :line "compiling"}})
        text (view/view running)]
    (is (= {:kind :next} (:effect running)))
    (is (str/includes? text "##########----------"))
    (is (str/includes? text "] 1/4"))
    (is (str/includes? text "a: Build"))
    (is (str/includes? text "compiling"))
    (testing "only Ctrl-C leaves a running install"
      (is (nil? (:effect (press running "q"))))
      (is (= :quit (:kind (:effect (state/update-state running {:type :key-press :key "c" :ctrl true}))))))
    (testing "the log tab follows the output"
      (is (str/includes? (view/view (assoc running :tab :log :height 5)) "two")))
    (let [done (state/update-state running {:type :done :exit 0 :log ["end"] :modules ["b" "a"]
                                            :model {:modules (:modules model) :listed ["b" "a"]}})]
      (is (str/includes? (view/view done) "] 4/4"))
      (is (str/includes? (view/view done) "Finished"))
      (is (nil? (:run (press done :enter))))
      (is (nil? (:run (click done "[ Close ]")))))))

(deftest text-questions-pop-up-before-the-install
  (let [asking (toggle-row (with-prompts) [:install nil])]
    (is (nil? (:effect asking)))
    (is (str/includes? (view/view asking) "Your name (dev/base)"))
    (testing "an empty field stays, typed text is taken, keys are not commands"
      (is (= 0 (get-in (press asking :enter) [:popup :index])))
      (let [profile (reduce press asking ["q" "x" :backspace :enter])]
        (is (= 1 (get-in profile [:popup :index])))
        (is (= "cpu" (get-in profile [:popup :value])))
        (is (= {"name" "q" "profile" "cpu" "sshd" false} (:answers (:effect (press profile :enter)))))))
    (testing "Esc cancels the install"
      (let [cancelled (press asking :escape)]
        (is (nil? (:effect cancelled)))
        (is (nil? (:popup cancelled)))
        (is (= "Install cancelled." (:message cancelled)))))
    (testing "the buttons work by click"
      (is (= "Install cancelled." (:message (click asking "[ Cancel ]"))))
      (is (= 1 (get-in (click (press asking "n") "[ OK ]") [:popup :index])))))
  (testing "a dry run asks nothing"
    (is (= :install (:kind (:effect (-> (with-prompts) (toggle-row [:dry-run nil]) (toggle-row [:install nil])))))))
  (testing "a saved answer is not asked again"
    (is (= [] (:prompts (state/update-state (opened) {:type :options
                                                      :modules ["b" "a"]
                                                      :options [{:id "profile" :type :text :saved "cpu" :default "x"}]}))))))

(deftest the-password-is-masked-and-does-not-stay-on-the-screen
  (let [asked (state/update-state (assoc (opened) :busy :install) {:type :password :retry? false})
        typed (reduce press asked (map str "s3cret"))
        sent (press typed :enter)]
    (is (str/includes? (view/view typed) "••••••_"))
    (is (not (str/includes? (view/view typed) "s3cret")))
    (is (not (str/includes? (pr-str sent) "s3cret")))
    (is (nil? (:popup sent)))
    (is (= "s3cret" ((:secret (:effect sent)))))
    (is (= {:kind :password :secret nil} (:effect (press typed :escape))))
    (is (str/includes? (view/view (state/update-state sent {:type :password :retry? true})) "Wrong password"))))

(deftest clicks-reach-what-is-drawn-there
  (let [screen (opened)]
    (is (= :log (:tab (click screen "4 Log"))))
    (is (not (contains? (:ticked (click screen "[x] b")) "b")))
    (is (= :install (:kind (:effect (click screen "[ Install ]")))))
    (is (nil? (view/hit screen 79 1)))
    (is (nil? (view/hit screen 0 500)))
    (testing "colors do not move the targets"
      (is (= :install (:kind (:effect (click (assoc screen :color? true) "[ Install ]")))))))
  (testing "the wheel moves the cursor"
    (is (= 1 (:cursor (state/update-state (opened) {:type :wheel :step 1}))))))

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

(deftest captured-output-loses-escapes
  (is (= ["[a:1] ok" "    x"] (state/clean-lines "\u001b[0;34m[a:1]\u001b[0m ok\n\tx\r\n")))
  (is (= [] (state/clean-lines ""))))

(deftest groups-fold-tick-and-count
  (let [screen (grouped)
        text (view/view screen)]
    (is (= [[:group "dev"] [:module "dev/a"] [:module "dev/b"] [:module "solo"]] (take 4 (state/rows screen))))
    (is (re-find #"▾ dev +1/2 ticked" text))
    (testing "a group shows no options of its modules"
      (let [asked (assoc screen :options [{:id "x" :type :bool :module "dev/a" :text "X?"}])]
        (is (not-any? #{[:option "x"]} (state/rows asked)))
        (is (some #{[:option "x"]} (state/rows (press asked :down))))))
    (testing "space ticks the whole group, then unticks it"
      (let [all (press screen " ")]
        (is (= ["dev/a" "dev/b"] (state/ticked-modules all)))
        (is (= {:kind :options :modules ["dev/a" "dev/b"]} (:effect all)))
        (is (= [] (state/ticked-modules (press (dissoc all :effect) " "))))))
    (testing "enter folds and unfolds; a folded group keeps its ticks and says how many"
      (let [folded (press screen :enter)]
        (is (= [[:group "dev"] [:module "solo"]] (take 2 (state/rows folded))))
        (is (re-find #"▸ dev +1/2 ticked" (view/view folded)))
        (is (= (state/ticked-modules screen) (state/ticked-modules folded)))
        (is (= (state/rows screen) (state/rows (press folded :enter))))))
    (testing "f folds and unfolds; on a module it folds its group"
      (let [folded (press (press screen :down) "f")]
        (is (= [0 #{"dev"}] [(:cursor folded) (:folded folded)]))
        (is (= #{} (:folded (press folded "f"))))))
    (testing "right goes to the other panel and left comes back; up and down stop at its ends"
      (let [child (press screen :down)
            panel (press child :right)
            n (count (state/rows child))]
        (is (= [:dry-run nil] (nth (state/rows panel) (:cursor panel))))
        (is (= (:cursor panel) (:cursor (press panel :up))))
        (is (= (:cursor child) (:cursor (press panel :left))))
        (is (= (:cursor panel) (:cursor (press panel :right))))
        (is (= (- n 3) (:cursor (nth (iterate #(press % :down) screen) n))))
        (is (= :modules (:tab panel)) "left and right do not change tabs")))
    (testing "the mouse folds on the name and ticks on the box"
      (is (= #{"dev"} (:folded (click screen "▾ dev"))))
      (let [ticked (click screen "[-]")]
        (is (= ["dev/a" "dev/b"] (state/ticked-modules ticked)))
        (is (= #{} (:folded ticked)))))))

(deftest the-log-jumps-and-searches
  (let [screen (logged (mapv #(str "line " % (when (#{5 20 35} %) " Needle")) (range 40)))
        bottom (press screen "G")]
    (is (= (report/last-top screen) (:scroll bottom) (:scroll (press screen :end))))
    (is (= 0 (:scroll (press bottom "g")) (:scroll (press bottom :home))))
    (let [typing (type-keys screen ["/" "n" "e" "e" "q" :backspace])]
      (is (str/includes? (view/view typing) "/nee_") "q is typed, not quit")
      (is (nil? (:effect typing)))
      (let [found (press typing :enter)]
        (is (= 5 (get-in found [:search :at])))
        (is (str/includes? (view/view found) "/nee 1 of 3"))
        (is (str/includes? (view/view found) "line 5 Needle"))
        (is (= [20 35 5 35] (map #(get-in % [:search :at])
                                 (rest (reductions press found ["n" "n" "n" "N"])))))
        (is (str/includes? (view/view (press found "n")) "line 20 Needle"))
        (is (str/includes? (view/view (assoc found :color? true)) (theme/paint {:color? true} :current "Nee")))
        (let [cleared (press found :escape)]
          (is (nil? (:search cleared)))
          (is (nil? (:effect cleared)) "the first esc only clears")
          (is (= :quit (:kind (:effect (press cleared :escape))))))))
    (is (= "Not found: zz" (:message (type-keys screen ["/" "z" "z" :enter]))))))

(deftest a-running-log-follows-until-scrolled-up
  (let [running (assoc (logged (mapv str (range 40))) :run {:status :running})
        up (press running :up)
        more (assoc up :log (mapv str (range 50)))]
    (is (str/includes? (view/view running) "39"))
    (is (= (dec (report/last-top running)) (report/top up) (report/top more)))
    (is (= (report/last-top more) (report/top (assoc (press more "G") :log (:log more)))))))

(deftest a-saved-text-answer-is-a-row-that-enter-edits
  (let [screen (state/update-state (opened) {:type :options
                                             :modules ["b" "a"]
                                             :options [{:id "profile" :type :text :module "a" :text "Profile"
                                                        :saved "cpu" :default "x"}]})
        answers #(:answers (:effect (toggle-row % [:install nil])))
        editing (toggle-row screen [:option "profile"])
        edited (type-keys editing [:backspace :backspace :backspace "g" "p" "u" :enter])]
    (is (str/includes? (view/view screen) "= cpu profile: Profile"))
    (is (= {} (answers screen)) "an untouched saved text is not sent again")
    (is (= "cpu" (get-in editing [:popup :value])))
    (is (nil? (:effect edited)) "editing does not install")
    (is (str/includes? (view/view edited) "= gpu profile"))
    (is (= {"profile" "gpu"} (answers edited)))
    (is (= "" (:message (press editing :escape))))))

(deftest r-reruns-doctor
  (let [screen (state/update-state (press (opened) "2") {:type :doctor :lines []})]
    (is (= {:kind :doctor} (:effect (press screen "r"))))))

(deftest the-panel-shows-the-options-of-the-selected-module-only
  (let [screen (state/update-state (opened) {:type :options
                                             :modules ["b" "a"]
                                             :options [{:id "sshd" :type :yes-no :module "a" :text "Serve?" :default false}
                                                       {:id "key" :type :yes-no :module "b" :text "Key?" :default true}]})
        options #(filter (comp #{:option} first) (state/rows %))]
    (is (= [[:option "sshd"]] (options screen)))
    (is (= [[:option "key"]] (options (press screen :down))))
    (is (= [[:option "key"]] (options (press (press screen :down) :right))) "the other panel keeps it")
    (is (= {"key" true "sshd" false} (:answers (:effect (toggle-row screen [:install nil]))))
        "hidden options are still sent")))

(deftest a-done-option-is-shown-but-neither-set-nor-sent
  (let [screen (state/update-state (opened) {:type :options
                                             :modules ["b" "a"]
                                             :options [{:id "ssh-key" :type :yes-no :module "a" :text "Key?" :default true :done true}
                                                       {:id "git-name" :type :text :module "a" :text "Name" :default "" :done true}]})
        tried (toggle-row screen [:option "ssh-key"])]
    (is (str/includes? (view/view screen) "[✓] ssh-key: Key? (a) done"))
    (is (= "Already done; nothing to set." (:message tried)))
    (is (= [] (:prompts screen)))
    (is (= {} (:answers (:effect (toggle-row screen [:install nil])))))))

(defn- with-prompts []
  (state/update-state (opened) {:type :options
                                :modules ["b" "a"]
                                :options [{:id "sshd" :type :yes-no :module "a" :text "Serve?" :default false}
                                          {:id "name" :type :text :module "dev/base" :text "Your name" :default ""}
                                          {:id "profile" :type :text :module "a" :text "Profile" :default "cpu"}]}))
