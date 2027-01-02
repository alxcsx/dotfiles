(ns dot.tui-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.answers :as answers]
            [dot.exec :as exec]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.tui.ansi :as ansi]
            [dot.tui.boxes :as boxes]
            [dot.tui.capture :as capture]
            [dot.tui.install :as install]
            [dot.tui.markdown :as markdown]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.tui.sudo :as sudo]
            [dot.tui.theme :as theme]
            [dot.tui.view :as view]
            [dot.tui.view.details :as details]
            [dot.tui.view.report :as report]))

(declare model opened widest plain busy-screens press toggle-row env put! module! with-prompts click)
(declare job-module fake-sudo! with-fake-sudo drive grouped type-keys logged documented shown styled)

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
    (testing "the tab reports on the host, not on the ticks"
      (is (= {:kind :doctor} (:effect screen))))
    (let [done (state/update-state screen {:type :doctor :lines ["[!] one"]})]
      (is (nil? (:effect (-> done (press "1") (press "2")))))
      (is (= :doctor (:kind (:effect (press done "r")))))))
  (is (= :log (:tab (state/update-state (opened) {:type :key-press :key :tab :shift true}))))
  (is (= :quit (:kind (:effect (press (opened) "q")))))
  (is (= :quit (:kind (:effect (state/update-state (opened) {:type :key-press :key "c" :ctrl true}))))))

(deftest the-doctor-button-checks-the-ticked-modules
  (is (= {:kind :doctor :modules ["b" "a"]} (:effect (toggle-row (opened) [:doctor nil])))))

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

(deftest the-log-keeps-direct-output-and-progress-lines-collapse
  (let [sink (capture/sink)]
    (capture/capturing sink (atom [])
                       #(do @(proc/process {:cmd ["sh" "-c" "printf '10%%\\r99%%\\r\\n\\033[31mred\\033[0m\\n'; echo err >&2"]
                                            :out :inherit :err :inherit})
                            (println "printed")
                            (print "unfinished")
                            (flush)))
    (is (= #{"99%" "red" "err" "printed" "unfinished"} (set (map ansi/strip (capture/lines sink)))))
    (is (some #{"\u001b[31mred\u001b[0m"} (capture/lines sink)))
    (is (= 5 (count (capture/lines sink))))))

(deftest the-password-goes-only-to-stdin
  (fs/with-temp-dir [root {}]
    (let [e (env root)
          asked (atom [])
          answers (atom ["wrong" "hunter2"])
          auth (sudo/authenticator (fn [retry?]
                                     (swap! asked conj retry?)
                                     (when-let [answer (first @answers)]
                                       (swap! answers rest)
                                       (constantly answer))))]
      (fake-sudo! e true)
      (with-fake-sudo e
        #(do (is (= :cached (auth)))
             (is (= [false true] @asked))
             (is (= :cached (auth)) "cached credentials are not asked for again")
             (is (= [false true] @asked))
             (fs/delete (fs/path root "ticket"))
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled" (auth)))))
      (is (not (re-find #"hunter2|wrong" (slurp (str (fs/path root "argv"))))))))
  (testing "credentials that are not kept send the command to the terminal"
    (fs/with-temp-dir [root {}]
      (let [e (env root)
            auth (sudo/authenticator (fn [_] (constantly "hunter2")))]
        (fake-sudo! e false)
        (with-fake-sudo e #(is (= [:terminal :terminal] [(auth) (auth)])))))))

(deftest an-install-job-asks-steps-aside-and-logs-everything
  (fs/with-temp-dir [root {}]
    (let [e (env root)]
      (fake-sudo! e true)
      (put! (fs/path (:repo e) "job" "module.clj") job-module)
      (with-redefs [exec/tty-input? (constantly true)]
        (let [job (install/start e {:modules ["job"] :answers {"git-name" "Somebody"} :dry-run? false})
              {:keys [seen done]} (drive job "hunter2")
              log (str/join "\n" (:log done))]
          (is (= [:password :aside] seen))
          (is (zero? (:exit done)) log)
          (doseq [line ["direct-line" "quiet-line" "elevated-line" "aside-line" "name=Somebody"]]
            (is (str/includes? log line)))
          (is (not (str/includes? log "hunter2")))
          (is (= {:done 4 :total 4} (select-keys @(:progress job) [:done :total])))
          (is (= {} (answers/saved e)) "the git identity is not kept")
          (is (not (str/includes? (slurp (str (fs/path root "argv"))) "hunter2")))
          (is (not-any? #(str/includes? (slurp (fs/file %)) "hunter2")
                        (filter fs/regular-file? (fs/glob (:state-dir e) "**" {:hidden true})))))))))

(deftest cancelling-the-password-stops-the-install
  (fs/with-temp-dir [root {}]
    (let [e (env root)]
      (fake-sudo! e true)
      (put! (fs/path (:repo e) "job" "module.clj") job-module)
      (with-redefs [exec/tty-input? (constantly true)]
        (let [{:keys [done]} (drive (install/start e {:modules ["job"] :answers {"git-name" "x"} :dry-run? false}) nil)
              log (str/join "\n" (:log done))]
          (is (= 1 (:exit done)))
          (is (not (str/includes? log "aside-line")))
          (is (= ["missing"] (->> done :model :modules (filter #(= "job" (:name %))) (map :state)))))))))

(deftest elevation-while-the-terminal-is-lent-prompts-there-instead-of-popping-up
  (fs/with-temp-dir [root {}]
    (let [e (env root)]
      (fake-sudo! e true)
      (put! (fs/path (:repo e) "job" "module.clj")
            (str "(dot.module/defmodule job {})\n"
                 "(install (step \"Inside\" :interactive true (sh \"sudo\" \"echo\" \"inside-line\")))\n"))
      (with-redefs [exec/tty-input? (constantly true)]
        (let [{:keys [seen done]} (drive (install/start e {:modules ["job"] :answers {} :dry-run? false}) "hunter2")
              log (str/join "\n" (:log done))]
          (is (= [:aside] seen))
          (is (zero? (:exit done)) log)
          (is (str/includes? log "prompted"))
          (is (str/includes? log "inside-line")))))))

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
    (is (str/includes? text "[ 1 Modules ]"))
    (is (str/includes? text "> [x] a"))
    (is (re-find #"  \[ \] c +○ not installed" text))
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
    (is (every? #(<= (count %) 20) (str/split-lines text)))))

(deftest no-screen-is-wider-or-taller-than-the-terminal
  (doseq [[label screen] (busy-screens)
          width [20 40 75 76 80 140]
          height [6 9 12 24 40]
          color? [false true]]
    (let [lines (str/split-lines (view/view (assoc screen :width width :height height :color? color?)))]
      (is (<= (count lines) height) (str label width "x" height))
      (is (<= (widest lines) width) (str label width "x" height color?)))))

(deftest without-colour-there-are-no-escapes-and-words-carry-the-state
  (doseq [[label screen] (busy-screens)]
    (is (not (str/includes? (view/view screen) "\u001b")) label))
  (let [text (view/view (opened))]
    (is (str/includes? text "● installed"))
    (is (str/includes? text "✗ missing"))
    (testing "the active panel has a heavy border, the other a light one"
      (is (str/includes? text "┏━ Modules"))
      (is (str/includes? text "╭─ Details")))))

(deftest colour-depth-follows-the-terminal
  (let [colored (assoc (opened) :color? true)]
    (is (str/includes? (view/view colored) "\u001b[38;5;"))
    (is (not (str/includes? (view/view colored) ";2;")))
    (is (str/includes? (view/view (assoc colored :truecolor? true)) "\u001b[38;2;"))
    (testing "colour changes no cell"
      (is (= (count (str/split-lines (plain (view/view colored))))
             (count (str/split-lines (view/view (opened))))))
      (is (= (map boxes/text-width (str/split-lines (plain (view/view colored))))
             (map boxes/text-width (str/split-lines (view/view (opened)))))))))

(deftest wide-screens-put-details-beside-the-list-and-both-are-clickable
  (let [screen (assoc (state/update-state (opened) {:type :options :modules ["b" "a"]
                                                    :options [{:id "sshd" :module "a" :text "Serve?" :default false}]})
                      :width 140 :height 40)
        text (view/view screen)]
    (is (re-find #"\[ \] c .*in the host list" text) "the panels share rows")
    (is (false? (get-in screen [:answers "sshd"] false)))
    (is (true? (get-in (click screen "sshd: Serve?") [:answers "sshd"])))
    (testing "the filling right of a row reaches that row, the gap between panels nothing"
      (let [lines (str/split-lines (view/view screen))
            y (first (keep-indexed (fn [y line] (when (str/includes? line "[x] b") y)) lines))
            border (str/index-of (nth lines y) "┃" 1)]
        (is (= [:row [:module "b"]] (view/hit screen (- border 2) y)))
        (is (nil? (view/hit screen (inc border) y)))))
    (testing "a narrow terminal stacks and keeps every control"
      (let [text (view/view (assoc screen :width 50))]
        (doseq [control ["[x] a" "sshd" "Dry run" "[ Install ]" "[ Doctor ]"]]
          (is (str/includes? text control)))))))

(deftest the-question-of-the-option-under-the-cursor-is-shown-in-full
  (let [question "No SSH key found here, should one be generated for this host now?"
        screen (state/update-state (opened) {:type :options :modules ["b" "a"]
                                             :options [{:id "ssh-key" :module "a" :text question :default false}]})
        text (view/view (assoc screen :cursor (.indexOf (state/rows screen) [:option "ssh-key"])))]
    (is (str/includes? text "for this host now?"))
    (is (not (str/includes? (view/view screen) "for this host now?")))))

(deftest the-install-table-and-summary-follow-the-modules
  (let [started (-> (toggle-row (opened) [:install nil]) (dissoc :effect))
        running (state/update-state started {:type :progress :log ["x"]
                                             :run {:done 1 :total 3 :module "a" :order ["b" "a" "c"] :elapsed 5}})
        text (view/view running)
        failed (state/update-state running {:type :done :exit 1 :log [] :modules ["b" "a"]
                                            :run {:done 2 :total 3 :module "a" :order ["b" "a" "c"] :elapsed 65}
                                            :model {:modules (:modules model) :listed ["b" "a"]}})]
    (is (re-find #"b +✓ done" text))
    (is (re-find #"a +▶ running" text))
    (is (re-find #"c +○ pending" text))
    (is (str/includes? (view/view failed) "✓ 1 done  ✗ 1 failed  – 1 skipped  in 1:05"))))

(deftest doctor-findings-are-grouped-by-kind
  (let [screen (assoc (opened) :tab :doctor :doctor ["[!] dangling link /x -> y" "[!] unit a.service is not active"])
        text (view/view screen)]
    (is (str/includes? text "Links · 1"))
    (is (str/includes? text "Services · 1"))
    (is (str/includes? text "✗ error  unit a.service is not active"))
    (is (str/includes? text "● warn   dangling link /x -> y"))
    (is (< (str/index-of text "Services") (str/index-of text "Links")))
    (testing "scrolling stops at the last box"
      (let [short (assoc screen :height 9)
            down (nth (iterate #(press % :down) short) 20)]
        (is (= 2 (:scroll down)) "the scope line and both boxes")))))

(deftest captured-output-loses-escapes
  (is (= ["[a:1] ok" "    x"] (state/clean-lines "\u001b[0;34m[a:1]\u001b[0m ok\n\tx\r\n")))
  (is (= [] (state/clean-lines ""))))

(deftest groups-fold-tick-and-count
  (let [screen (grouped)
        text (view/view screen)]
    (is (= [[:group "dev"] [:module "dev/a"] [:module "dev/b"] [:module "solo"]] (take 4 (state/rows screen))))
    (is (re-find #"▾ dev +1/2 ticked" text))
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
    (testing "left goes to the group and folds it, right unfolds and goes in"
      (let [child (press screen :down)
            parent (press child :left)
            folded (press parent :left)]
        (is (= [0 #{}] [(:cursor parent) (:folded parent)]))
        (is (= #{"dev"} (:folded folded)))
        (is (= #{} (:folded (press folded :right))))
        (is (= 1 (:cursor (press (press folded :right) :right))))
        (is (= :modules (:tab folded)) "left and right no longer change tabs")))
    (testing "the mouse folds on the name and ticks on the box"
      (is (= #{"dev"} (:folded (click screen "▾ dev"))))
      (let [ticked (click screen "[-]")]
        (is (= ["dev/a" "dev/b"] (state/ticked-modules ticked)))
        (is (= #{} (:folded ticked)))))))

(deftest only-colour-codes-survive
  (let [dirty (str "\u001b[2J\u001b]8;;https://x\u0007\u001b[38;5;0mred\u001b[5;8m!\u001b[?25l"
                   "\u001b(B\u001bP1$r\u001b\\\u009b\u0007 end\u001b[0m")]
    (is (= "\u001b[38;5;0mred! end\u001b[0m" (first (ansi/sanitise {} dirty))))
    (is (= "red! end" (ansi/strip dirty)))
    (testing "a colour left open goes on to the next line, until its end"
      (let [[_ open] (ansi/sanitise {} "\u001b[1;38;2;1;2;3mone")
            [line closed] (ansi/sanitise open "two\u001b[0m three")]
        (is (= "\u001b[1;38;2;1;2;3mtwo\u001b[0m three" line))
        (is (= {} closed))))
    (testing "a broken colour code colours nothing"
      (is (= "x" (first (ansi/sanitise {} "\u001b[38;2;999mx")))))))

(deftest the-log-is-coloured-and-keeps-widths
  (let [screen (assoc (logged ["\u001b[38;5;99mown\u001b[0m" "\t[OK] fine" "[WARNING] hm" "[!] bad"]) :color? true)
        text (view/view screen)]
    (is (str/includes? text "\u001b[38;5;99mown"))
    (doseq [[style line] [[:ok "    [OK] fine"] [:warn "[WARNING] hm"] [:error "[!] bad"]]]
      (is (str/includes? text (theme/paint screen style line))))
    (is (= (map boxes/text-width (str/split-lines (plain text)))
           (map boxes/text-width (str/split-lines (view/view (assoc screen :color? false))))))
    (is (not (str/includes? (view/view (assoc screen :color? false)) "\u001b")))))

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

(deftest the-drift-tab-explains-itself
  (let [screen (assoc (opened) :tab :drift :drift ["htop" "cask:vlc"] :width 100)
        text (view/view screen)]
    (is (str/includes? text "Drift · 2 undeclared"))
    (is (str/includes? text "no module declares, so a fresh install would not have them"))
    (is (str/includes? text ":packages"))
    (is (str/includes? text "htop"))))

(deftest the-details-show-the-rendered-readme
  (fs/with-temp-dir [root {}]
    (let [e (env root)
          file (fs/path (:repo e) "a" "README.md")]
      (put! file (str "# Title\n\n\u001b[31mred\u001b[0m **bold**\n\n" (str/join "\n" (map #(str "- row " %) (range 60)))))
      (with-redefs [fs/which (constantly nil)]
        (let [screen (documented e)
              colored (view/view (assoc screen :color? true))
              paged (press screen :page-down)]
          (is (str/includes? (view/view screen) "# Title"))
          (is (str/includes? (view/view screen) "red bold"))
          (is (not (str/includes? (view/view screen) "\u001b")) "NO_COLOR")
          (is (str/includes? colored "\u001b[1;38;5;231mbold\u001b[0m"))
          (is (not (str/includes? colored "\u001b[31m")) "the README's own codes are stripped")
          (is (str/includes? (view/view (effects/with-readme e (press screen :down))) "No README.md in b."))
          (put! file "changed")
          (is (= screen (effects/with-readme e screen)) "cached")
          (testing "PgUp, PgDn and the wheel over the panel scroll it; the cursor stays"
            (is (pos? (:readme-scroll paged)))
            (is (not (str/includes? (view/view paged) "# Title")))
            (is (= 0 (:readme-scroll (press paged :page-up))))
            (is (details/over? screen 100 5))
            (is (not (details/over? screen 3 5)))
            (let [wheeled (state/update-state screen {:type :wheel :step 1 :details? true})]
              (is (= [3 0] [(:readme-scroll wheeled) (:cursor wheeled)]))))
          (testing "the controls stay"
            (doseq [control ["sshd" "Dry run" "[ Install ]" "[ Doctor ]"]]
              (is (str/includes? (view/view screen) control)))))))))

(deftest markdown-headings-and-paragraphs
  (is (= ["# One" "" "### Two" "" "alpha beta" "gamma"] (shown "# One\n### Two ###\n\nalpha\nbeta gamma" 11)))
  (testing "a word wider than a line is split, not cut"
    (is (= ["abcd" "efgh" "ij"] (shown "abcdefghij" 4))))
  (testing "unknown syntax stays as text"
    (is (= ["<details> [ref]: x ~~old~~ a * b * c id_*.pub snake_case_name"]
           (shown "<details> [ref]: x ~~old~~ a * b * c id_*.pub snake_case_name" 80)))))

(deftest markdown-lists
  (is (= ["• one two three" "  • nested" "    • deeper" "• back"]
         (shown "- one two\nthree\n  * nested\n      + deeper\n- back" 20)))
  (is (= ["9. nine" "10. ten" "    more"] (shown "9. nine\n10. ten more" 9)) "numbers stay, wrapping under the text")
  (testing "a paragraph and code under an item stay indented"
    (is (= ["• item" "" "  after" "" "    run me" "" "end"]
           (shown "- item\n\n  after\n\n  ```sh\n  run me\n  ```\n\nend" 20)))))

(deftest markdown-code
  (is (= ["  # not a heading" "  - **as is**"] (shown "```\n# not a heading\n- **as is**\n```" 40)))
  (is (= ["  indented"] (shown "    indented" 40)))
  (testing "long lines continue under a mark, losing nothing"
    (is (= ["  echo one " "↳ two three" "  abcdefghi" "↳ jk"] (shown "~~~\necho one two three\nabcdefghijk\n~~~" 11))))
  (testing "an unclosed fence runs to the end"
    (is (= ["  a" "  b"] (shown "```\na\nb" 10))))
  (is (= [["use " nil] ["a *b*" :md-code] [" now" nil]] (styled "use `a *b*` now"))))

(deftest markdown-inline
  (is (= [["B" :md-bold] [" " nil] ["i" :md-italic] [" or " nil] ["j" :md-italic] [" *lit*" nil]]
         (styled "**B** *i* or _j_ \\*lit\\*")))
  (is (= [["docs" :md-link-text] [" (" nil] ["a/b.md" :md-link] [") " nil] ["http://x.y" :md-link]]
         (styled "[docs](a/b.md) <http://x.y>")))
  (is (= ["http://x.y"] (shown "[http://x.y](http://x.y)" 40))))

(deftest markdown-quotes-and-rules
  (is (= ["│ quoted text" "│ " "│ • item" "" "──────────────"]
         (shown "> quoted\n> text\n>\n> - item\n\n---" 14))))

(deftest markdown-tables
  (let [table "| Key | Means |\n|---|:--:|\n| `a\\|b` | one two three four |\n| c |"]
    (is (= ["Key │ Means             " "────┼───────────────────" "a|b │ one two three four" "c   │                   "]
           (shown table 40)))
    (testing "a narrow column wraps inside the grid"
      (is (= ["Key │ Means       " "────┼─────────────" "a|b │ one two     " "    │ three four  "]
             (take 4 (shown table 18)))))
    (testing "too narrow for a grid, each row is listed by its headings"
      (is (= ["Key: a|b" "  Means: one" "  two three" "  four" "Key: c" "  Means:"] (shown table 12))))))

(deftest every-readme-fits-the-panel-and-keeps-its-text
  (let [files (->> (fs/glob "." "**README.md")
                   (map str)
                   (remove #(str/starts-with? % ".")))
        words #(re-seq #"[\p{L}\p{N}]+" %)
        letters #(frequencies (filter (fn [c] (Character/isLetterOrDigit (char c))) %))
        text #(str/join "\n" (shown % %2))]
    (is (< 20 (count files)))
    (doseq [file files
            :let [source (slurp file)
                  whole (text source 2000)]]
      (testing file
        (is (empty? (remove #(str/includes? whole %) (words (str/replace source #"(?m)^\s*(```|~~~).*$" "")))))
        (doseq [width [20 33 60 100]
                :let [out (text source width)]]
          (is (>= width (widest (str/split-lines out))) width)
          (is (empty? (for [[c n] (letters whole) :when (< (get (letters out) c 0) n)] c)) width))))))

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
      (is (= ["[!] Unknown module: absent"] (:lines message)))
      (testing "without modules, doctor reports what ./dot doctor would for the host"
        (is (str/includes? (first (:lines (effects/perform (env root) {:kind :doctor}))) "No module list for testhost"))))))

(deftest a-broken-module-is-listed-with-its-error
  (fs/with-temp-dir [root {}]
    (let [e (env root)]
      (module! e "fine")
      (put! (fs/path (:repo e) "bad" "module.clj") "(dot.module/defmodule bad {})\n(install (nope))")
      (put! (fs/path (:repo e) "mac" "module.clj") "(dot.module/defmodule mac {:os #{:macos}})\n(install)")
      (let [{:keys [modules]} (effects/load-model e)
            screen (-> (state/initial {:modules modules :listed []} false) (assoc :width 120 :height 30))]
        (is (= [["bad" "broken"] ["fine" "not installed"]] (mapv (juxt :name :state) modules)))
        (is (str/includes? (:error (first modules)) "module.clj:2:"))
        (is (str/includes? (view/view screen) "! broken"))
        (is (str/includes? (str/join (map :text (apply concat (:header (details/plan screen))))) "nope"))))))

(deftest ticks-equal-to-the-tracked-list-are-not-kept-as-a-selection
  (fs/with-temp-dir [root {}]
    (let [e (env root)
          install! (fn [modules]
                     (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
                       (effects/install e {:modules modules :answers {} :dry-run? false})))]
      (module! e "asks")
      (module! e "more")
      (put! (resolve/host-file e) "asks\n")
      (is (zero? (install! ["asks" "more"])))
      (is (fs/exists? (resolve/selection-file e)))
      (is (zero? (install! ["asks"])))
      (is (not (fs/exists? (resolve/selection-file e)))))))

(deftest a-crashed-install-says-why-in-its-log
  (fs/with-temp-dir [root {}]
    (with-redefs [effects/step-plan (fn [_ _] (throw (AssertionError. "boom")))]
      (let [{:keys [done]} (drive (install/start (env root) {:modules [] :answers {}}) nil)]
        (is (= 1 (:exit done)))
        (is (some #{"[!] java.lang.AssertionError: boom"} (:log done)))))))

(deftest progress-strips-only-the-tail-of-the-log
  (let [sink (capture/sink)
        stripped (atom 0)
        strip ansi/strip]
    (.write ^java.io.OutputStream (:stream sink) (.getBytes "a\nb\nc\nlast\n\n"))
    (with-redefs [ansi/strip (fn [line] (swap! stripped inc) (strip line))]
      (is (= "last" (get-in (install/next-event {:events (java.util.concurrent.LinkedBlockingQueue.)
                                                 :sink sink
                                                 :progress (atom {})
                                                 :started (System/nanoTime)})
                            [:run :line]))))
    (is (= 2 @stripped))))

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

(deftest doctor-title-shows-its-scope
  (let [shown (fn [screen lines]
                (->> (report/lines (assoc (state/update-state screen {:type :doctor :lines lines})
                                          :tab :doctor))
                     (mapcat #(map :text %))
                     (str/join)))
        scoped (toggle-row (opened) [:doctor nil])
        host-wide (press (opened) "2")]
    (doseq [lines [[] ["[!] one"]]]
      (is (str/includes? (shown scoped lines) "Doctor · 2 modules"))
      (is (str/includes? (shown host-wide lines) "Doctor · host")))))

(deftest rerunning-doctor-keeps-its-scope
  (let [report {:type :doctor :lines []}
        checked (state/update-state (toggle-row (opened) [:doctor nil]) report)
        host-wide (state/update-state (press (opened) "2") report)]
    (is (= {:kind :doctor :modules ["b" "a"]} (:effect (press checked "r"))))
    (is (= {:kind :doctor} (:effect (press host-wide "r"))))))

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

(defn- grouped
  "Two modules of a group, one of them ticked, and one on its own."
  []
  (-> (state/initial {:modules (for [name ["dev/a" "dev/b" "solo"]] {:name name :state "installed"}) :listed ["dev/a"]}
                     false)
      (assoc :options-for ["dev/a"])))

(defn- type-keys [screen keys]
  (reduce press screen keys))

(defn- logged [lines]
  (assoc (opened) :tab :log :log lines :height 12))

(defn- documented
  "A wide screen on module a, with its README loaded."
  [e]
  (effects/with-readme e (-> (opened)
                             (state/update-state {:type :options :modules ["b" "a"]
                                                  :options [{:id "sshd" :module "a" :text "Serve?" :default false}]})
                             (assoc :width 120 :height 24))))

(defn- busy-screens
  "Each kind of screen with long and wide text."
  []
  (let [long-text (str (apply str (repeat 30 "long ")) "漢字🎉")
        base (state/update-state (opened) {:type :options :modules ["b" "a"]
                                           :options [{:id "sshd" :module "a" :text long-text :default false}]})
        running (assoc base :run {:status :running :done 1 :total 2 :module long-text :step long-text
                                  :line long-text :order [long-text "a"] :elapsed 3}
                       :message long-text :info {:host long-text :system long-text})]
    {:modules base
     :named (assoc base :modules [{:name long-text :state "dependency"}] :cursor 1)
     :running running
     :finished (update running :run assoc :status :done :exit 1)
     :password (assoc base :popup {:kind :password :value long-text :retry? true})
     :doctor (assoc base :tab :doctor :doctor [(str "[!] " long-text) long-text])
     :drift (assoc base :tab :drift :drift [long-text])
     :log (assoc base :tab :log :log [long-text])
     :searched (assoc base :tab :log :log [(str "\u001b[31m" long-text "\u001b[0m")]
                      :search {:query "long" :at 0})
     :typing (assoc base :tab :log :search {:typing true :text long-text})
     :tree (assoc (grouped) :cursor 1)
     :readme (let [screen (assoc base :cursor 0)]
               (assoc screen :readmes {["a" 44] [[{:text long-text :style :md-code}]]
                                       ["a" 70] [[{:text long-text}]]}))}))

(defn- shown
  "The rendered README as the text of its lines."
  [markdown width]
  (mapv #(str/join (map :text %)) (markdown/render markdown width)))

(defn- styled
  "The pieces of a one line rendering with their styles, unstyled neighbours joined."
  [markdown]
  (->> (first (markdown/render markdown 80))
       (partition-by :style)
       (mapv (fn [run] [(str/join (map :text run)) (:style (first run))]))))

(defn- plain [text]
  (str/replace text #"\u001b\[[0-9;]*m" ""))

(defn- widest [lines]
  (apply max 0 (map (comp boxes/text-width plain) lines)))

(defn- press [screen key]
  (state/update-state screen {:type :key-press :key key}))

(defn- toggle-row [screen row]
  (press (assoc screen :cursor (.indexOf (state/rows screen) row)) :enter))

(defn- with-prompts []
  (state/update-state (opened) {:type :options
                                :modules ["b" "a"]
                                :options [{:id "sshd" :type :yes-no :module "a" :text "Serve?" :default false}
                                          {:id "name" :type :text :module "dev/base" :text "Your name" :default ""}
                                          {:id "profile" :type :text :module "a" :text "Profile" :default "cpu"}]}))

(defn- click
  "Click on the text, found on the screen drawn without colors."
  ([screen text] (click screen text screen))
  ([screen text drawn]
   (let [[y x] (first (keep-indexed (fn [y line] (when-let [x (str/index-of line text)] [y x]))
                                    (str/split-lines (view/view (assoc drawn :color? false)))))]
     (state/update-state screen {:type :click :target (view/hit screen x y)}))))

(def ^:private job-module
  (str "(dot.module/defmodule job {})\n"
       "(install (step \"Direct\" (sh {:out :inherit} \"echo\" \"direct-line\") (sh \"echo\" \"quiet-line\"))\n"
       "         (step \"Elevated\" (sh \"sudo\" \"echo\" \"elevated-line\"))\n"
       "         (step \"Prompting\" :interactive true (sh {:out :inherit} \"echo\" \"aside-line\"))\n"
       "         (step \"Name\" :ask {:id \"git-name\" :question \"Name\" :default \"\"}\n"
       "           (sh {:out :inherit} \"echo\" (str \"name=\" (:answer (ctx))))))\n"))

(defn- fake-sudo!
  "A stand-in that accepts hunter2, and keeps it for later commands only when keeps? is true."
  [{:keys [dirs]} keeps?]
  (let [file (fs/path (:bin dirs) "sudo")
        root (:home dirs)]
    (put! file (str "#!/bin/sh\n"
                    "echo \"$*\" >> '" root "/argv'\n"
                    "case \"$1\" in\n"
                    "  -S) read -r pw; [ \"$pw\" = hunter2 ] || exit 1\n"
                    (if keeps? (str "      touch '" root "/ticket';;\n") "      ;;\n")
                    "  -n) [ -f '" root "/ticket' ] || exit 1; shift; [ \"$1\" = -v ] || exec \"$@\";;\n"
                    "  *) echo prompted; exec \"$@\";;\n"
                    "esac\n"))
    (fs/set-posix-file-permissions file "rwx------")))

(defn- with-fake-sudo
  "Call f inside a run whose PATH finds the stand-in first, never the real sudo."
  [{:keys [dirs] :as e} f]
  (exec/with-session (assoc e :dry-run false)
    #(do (assert (str/starts-with? (str (exec/which "sudo")) (:bin dirs)))
         (f))))

(defn- drive
  "Answer the job's events until it is done, as the screen and the terminal would."
  [job password]
  (loop [seen [], polls 0]
    (let [{:keys [type ready returned] :as event} (install/next-event job)]
      (case type
        :done {:seen seen :done event}
        :password (do (install/reply! job (when password (constantly password)))
                      (recur (conj seen type) polls))
        :aside (do (deliver ready true)
                   (deref returned 10000 nil)
                   (recur (conj seen type) polls))
        (do (assert (< polls 300) "the job does not finish")
            (recur seen (inc polls)))))))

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
