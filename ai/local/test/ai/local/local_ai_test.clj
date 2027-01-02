(ns ai.local.local-ai-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.answers :as answers]
            [dot.exec :as exec]
            [dot.module :as module]
            [dot.os :as os]
            [dot.step :as step]
            [dot.ui :as ui]
            [ai.local.local-ai-pull :as pull]))

(declare capture put! ex-code local-ai-key)

(deftest hardware-profile-must-have-a-preset
  (fs/with-temp-dir [root {}]
    (put! (fs/path root "cpu.ini") "")
    (put! (fs/path root "gpu-8gb.ini") "")
    (is (= "cpu" (pull/known-profile (str root) " cpu ")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Choose one of: cpu, gpu-8gb"
                          (pull/known-profile (str root) "gpu-8g")))))

(deftest mistyped-hardware-profile-is-not-kept-or-replaced-by-the-detected-one
  (fs/with-temp-dir [root {}]
    (let [env (assoc (os/platform {"HOME" (str (fs/path root "home"))
                                   "XDG_CONFIG_HOME" (str (fs/path root "config"))
                                   "XDG_STATE_HOME" (str (fs/path root "state"))
                                   "DOT_OS" "linux" "DOT_DISTRO" "arch"})
                     :host "testhost" :repo (str (fs/absolutize ".")) :env {} :color? false
                     :module "ai/local" :module-dir (str (fs/absolutize "ai/local")) :halt? false)
          preset (fs/path root "config" "llamacpp" "models-preset.ini")
          flags (fn [value] (assoc env :answer-flags {"llama-profile" value}))
          install (:install (module/load-module (:module-dir env)))
          run (fn []
                (let [steps (filter #(re-find #"hardware profile|llama.cpp preset|Download local" (:desc %))
                                    (install env))]
                  (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
                    (with-in-str "gpu-8g\n" (step/run-steps! :run env steps)))))]
      (fs/create-dirs (fs/parent preset))
      (with-redefs [exec/probe (fn [& _] {:exit 1 :out ""})
                    ui/console? (constantly true)]
        (is (= 1 (:exit (run))))
        (is (not (fs/exists? preset)))
        (is (= {} (answers/saved env)))
        (answers/save! (flags "old-typo"))
        (is (= 1 (:exit (run))) "a bad saved answer asks again")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"llama-profile takes one of: cpu, gpu-16gb, gpu-8gb"
                              (answers/check-flags! (flags "gpu-8g")
                                                    {:modules ["ai/local"]
                                                     :definitions {"ai/local" {:module-dir (:module-dir env)
                                                                               :requires (constantly [])
                                                                               :install install}}})))))))

(deftest manifests-parse-and-profiles-match
  (let [global (str "# alias|profiles|hf_repo|filename|approx_gb\n"
                    "local-fast|gpu-16gb,gpu-8gb,cpu|Qwen/Qwen3-8B-GGUF|qwen3-8b.gguf|5\n\n"
                    "local-code|gpu-16gb|b/q|q.gguf|35\n")
        host "local-fast|Qwen/Qwen3-8B-GGUF|Qwen3-8B-Q4_K_M.gguf|qwen3-8b.gguf|5\n"]
    (is (= 2 (count (pull/parse-manifest global :global))))
    (is (= {:alias "local-fast" :profiles "gpu-16gb,gpu-8gb,cpu"
            :repo "Qwen/Qwen3-8B-GGUF" :file "qwen3-8b.gguf"
            :size-gb 5 :size "5"}
           (first (pull/parse-manifest global :global))))
    (is (= {:alias "local-fast" :repo "Qwen/Qwen3-8B-GGUF"
            :remote-file "Qwen3-8B-Q4_K_M.gguf" :local-file "qwen3-8b.gguf"
            :size-gb 5 :size "5"}
           (first (pull/parse-manifest host :host)))))
  (is (pull/profile-matches? "gpu-16gb,gpu-8gb" "gpu-8gb"))
  (is (not (pull/profile-matches? "gpu-16gb,gpu-8gb" "gpu"))))

(deftest the-host-is-detected-from-env-state-or-scutil
  (is (= "janga" (pull/detect-host {"DOT_HOST" "Janga.local"
                                    "DOT_OS" "linux" "HOME" "/tmp"})))
  (fs/with-temp-dir [root {}]
    (put! (fs/path root "state/dotfiles/host") "derby\n")
    (is (= "derby" (pull/detect-host {"HOME" (str root) "DOT_OS" "linux"
                                      "XDG_STATE_HOME" (str (fs/path root "state"))})))
    (let [calls (atom [])
          command (fn [argv]
                    (swap! calls conj argv)
                    (when (= argv ["scutil" "--get" "LocalHostName"])
                      "MacBook-Pro.local"))]
      (is (= "macbook-pro" (pull/detect-host {"HOME" (str root) "DOT_OS" "darwin"} command)))
      (is (some #(= ["scutil" "--get" "LocalHostName"] %) @calls)))))

(deftest pull-commands-follow-the-available-downloader
  (let [entry {:alias "local-fast" :repo "Qwen/Qwen3-8B-GGUF"
               :remote-file "Qwen3-8B-Q4_K_M.gguf" :local-file "qwen3-8b.gguf"
               :size-gb 5 :size "5"}
        opts {:models-dir "/tmp/models"}]
    (is (= [["mkdir" "-p" "/tmp/models"]
            ["hf" "download" "Qwen/Qwen3-8B-GGUF" "Qwen3-8B-Q4_K_M.gguf"
             "--local-dir" "/tmp/models"]
            ["mv" "/tmp/models/Qwen3-8B-Q4_K_M.gguf" "/tmp/models/qwen3-8b.gguf"]]
           (pull/pull-commands entry (assoc opts :which #(= % "hf")))))
    (is (= ["huggingface-cli" "download" "Qwen/Qwen3-8B-GGUF" "Qwen3-8B-Q4_K_M.gguf"
            "--local-dir" "/tmp/models"]
           (second (pull/pull-commands entry (assoc opts :which #(= % "huggingface-cli"))))))
    (is (= [["mkdir" "-p" "/tmp/models"]
            ["curl" "-fL" "-C" "-" "-o" "/tmp/models/Qwen3-8B-Q4_K_M.gguf.part"
             "https://huggingface.co/Qwen/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf"]
            ["mv" "/tmp/models/Qwen3-8B-Q4_K_M.gguf.part" "/tmp/models/Qwen3-8B-Q4_K_M.gguf"]
            ["mv" "/tmp/models/Qwen3-8B-Q4_K_M.gguf" "/tmp/models/qwen3-8b.gguf"]]
           (pull/pull-commands entry (assoc opts :which (constantly false)))))))

(deftest arguments-parse-into-a-mode-and-targets
  (is (= {:do-list true :dry-run false :help false :mode nil :profile nil
          :host-name nil :targets [] :empty false}
         (pull/parse-args ["--list"])))
  (let [p (pull/parse-args ["--host" "janga" "--list"])]
    (is (= :host (:mode p)))
    (is (= "janga" (:host-name p)))
    (is (:do-list p)))
  (let [p (pull/parse-args ["--host"] {:vars {"DOT_HOST" "Janga"
                                              "DOT_OS" "linux" "HOME" "/tmp"}})]
    (is (= "janga" (:host-name p))))
  (is (= 0 (:exit (capture #(pull/run-cli ["--help"] {})))))
  (is (= 2 (:exit (capture #(pull/run-cli ["--bogus"] {})))))
  (let [p (pull/parse-args ["--profile" "gpu-8gb"])]
    (is (= :profile (:mode p)))
    (is (= "gpu-8gb" (:profile p))))
  (let [p (pull/parse-args ["local-fast" "local-code"])]
    (is (= ["local-fast" "local-code"] (:targets p))))
  (is (:help (pull/parse-args ["--dry-run" "--help"])))
  (is (:error (pull/parse-args [])))
  (is (:error (pull/parse-args ["--bogus"]))))

(deftest run-cli-dry-runs-lists-and-refuses-low-disk
  (fs/with-temp-dir [root {}]
    (let [mdir (fs/path root "ai" "local")
          models (fs/path root "models")
          _ (put! (fs/path mdir "models.manifest")
                  (str "# alias|profiles|hf_repo|filename|approx_gb\n"
                       "local-fast|gpu-16gb,gpu-8gb,cpu|Qwen/Qwen3-8B-GGUF|qwen3-8b.gguf|5\n"
                       "local-code|gpu-16gb|b/q|q.gguf|35\n"))
          _ (put! (fs/path mdir "hosts/janga/models.manifest")
                  "local-fast|Qwen/Qwen3-8B-GGUF|Qwen3-8B-Q4_K_M.gguf|qwen3-8b.gguf|5\n")
          vars {"HOME" (str root) "DOT_OS" "linux" "LLAMACPP_MODELS_DIR" (str models)}
          opts {:module-dir (str mdir) :vars vars :which (constantly false)}]
      (let [r (capture #(pull/run-cli ["--dry-run" "local-fast"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "[dry-run] curl -fL -C - -o"))
        (is (str/includes? (:out r) "would download local-fast"))
        (is (not (fs/exists? models))))
      (let [r (capture #(pull/run-cli ["--dry-run" "--host" "janga"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "[dry-run] curl -fL"))
        (is (not (fs/exists? models))))
      (let [r (capture #(pull/run-cli ["--dry-run" "--profile" "gpu-8gb"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "would download local-fast"))
        (is (not (str/includes? (:out r) "local-code"))))
      (let [r (capture #(pull/run-cli ["--profile" "nope" "--dry-run"] opts))]
        (is (= 1 (:exit r))))
      (let [r (capture #(pull/run-cli ["--host" "nope" "--dry-run"] opts))]
        (is (= 1 (:exit r))))
      (let [r (capture #(pull/run-cli ["--list"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "ALIAS"))
        (is (str/includes? (:out r) "local-fast")))
      (let [r (capture #(pull/run-cli ["--host" "janga" "--list"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "janga"))
        (is (str/includes? (:out r) "qwen3-8b.gguf")))
      (fs/create-dirs models)
      (put! (fs/path models "qwen3-8b.gguf") "data")
      (let [r (capture #(pull/run-cli ["--dry-run" "local-fast"] opts))]
        (is (= 0 (:exit r)))
        (is (str/includes? (:out r) "already present"))
        (is (not (str/includes? (:out r) "[dry-run] curl"))))
      (let [r (capture #(pull/run-cli ["--list"] opts))]
        (is (str/includes? (:out r) "(installed)")))
      (is (= 1 (ex-code #(pull/pull-one!
                          (first (pull/parse-manifest "local-fast|gpu-16gb|r|f|5" :global))
                          {:models-dir (str (fs/path root "small-models"))
                           :which (constantly false)
                           :free-gb (constantly 1)})))))))

(deftest pull-checks-model-size-plus-headroom
  (fs/with-temp-dir [root {}]
    (let [models (str (fs/path root "models"))
          entry (first (pull/parse-manifest "local-fast|gpu-8gb|r/f|model.gguf|5" :global))
          run (fn [free]
                (let [calls (atom [])]
                  (with-redefs [exec/run! (fn [argv _]
                                            (swap! calls conj argv)
                                            (when (= "curl" (first argv))
                                              (spit (nth argv 5) "data"))
                                            0)]
                    (let [code (binding [*out* (java.io.StringWriter.)]
                                 (ex-code #(pull/pull-one! entry {:models-dir models
                                                                  :which (constantly false)
                                                                  :free-gb (constantly free)})))]
                      [code @calls]))))]
      (let [[code calls] (run 12)]
        (is (= 1 code))
        (is (empty? calls))
        (is (not (fs/exists? (fs/path models "model.gguf")))))
      (let [[code calls] (run 13)]
        (is (= 0 code))
        (is (= [["curl" "-fL" "-C" "-" "-o" (str models "/model.gguf.part")
                 "https://huggingface.co/r/f/resolve/main/model.gguf"]] calls))
        (is (= "data" (slurp (str (fs/path models "model.gguf")))))))))

(deftest local-ai-key-adds-lists-and-revokes-client-keys
  (fs/with-temp-dir [root {}]
    (let [log (str (fs/path root "systemctl.log"))
          fake (put! (fs/path root "bin/systemctl") (str "#!/bin/sh\necho \"$@\" >> '" log "'\n"))
          _ (fs/set-posix-file-permissions fake "rwxr-xr-x")
          file (fs/path root "llamacpp/api-keys")
          run (fn [& args] (apply local-ai-key root args))
          secret (fn [result] (str/trim (:out result)))
          a (run "add" "laptop")
          b (run "add" "phone.2")]
      (is (= [0 0] [(:exit a) (:exit b)]))
      (is (re-matches #"sk-[A-Za-z0-9_-]{43}" (secret a)))
      (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions file))))
      (let [lines (str/split-lines (slurp (str file)))]
        (is (= ["# local" "# laptop" "# phone.2"] (take-nth 2 lines)))
        (is (= [(secret a) (secret b)] (take-nth 2 (drop 3 lines))))
        (is (= 3 (count (distinct (take-nth 2 (rest lines)))))))
      (is (= "laptop\nphone.2\n" (:out (run "list"))))
      (is (= "laptop\n" (:out (run "list" "laptop"))))
      (let [before (slurp (str file))]
        (doseq [args [["add" "laptop"] ["add" "local"] ["revoke" "local"] ["add" "a b"] ["add" "x\n# y"]
                      ["add" "-x"] ["revoke" "nobody"] ["list" "nobody"] ["add"] ["drop" "laptop"]]]
          (is (pos? (:exit (apply run args))) (pr-str args)))
        (is (= before (slurp (str file)))))
      (is (= 0 (:exit (run "revoke" "laptop"))))
      (is (not (str/includes? (slurp (str file)) (secret a))))
      (is (str/includes? (slurp (str file)) (secret b)))
      (is (= 0 (:exit (run "revoke" "phone.2"))))
      (is (not (fs/exists? file)))
      (is (= (repeat 4 "--user try-restart llamacpp-daemon") (str/split-lines (slurp log)))))))

(deftest local-ai-key-refuses-to-rewrite-a-file-it-does-not-understand
  (fs/with-temp-dir [root {}]
    (let [file (put! (fs/path root "llamacpp/api-keys") "sk-handwritten\n")
          result (local-ai-key root "add" "laptop")]
      (is (= 1 (:exit result)))
      (is (= "sk-handwritten\n" (slurp (str file)))))))

(defn local-ai-key
  "Run the script with `root` as XDG_CONFIG_HOME and its fake systemctl first on PATH."
  [root & args]
  (apply proc/shell {:out :string :err :string :continue true
                     :extra-env {"XDG_CONFIG_HOME" (str root)
                                 "PATH" (str (fs/path root "bin") ":" (System/getenv "PATH"))}}
         "bb" "ai/local/bin/local-ai-key" args))

(defn capture [f]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (binding [*out* out *err* err]
      (let [code (f)]
        {:exit code :out (str out) :err (str err)}))))

(defn put! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content)
  path)

(defn ex-code [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (:ops-exit (ex-data e)))))
