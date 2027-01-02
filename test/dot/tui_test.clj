(ns dot.tui-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.answers :as answers]
            [dot.exec :as exec]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.tui.capture :as capture]
            [dot.tui.install :as install]
            [dot.tui.effects :as effects]
            [dot.tui.state :as state]
            [dot.tui.sudo :as sudo]
            [dot.tui.view :as view]))

(declare model opened press toggle-row env put! module! with-prompts click job-module fake-sudo! with-fake-sudo drive)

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
    (is (= #{"99%" "red" "err" "printed" "unfinished"} (set (capture/lines sink))))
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
      (is (= ["[!] Unknown module: absent"] (:lines message)))
      (testing "without modules, doctor reports what ./dot doctor would for the host"
        (is (str/includes? (first (:lines (effects/perform (env root) {:kind :doctor}))) "No module list for testhost"))))))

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
