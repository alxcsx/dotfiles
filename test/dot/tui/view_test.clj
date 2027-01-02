(ns dot.tui.view-test
  "What each screen draws: layout, widths, colours and tabs."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.tui.ansi :as ansi]
            [dot.tui.boxes :as boxes]
            [dot.tui.fixtures-test :refer [click grouped logged model opened plain press toggle-row widest]]
            [dot.tui.state :as state]
            [dot.tui.theme :as theme]
            [dot.tui.view :as view]
            [dot.tui.view.report :as report]))

(declare busy-screens)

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

(deftest about-shows-project-and-checkout-details
  (let [screen (assoc (opened) :tab :about :info {:version "a1b2c3d (2026-10-15)"})
        text (view/view screen)]
    (doseq [part ["[ 5 About ]" "████" "Installs dotfiles, packages and services."
                  "a1b2c3d (2026-10-15)" "Alex Candido" "AGPL-3.0"
                  "https://github.com/alxcsx/dotfiles" "tab/1-5 tabs"]]
      (is (str/includes? text part) part))
    (is (str/includes? (view/view (dissoc screen :info)) "Version  unknown"))
    (let [compact (view/view (assoc screen :width 40 :height 12))]
      (is (not (str/includes? compact "█")))
      (is (str/includes? compact "a1b2c3d (2026-10-15)"))
      (is (str/includes? compact "https://github.com/alxcsx/dotfiles")))))

(deftest the-drift-tab-explains-itself
  (let [screen (assoc (opened) :tab :drift :drift ["htop" "cask:vlc"] :width 100)
        text (view/view screen)]
    (is (str/includes? text "Drift · 2 undeclared"))
    (is (str/includes? text "no module declares, so a fresh install would not have them"))
    (is (str/includes? text ":packages"))
    (is (str/includes? text "htop"))))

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
     :about (assoc base :tab :about :info {:version long-text})
     :searched (assoc base :tab :log :log [(str "\u001b[31m" long-text "\u001b[0m")]
                      :search {:query "long" :at 0})
     :typing (assoc base :tab :log :search {:typing true :text long-text})
     :tree (assoc (grouped) :cursor 1)
     :readme (let [screen (assoc base :cursor 0)]
               (assoc screen :readmes {["a" 44] [[{:text long-text :style :md-code}]]
                                       ["a" 70] [[{:text long-text}]]}))}))
