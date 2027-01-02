(ns dot.answers-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.answers :as answers]
            [dot.main :as main]
            [dot.os :as os]
            [dot.resolve :as resolve]
            [dot.ui :as ui]))

(declare make-env cli module! log-lines at-console host-answers!)

(deftest flag-beats-saved-beats-prompt-beats-default
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          yes-no {:id "go" :type :yes-no :text "Go?" :default false}
          text {:id "name" :type :text :text "Name" :default "fallback"}]
      (is (= [false "fallback"] (mapv #(answers/answer env %) [yes-no text])))
      (with-redefs [ui/ask-yn (constantly true)
                    ui/ask-input (constantly "typed")]
        (is (= [true "typed"] (mapv #(answers/answer env %) [yes-no text])))
        (answers/save! (assoc env :answer-flags {"go" false "name" "kept"}))
        (is (= [false "kept"] (mapv #(answers/answer env %) [yes-no text])))
        (let [flagged (assoc env :answer-flags {"go" true "name" "flag"})]
          (is (= [true "flag"] (mapv #(answers/answer flagged %) [yes-no text])))))
      (testing "a saved answer of the wrong type is ignored"
        (answers/save! (assoc env :answer-flags {"go" "later"}))
        (is (false? (answers/answer env yes-no))))
      (testing "answers belong to one host"
        (is (= {} (answers/saved (assoc env :host "other"))))))))

(deftest choices-limit-what-is-accepted-and-kept
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          pick {:id "pick" :type :text :text "Pick" :default "a" :choices ["a" "b"]}
          typed (fn [line] (at-console line #(answers/answer env pick)))]
      (binding [*err* (java.io.StringWriter.)]
        (is (= "typo" (typed "typo\n")))
        (is (= {} (answers/saved env)))
        (answers/save! (assoc env :answer-flags {"pick" "typo"}))
        (is (= "b" (typed "b\n")) "a saved value outside the choices asks again")
        (is (= {"pick" "b"} (answers/saved env)))))))

(deftest declined-steps-do-nothing-and-text-reaches-the-body
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (is (zero? (:exit (cli env "install" "asks"))))
      (is (= ["name=anon"] (log-lines env)))
      (is (zero? (:exit (cli env "--yes" "go" "--set" "name=a=b" "install" "asks"))))
      (is (= ["name=anon" "go" "name=a=b"] (log-lines env)))
      (testing "saved answers apply to the next install"
        (is (zero? (:exit (cli env "select" "asks"))))
        (is (zero? (:exit (cli env "update"))))
        (is (= ["go" "name=a=b"] (take-last 2 (log-lines env)))))
      (testing "a flag overrides and replaces the saved answer"
        (let [{:keys [exit err]} (cli env "--no" "go" "install" "asks")]
          (is (zero? exit))
          (is (str/includes? err "Answered no."))
          (is (str/includes? err "Run it later")))
        (is (= "name=a=b" (last (log-lines env))))
        (is (= {"go" false "name" "a=b"} (answers/saved env)))))))

(deftest the-git-identity-is-never-kept-or-read-back
  (fs/with-temp-dir [root {}]
    (let [env (assoc (make-env root) :answer-flags {"git-name" "Somebody" "git-email" "a@example.org" "go" true})
          name-question {:id "git-name" :type :text :text "Name" :default ""}]
      (answers/save! env)
      (is (= {"go" true} (answers/saved env)))
      (with-redefs [ui/ask-input (fn [ctx & _]
                                   ((:on-console-answer ctx) "Typed")
                                   "Typed")]
        (is (= "Typed" (answers/answer (dissoc env :answer-flags) name-question))))
      (is (not (str/includes? (slurp (str (fs/path (:state-dir env) "answers" (str (:host env) ".edn")))) "git-")))
      (testing "a hand-written entry is neither read nor carried to the tracked file"
        (spit (str (fs/path (:state-dir env) "answers" (str (:host env) ".edn"))) "{\"git-name\" \"Hand\" \"go\" true}")
        (is (= "" (answers/answer (dissoc env :answer-flags) name-question)))
        (answers/save-host! env)
        (is (not (str/includes? (slurp (answers/host-file env)) "git-name"))))
      (testing "only the identity: nothing is written at all"
        (answers/reset-local! env)
        (answers/save! (assoc env :answer-flags {"git-name" "Somebody"}))
        (is (not (fs/exists? (fs/path (:state-dir env) "answers" (str (:host env) ".edn")))))))))

(deftest previews-save-nothing
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (doseq [args [["--dry-run" "install"] ["--plan" "install"] ["options"]]]
        (is (zero? (:exit (apply cli env "--yes" "go" (conj args "asks")))) (pr-str args))
        (is (not (fs/exists? (:state-dir env))) (pr-str args)))
      (is (str/includes? (:err (cli env "--no" "go" "--dry-run" "install" "asks")) "Answered no."))
      (is (= [] (log-lines env))))))

(deftest bad-answer-flags-fail-before-any-step
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (doseq [[flags message]
              [[["--yes" "nope"] "Unknown question id: nope (known: go, hidden, name)"]
               [["--set" "go=yes"] "go is a yes/no question"]
               [["--no" "name"] "name takes text"]
               [["--set" "name"] "--set needs ID=VALUE."]
               [["--yes"] "--yes needs a question id."]]]
        (let [{:keys [exit err]} (apply cli env (concat ["install" "asks"] flags))]
          (is (= 1 exit) (pr-str flags))
          (is (str/includes? err message) err)))
      (is (= [] (log-lines env)))
      (is (not (fs/exists? (:state-dir env)))))))

(deftest questions-are-listed-without-running-steps
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (answers/save! (assoc env :answer-flags {"go" true}))
      (is (= [{:module "asks" :id "go" :type :yes-no :text "Go?" :default false :saved true :source :local}
              {:module "asks" :id "name" :type :text :text "Name" :default "anon" :saved nil :source nil}]
             (answers/questions env (resolve/plan env ["asks"]))))
      (is (= (str "go (asks, yes/no, default no, answer yes local): Go?\n"
                  "name (asks, text, default anon, answer -): Name\n")
             (:out (cli env "options" "asks"))))
      (is (= [] (log-lines env))))))

(deftest console-answers-are-kept-and-not-asked-again
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (is (zero? (:exit (at-console "y\nbob\n" #(cli env "install" "asks")))))
      (is (= {"go" true "name" "bob"} (answers/saved env)))
      (is (zero? (:exit (at-console "n\neve\n" #(cli env "install" "asks")))))
      (is (= ["go" "name=bob" "go" "name=bob"] (log-lines env)))
      (is (not (fs/exists? (answers/host-file env)))))))

(deftest only-a-console-that-answered-is-remembered
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (testing "no console, or end of input"
        (is (zero? (:exit (cli env "install" "asks"))))
        (is (zero? (:exit (at-console "" #(cli env "install" "asks")))))
        (is (= {} (answers/saved env))))
      (testing "a dry run reads nothing"
        (is (zero? (:exit (at-console "y\nbob\n" #(cli env "--dry-run" "install" "asks")))))
        (is (= {} (answers/saved env))))
      (testing "an empty line at the console accepts the default"
        (is (zero? (:exit (at-console "\n\n" #(cli env "install" "asks")))))
        (is (= {"go" false "name" "anon"} (answers/saved env)))))))

(deftest host-file-answers-apply-below-local-ones
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          content "{\"go\" true\n \"name\" \"tracked\"}\n"]
      (module! env)
      (host-answers! env content)
      (is (zero? (:exit (at-console "n\ntyped\n" #(cli env "install" "asks")))))
      (is (= ["go" "name=tracked"] (log-lines env)))
      (is (= {} (answers/saved env)))
      (is (zero? (:exit (cli env "--set" "name=mine" "install" "asks"))))
      (is (= ["go" "name=mine"] (take-last 2 (log-lines env))))
      (is (= (str "go (asks, yes/no, default no, answer yes from host file): Go?\n"
                  "name (asks, text, default anon, answer mine local): Name\n")
             (:out (cli env "options" "asks"))))
      (is (= content (slurp (answers/host-file env)))))))

(deftest save-host-merges-and-reset-forgets
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (module! env)
      (host-answers! env "{\"kept\" true \"go\" true}")
      (answers/save! (assoc env :answer-flags {"go" false "name" "mine"}))
      (is (zero? (:exit (cli env "--dry-run" "options" "--save-host"))))
      (is (zero? (:exit (cli env "--dry-run" "options" "--reset"))))
      (is (= "{\"kept\" true \"go\" true}" (slurp (answers/host-file env))))
      (is (zero? (:exit (cli env "options" "--save-host"))))
      (is (= "{\"go\" false\n \"kept\" true\n \"name\" \"mine\"}\n" (slurp (answers/host-file env))))
      (is (= {"go" false "name" "mine"} (answers/saved env)))
      (is (zero? (:exit (cli env "options" "--reset"))))
      (is (= {} (answers/saved env)))
      (is (fs/exists? (answers/host-file env))))))

(deftest stored-answer-flags-are-checked
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (doseq [[args message]
              [[["install" "--save-host"] "--save-host requires options."]
               [["install" "--reset"] "--reset requires select or options."]
               [["options" "--save-host" "--reset"] "cannot be combined"]
               [["options" "--reset" "asks"] "take no module names or answers"]
               [["options" "--save-host" "--yes" "go"] "take no module names or answers"]]]
        (let [{:keys [exit err]} (apply cli env args)]
          (is (= 1 exit) (pr-str args))
          (is (str/includes? err message) err))))))

(deftest selection-replaces-the-host-list-until-reset
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)
          tracked (resolve/host-file env)]
      (module! env)
      (fs/create-dirs (fs/path (:repo env) "other"))
      (spit (str (fs/path (:repo env) "other" "module.clj"))
            "(dot.module/defmodule other {})\n(install)")
      (fs/create-dirs (fs/parent tracked))
      (spit tracked "asks\n")
      (is (= 1 (:exit (cli env "select"))))
      (is (= 1 (:exit (cli env "select" "missing"))))
      (is (zero? (:exit (cli env "--dry-run" "select" "other"))))
      (is (= "asks\n" (:out (cli env "--plan" "update"))))
      (is (zero? (:exit (cli env "select" "other"))))
      (is (= "other\n" (:out (cli env "--plan" "update"))))
      (is (= "other\n" (:out (cli env "--plan" "install"))))
      (is (str/includes? (:out (cli env "status")) "other"))
      (is (not (str/includes? (:out (cli env "status")) "asks")))
      (is (= "" (:out (cli env "options"))))
      (is (= "asks\n" (slurp tracked)))
      (is (zero? (:exit (cli env "select" "--reset"))))
      (is (= "asks\n" (:out (cli env "--plan" "update")))))))

(defn- make-env [root]
  (assoc (os/platform {"HOME" (str (fs/path root "home"))
                       "XDG_STATE_HOME" (str (fs/path root "state"))
                       "DOT_OS" "linux" "DOT_DISTRO" "arch"})
         :repo (str (fs/path root "repo")) :host "testhost" :env {} :color? false))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))

(defn- module!
  "A module that logs what its steps did."
  [{:keys [repo]}]
  (let [log (pr-str (str (fs/path repo "log")))]
    (fs/create-dirs (fs/path repo "asks"))
    (spit (str (fs/path repo "asks" "module.clj"))
          (str "(dot.module/defmodule asks {})\n"
               "(install\n"
               " (step \"Go\" :ask {:id \"go\" :question \"Go?\" :default false :hint \"Run it later\"}\n"
               "   (spit " log " \"go\\n\" :append true))\n"
               " (step \"Hidden\" :when false :ask {:id \"hidden\" :question \"Hidden?\" :default true}\n"
               "   (spit " log " \"hidden\\n\" :append true))\n"
               " (step \"Name\" :ask {:id \"name\" :question \"Name\" :default \"anon\"}\n"
               "   (spit " log " (str \"name=\" (:answer (ctx)) \"\\n\") :append true)))\n"))))

(defn- log-lines [{:keys [repo]}]
  (let [log (fs/file repo "log")]
    (if (fs/exists? log) (str/split-lines (slurp log)) [])))

(defn- at-console
  "Call f with a console on which `typed` is entered."
  [typed f]
  (with-redefs [ui/console? (constantly true)]
    (with-in-str typed (f))))

(defn- host-answers! [env content]
  (let [file (answers/host-file env)]
    (fs/create-dirs (fs/parent file))
    (spit file content)))
