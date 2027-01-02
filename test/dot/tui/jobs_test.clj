(ns dot.tui.jobs-test
  "Install jobs, effects, elevation and output capture."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.answers :as answers]
            [dot.exec :as exec]
            [dot.resolve :as resolve]
            [dot.tui.ansi :as ansi]
            [dot.tui.capture :as capture]
            [dot.tui.effects :as effects]
            [dot.tui.fixtures-test :refer [env put!]]
            [dot.tui.install :as install]
            [dot.tui.state :as state]
            [dot.tui.sudo :as sudo]
            [dot.tui.view :as view]
            [dot.tui.view.details :as details]))

(declare job-module fake-sudo! with-fake-sudo drive module!)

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
      (testing "without modules, doctor reports what ./dotsh doctor would for the host"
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

(deftest dotsh-runs-the-command-line-and-prints-usage-without-a-terminal
  (fs/with-temp-dir [root {}]
    (let [link (str (fs/path root "dotsh"))
          run (fn [cmd]
                (select-keys @(proc/process {:cmd cmd :dir (str root) :in "" :out :string :err :string})
                             [:exit :out :err]))
          script (str (fs/absolutize "dotsh"))]
      (fs/create-sym-link link (fs/absolutize "dotsh"))
      (testing "through a symlink, from another folder"
        (is (= (run [script "help"]) (run [link "help"])))
        (is (= (run [script "--bogus"]) (run [link "--bogus"]))))
      (testing "no arguments and no terminal"
        (let [result (run [link])]
          (is (= 1 (:exit result)))
          (is (str/includes? (:err result) "Usage: ./dotsh")))))))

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

(defn- module! [{:keys [repo]} name]
  (put! (fs/path repo name "module.clj")
        (str "(dot.module/defmodule " name " {})\n"
             "(install (step \"Greet\" :ask {:id \"greet\" :question \"Greet?\" :default true} (sh \"true\")))\n")))
