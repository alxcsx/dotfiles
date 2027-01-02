(ns dot.step-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.module :as module]
            [dot.step :as step]))

(declare run hook-verbs)

(deftest the-linter-hook-knows-every-module-verb
  (is (= module/verbs (hook-verbs ".clj-kondo/hooks/dot/module.clj"))))

(deftest plan-and-dry-run
  (fs/with-temp-dir [root {}]
    (let [ctx {:module "fixture" :repo (str root) :os "linux"}
          file (fs/file root "dry marker")
          forbidden (fn [_] (spit file "unexpected"))
          plan (run :plan ctx [{:desc "Must not probe" :skip-if forbidden :fn forbidden}])
          dry (run :dry-run ctx [{:desc "Skip when satisfied" :skip-if #(= "fixture" (:module %))
                                  :run-if forbidden :fn forbidden}
                                 {:desc "Run when enabled" :run-if (constantly false) :fn forbidden}
                                 {:desc "Preview command" :cmd ["touch" (str file)] :backup true}
                                 {:desc "Preview function" :fn forbidden}])]
      (is (= [{:desc "Must not probe" :status :planned}] (:results plan)))
      (is (= "" (:err plan)))
      (is (= [:skipped :noop :dry-run :dry-run] (mapv :status (:results dry))))
      (is (str/includes? (:err dry) "\t[SKIP] [fixture:1] Skipping step \"Skip when satisfied\". Condition already met."))
      (is (str/includes? (:err dry) "\t[NOOP] Skipping step \"Run when enabled\". Condition to run not met."))
      (is (str/includes? (:err dry) (str "\t[DRY-RUN] Would execute: touch " file "\n\t[DRY-RUN] Would backup target.")))
      (is (not (fs/exists? file))))))

(deftest halt-and-continue
  (fs/with-temp-dir [root {}]
    (let [ctx {:module "fixture" :repo (str root) :os "linux"}
          marker (fs/file root "run marker")
          steps [{:desc "Fail command" :cmd ["/bin/sh" "-c" "echo fixture-error >&2; exit 7"]}
                 {:desc "Touch marker" :cmd ["touch" "run marker"]}]
          halted (run :run ctx steps)]
      (is (= 1 (:exit halted)))
      (is (= 2 (:next-number halted)))
      (is (not (fs/exists? marker)))
      (is (str/includes? (:err halted) "\t\tfixture-error"))
      (let [continued (run :run (assoc ctx :halt? false) steps)]
        (is (= 1 (:exit continued)))
        (is (= 3 (:next-number continued)))
        (is (fs/regular-file? marker))
        (is (str/includes? (:err continued) "[OK] [fixture:2] Success"))))))

(deftest command-backups
  (fs/with-temp-dir [root {}]
    (let [target (fs/file root "target")
          state-dir (str (fs/path root "state"))
          backup (str state-dir "/backups" (fs/real-path root) "/target")
          ctx {:module "fixture" :repo (str root) :state-dir state-dir}
          steps [{:desc "Replace contents" :cmd ["/bin/sh" "-c" "echo new > \"$1\"" "sh" "target"]
                  :backup true}]]
      (spit target "old\n")
      (is (zero? (:exit (run :dry-run ctx steps))))
      (is (= "old\n" (slurp target)))
      (is (not (fs/exists? backup)))
      (let [ran (run :run ctx steps)]
        (is (zero? (:exit ran)))
        (is (str/includes? (:err ran) (str "Saved target to " backup))))
      (is (= "old\n" (slurp backup)))
      (is (= "new\n" (slurp target)))
      (spit target "middle\n")
      (is (zero? (:exit (run :run ctx [{:desc "Replace again" :backup true
                                        :cmd ["/bin/sh" "-c" "echo final > \"$1\"" "sh" "target"]}]))))
      (is (= "middle\n" (slurp backup)))
      (is (= "final\n" (slurp target))))))

(deftest verbose-commands-inherit-output
  (let [calls (atom [])
        ctx {:module "fixture" :repo "."}
        step {:desc "Run command" :cmd ["true"]}]
    (with-redefs [proc/process (fn [opts]
                                 (swap! calls conj opts)
                                 (delay {:exit 0 :err "" :out ""}))]
      (is (zero? (:exit (run :run (assoc ctx :verbose true) [step]))))
      (is (= {:out :inherit :err :inherit} (select-keys (first @calls) [:out :err])))
      (reset! calls [])
      (let [result (run :run (assoc ctx :verbose false) [step])]
        (is (zero? (:exit result)))
        (is (not (str/includes? (:err result) "--- Verbose Output ---")))
        (is (= {:out :discard :err :string} (select-keys (first @calls) [:out :err])))))))

(deftest a-frontend-sees-each-step-and-lends-the-terminal-to-interactive-ones
  (let [events (atom [])
        stopped? (atom false)
        frontend {:stopped? stopped?
                  :on-step #(swap! events conj (:desc %))
                  :terminal! (fn [f failed?]
                               (swap! events conj :lent)
                               (let [result (f)]
                                 (swap! events conj (if (failed? result) :failed :fine))
                                 result))}
        ctx {:module "m" :repo "." :frontend frontend :halt? false}]
    (run :run ctx [{:desc "quiet" :fn (constantly true)}
                   {:desc "skipped" :interactive true :skip-if (constantly true) :fn (constantly true)}
                   {:desc "prompts" :interactive true :fn (constantly false)}])
    (is (= ["quiet" "skipped" "prompts" :lent :failed] @events))
    (testing "a stopped run starts no further step"
      (reset! stopped? true)
      (reset! events [])
      (is (= 1 (:exit (run :run ctx [{:desc "late" :fn (fn [_] (swap! events conj :ran))}]))))
      (is (= [] @events)))))

(deftest invalid-steps-are-refused
  (let [ctx {:module "fixture" :repo "."}]
    (doseq [[bad message]
            [[{:cmd ["true"]} "missing :desc"]
             [{:desc "both" :cmd ["true"] :fn (constantly true)} "needs exactly one of :cmd or :fn"]
             [{:desc "empty" :cmd []} ":cmd must be a non-empty vector of strings or a function"]
             [{:desc "non-string" :cmd ["true" 1]} ":cmd must be a non-empty vector of strings or a function"]
             [{:desc "bad fn" :fn :not-a-fn} ":fn must be a function"]
             [{:desc "bad skip" :skip-if true :fn (fn [_] nil)} ":skip-if must be a function"]
             [{:desc "bad run" :run-if true :fn (fn [_] nil)} ":run-if must be a function"]
             [{:desc "bad backup" :backup true :fn (fn [_] nil)} ":backup needs a target path or :cmd"]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (java.util.regex.Pattern/quote message))
                            (step/run-steps! :plan ctx [bad]))))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"Unknown step mode: :bogus" (step/run-steps!
                                                                  :bogus ctx []))))
  (fs/with-temp-dir [root {}]
    (let [marker (fs/file root "marker")
          result (run :run {:module "fixture" :repo (str root)}
                      [{:desc "invalid" :cmd ["true"] :fn (fn [_] (spit (str marker) "x"))}])]
      (is (= 1 (:exit result)))
      (is (= :failed (:status (first (:results result)))))
      (is (not (fs/exists? marker))))))

(deftest closed-os-dispatch
  (is (= [:mac] (step/on-os {:module "fixture" :os "darwin"} "Set up" {:darwin [:mac]})))
  (doseq [os ["linux" "freebsd"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Module fixture, step \"Set up\": unhandled OS"
                          (step/on-os {:module "fixture" :os os} "Set up" {:darwin [:mac]})))))

(defn- run [mode ctx steps]
  (let [err (java.io.StringWriter.)
        result (binding [*err* err] (step/run-steps! mode ctx steps))]
    (assoc result :err (str err))))

(deftest command-functions-run-only-when-the-step-does
  (let [calls (atom 0)
        cmd (fn [_] (swap! calls inc) ["true"])]
    (binding [*err* (java.io.StringWriter.)]
      (step/run-steps! :plan {} [{:desc "planned" :cmd cmd}])
      (step/run-steps! :run {:module "m"} [{:desc "skipped" :cmd cmd :skip-if (constantly true)}])
      (is (zero? @calls))
      (step/run-steps! :run {:module "m" :repo "."} [{:desc "runs" :cmd cmd}]))
    (is (= 1 @calls))))

(defn- hook-verbs
  "The quoted vector that the clj-kondo hook defines as `verbs`."
  [file]
  (->> (read-string (str "[" (slurp file) "]"))
       (some (fn [form] (when (= '(def ^:private verbs) (take 2 form)) (second (last form)))))))
