(ns dot.dot-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.compat :as compat]
            [dot.main :as main]
            [dot.migrate :as migrate]
            [dot.module :as module]
            [dot.os :as os]
            [dot.state :as state]))

(declare repo make-env cli put! module! raw-module! plan expected-plan expect-failure os-fixture!)

(deftest hard-and-order-only-dependencies
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (testing "hard dependencies are added transitively; order-only ones are not"
        (expected-plan env ["install" "ai/local"] "dev/base\nai/local\n"))
      (testing "--no-deps skips hard dependencies"
        (expected-plan env ["install" "--no-deps" "ai/agents"] "ai/agents\n"))
      (testing "requested order wins where dependencies allow"
        (expected-plan env ["install" "dev/base"] "dev/base\n")
        (expected-plan env ["install" "dev/base" "core/zsh"] "core/zsh\ndev/base\n"))
      (testing "unknown module"
        (expect-failure env ["install" "does-not-exist"] "Unknown module: does-not-exist")))))

(deftest host-module-plans
  (fs/with-temp-dir [root {}]
    (testing "derby via normalized DOT_HOST"
      (expected-plan (make-env root {:host "DERBY.example"}) []
                     "core/zsh\ndev/base\nextra/syncthing\nai/agents\nai/local\ncore/unix\narch/server\nextra/backup\n"))
    (testing "janga"
      (expected-plan (make-env root {:host "janga"}) ["install"]
                     (str "core/zsh\ndev/base\ndev/backend\ndev/gamedev\ndev/devops\nextra/kitty\nextra/mntssh\ndev/emacs\n"
                          "core/unix\narch/desktop\nextra/syncthing\nai/agents\nextra/herdr\nai/local\n")))
    (testing "macos host"
      (expected-plan (make-env root {:host "mac" :os "darwin" :distro "macos/desktop"}) ["install" "macos/desktop"]
                     "core/unix\nmacos/emacs-client\nmacos/desktop\n"))
    (testing "unlisted host"
      (expect-failure (make-env root {:host "unlisted"}) ["install"] "hosts/unlisted/modules"))))

(deftest dependency-cycle
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "cycle"))
          env (make-env root {:repo-dir tree :host "testhost"})]
      (module! tree "ai" {:needs ["dev"]})
      (module! tree "dev" {:needs ["ai"]})
      (expect-failure env ["install" "ai"] "Dependency cycle"))))

(deftest os-distro-constraints-and-conditional-edges
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "os-tree"))
          env (fn [os-name distro]
                (make-env root {:repo-dir tree :host "testhost" :os os-name :distro distro}))]
      (os-fixture! tree)
      (testing "OS constraints"
        (expected-plan (env "linux" "arch") ["install" "linux_only"] "linux_only\n")
        (expect-failure (env "macos" "macos") ["install" "linux_only"]
                        "Module linux_only only works on linux")
        (expected-plan (env "macos" "macos") ["install" "mac_only"] "mac_only\n")
        (expect-failure (env "linux" "arch") ["install" "mac_only"]
                        "Module mac_only only works on macos")
        (expected-plan (env "linux" "arch") ["install" "arch_only"] "arch_only\n")
        (expect-failure (env "linux" "ubuntu") ["install" "arch_only"]
                        "Module arch_only only works on arch"))
      (testing "conditional hard edges"
        (expected-plan (env "linux" "arch") ["install" "cond_hard"] "dep1\ncond_hard\n")
        (expected-plan (env "macos" "macos") ["install" "cond_hard"] "cond_hard\n")
        (expected-plan (env "macos" "macos") ["install" "mac_cond"] "dep1\nmac_cond\n")
        (expected-plan (env "linux" "arch") ["install" "mac_cond"] "mac_cond\n"))
      (testing "conditional order-only edges order selected modules without adding them"
        (expected-plan (env "linux" "arch") ["install" "cond_soft" "soft_dep"]
                       "soft_dep\ncond_soft\n")
        (expected-plan (env "macos" "macos") ["install" "cond_soft" "soft_dep"]
                       "cond_soft\nsoft_dep\n"))
      (testing "invalid dependency entry"
        (expect-failure (env "linux" "arch") ["install" "bad"] "Invalid dependency entry")))))

(deftest shell-modules-install-after-zsh
  (fs/with-temp-dir [root {}]
    (doseq [shell-dir (sort-by str (fs/glob repo "**/shell"))
            :when (and (fs/directory? shell-dir) (fs/exists? (fs/path (fs/parent shell-dir) "module.clj")))
            :let [module (str (fs/relativize repo (fs/parent shell-dir)))]
            :when (not= module "core/zsh")]
      (testing module
        (let [opts (when (= module "macos/desktop") {:os "macos" :distro "macos"})]
          (expected-plan (make-env root opts) ["--no-deps" "install" module "core/zsh"] (str "core/zsh\n" module "\n")))))))

(deftest host-lists-resolve-without-cycles
  (fs/with-temp-dir [root {}]
    (doseq [host-file (sort-by str (fs/glob repo "hosts/*/modules"))
            :when (fs/regular-file? host-file)]
      (let [host (str (fs/file-name (fs/parent host-file)))
            macos? (some #{"macos/desktop"} (str/split-lines (slurp (str host-file))))
            env (make-env root (cond-> {:host host}
                                 macos? (assoc :os "macos" :distro "macos")))
            {:keys [exit err]} (plan env "install")]
        (testing (str "host " host)
          (is (zero? exit) (str "Host " host " failed to plan:\n" err)))))))

(deftest module-contract-and-default-dir
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))]
      (put! (fs/file tree "no-install" "module.clj") "(dot.module/defmodule no-install {})")
      (put! (fs/file tree "no-header" "module.clj") "(dot.module/install)")
      (put! (fs/file tree "here-mod" "module.clj")
            (str "(dot.module/defmodule here-mod {})\n"
                 "(install (link \"file\" :to (str (here \"dest\"))))\n"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid module contract"
                            (module/load-module (str (fs/path tree "no-install")))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid module contract"
                            (module/load-module (str (fs/path tree "no-header")))))
      (let [manifest (module/load-module (str (fs/path tree "here-mod")))
            steps ((:install manifest) {:repo tree :dirs {}})]
        (is (= (str (fs/path tree "here-mod" "dest"))
               (nth (:cmd (first steps)) 3)))))))

(deftest nested-modules
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})]
      (put! (fs/file tree "core" "unix" "module.clj")
            "(dot.module/defmodule core.unix {})\n(install)")
      (put! (fs/file tree "core" "unix" "shell" "rc.zsh") "")
      (put! (fs/file tree "deep" "er" "still" "module.clj")
            "(dot.module/defmodule deep.er.still {:needs [core/unix]})\n(install)")
      (testing "the folder path is the module name"
        (expected-plan env ["install" "deep/er/still"] "core/unix\ndeep/er/still\n"))
      (testing "a group folder is not a module"
        (expect-failure env ["install" "core"] "Unknown module: core"))
      (testing "paths cannot leave the repo"
        (expect-failure env ["install" "core/../core/unix"] "Unknown module"))
      (testing "shell links are named from the full name"
        (let [steps ((:install (module/load-module (str (fs/path tree "core" "unix"))))
                     (assoc env :module "core/unix"))]
          (is (some #(str/ends-with? (last (:cmd %)) "conf.d/rc/core-unix.zsh") steps)))))))

(deftest old-module-names-in-state
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (fs/create-dirs (:state-dir env))
      (spit (:state-file env) "ai|installed\nunix_base|installed\ncore/unix|installed\n")
      (is (= ["ai/agents|installed" "core/unix|installed"] (state/read-state env)))
      (expected-plan env ["install" "arch/desktop"] "core/unix\nextra/kitty\narch/desktop\n")
      (state/write-installed! env "dev/base")
      (is (re-matches #"ai/agents\|installed\ncore/unix\|installed\ndev/base\|installed\|[0-9a-f]{64}\n"
                      (slurp (:state-file env)))))))

(deftest help-and-no-arguments
  (fs/with-temp-dir [root {}]
    (let [env (make-env root {:host "testhost"})
          usage (:out (cli env "--help"))]
      (doseq [word ["install" "update" "status" "init" "help" "--help" "--verbose" "--dry-run" "--no-halt" "--plan" "--no-deps"]]
        (is (re-find (re-pattern (str "(?m)^  (-\\w, )?" word "\\b")) usage) word))
      (doseq [arg ["--help" "-h" "help"]]
        (is (= {:exit 0 :out usage :err ""} (cli env arg)) arg))
      (is (= {:exit 1 :out "" :err usage} (cli env))))))

(deftest init-creates-the-host-list-once
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "NewHost.lan"})
          file (fs/file tree "hosts" "newhost" "modules")]
      (doseq [module ["dev/base" "core/zsh" "extra/one"]]
        (module! tree module {}))
      (testing "unknown modules are rejected"
        (is (str/includes? (:err (cli env "init" "extra/one" "nope")) "Unknown module: nope"))
        (is (not (fs/exists? file))))
      (testing "dry run writes nothing"
        (is (zero? (:exit (cli env "--dry-run" "init"))))
        (is (not (fs/exists? (fs/path tree "hosts")))))
      (testing "default modules"
        (is (zero? (:exit (cli env "init"))))
        (is (= "dev/base\ncore/zsh\n" (slurp file))))
      (testing "an existing list is kept"
        (let [{:keys [exit err]} (cli env "init" "extra/one")]
          (is (pos? exit))
          (is (str/includes? err "already exists")))
        (is (= "dev/base\ncore/zsh\n" (slurp file))))
      (testing "given modules"
        (fs/delete file)
        (is (zero? (:exit (cli env "init" "extra/one"))))
        (is (= "extra/one\n" (slurp file)))))))

(deftest status-reports-each-state
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})
          long-name "extra/a-very-long-module-name"
          states (fn []
                   (into {} (map #(vec (str/split % #"\s*\|\s*")))
                         (rest (str/split-lines (:out (cli env "status"))))))]
      (module! tree "app" {:needs ['lib]})
      (doseq [module ["lib" "old" "absent" "legacy" long-name]]
        (module! tree module {}))
      (put! (fs/file tree "app" "conf" ".hidden") "one")
      (put! (fs/file tree "hosts" "testhost" "modules") (str "app\nabsent\nlegacy\n" long-name "\n"))
      (doseq [module ["app" "lib" "old" long-name]]
        (state/write-installed! env module))
      (spit (:state-file env) "legacy|installed\n" :append true)
      (is (= {"app" "installed" "absent" "missing" "legacy" "installed" long-name "installed"
              "lib" "dependency" "old" "extra"}
             (states)))
      (testing "columns line up under the longest name"
        (is (apply = (map #(str/index-of % "|") (str/split-lines (:out (cli env "status")))))))
      (testing "edited, added and removed files count as changes"
        (put! (fs/file tree "app" "conf" ".hidden") "two")
        (is (= "changed" ((states) "app")))
        (put! (fs/file tree "app" "conf" ".hidden") "one")
        (is (= "installed" ((states) "app")))
        (put! (fs/file tree "app" "new") "")
        (is (= "changed" ((states) "app")))
        (fs/delete (fs/file tree "app" "new"))
        (fs/delete (fs/file tree "app" "conf" ".hidden"))
        (is (= "changed" ((states) "app")))))))

(deftest install-records-the-hash-and-dry-run-does-not
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})]
      (module! tree "tool" {})
      (is (zero? (:exit (cli env "--dry-run" "install" "tool"))))
      (is (not (fs/exists? (:state-dir env))))
      (is (zero? (:exit (cli env "install" "tool"))))
      (is (re-matches #"tool\|installed\|[0-9a-f]{64}\n" (slurp (:state-file env)))))))

(deftest old-dev-state-marks-only-dev-base
  (fs/with-temp-dir [root {}]
    (let [env (make-env root)]
      (fs/create-dirs (:state-dir env))
      (spit (:state-file env) "dev|installed\n")
      (is (= ["dev/base|installed"] (state/read-state env)))
      (expected-plan env ["install" "dev/backend"] "dev/base\ndev/backend\n")
      (expected-plan env ["install" "dev/devops" "ai/agents"] "dev/base\ndev/devops\nai/agents\n"))))

(deftest old-and-dangling-shell-links-are-removed
  (fs/with-temp-dir [root {}]
    (let [env (make-env root {:repo-dir (str (fs/path root "repo")) :host "testhost"})
          conf (fs/path (get-in env [:dirs :config]) "zsh" "conf.d" "env")
          snippet (fs/path root "repo" "ai" "agents" "shell" "env.zsh")
          link! (fn [link target] (fs/create-sym-link (fs/path conf link) (str target)))]
      (put! (fs/file snippet) "")
      (fs/create-dirs conf)
      (link! "ai.zsh" (fs/path root "repo" "ai" "shell" "env.zsh"))
      (link! "dev.zsh" snippet)
      (link! "gone.zsh" (fs/path root "repo" "gone" "env.zsh"))
      (link! "ai-agents.zsh" snippet)
      (link! "theirs.zsh" (fs/path root "elsewhere"))
      (put! (fs/file conf "own.zsh") "")
      (let [[step] (filter #(= "Remove old or dangling shell module links" (:desc %))
                           (mapcat #((:steps %) env) (migrate/global-migrations env)))]
        (is ((:run-if step) env))
        ((:fn step) env))
      (is (= ["ai-agents.zsh" "own.zsh" "theirs.zsh"] (sort (map (comp str fs/file-name) (fs/list-dir conf))))))))

(deftest migrations-run-once-per-host
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})
          log (fs/file root "log")
          note (fn [text] (str "(step \"" text "\" (spit " (pr-str (str log)) " \"" text "\\n\" :append true))"))
          migration! (fn [file body]
                       (put! (fs/file tree "tool" "migrations" (str file ".clj"))
                             (str "(dot.module/defmigration tool.migrations.m" (subs file 0 4) (subs file 11) " {})\n"
                                  "(migration " body ")")))
          run (fn [& args]
                (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
                  (main/run-cli! (vec args) (constantly env))))
          lines #(if (fs/exists? log) (str/split-lines (slurp log)) [])
          recorded #(state/migrated? env (str "tool/" %))]
      (put! (fs/file tree "tool" "module.clj")
            (str "(dot.module/defmodule tool {})\n(install " (note "install") ")"))
      (migration! "2027-01-01-first" (note "first"))
      (migration! "2027-01-02-broken" "(step \"broken\" false)")
      (is (zero? (run "--plan" "install" "tool")))
      (is (zero? (run "--dry-run" "install" "tool")))
      (is (= [] (lines)))
      (is (not (fs/exists? (:state-dir env))))
      (is (pos? (run "install" "tool")))
      (is (= ["first"] (lines)))
      (is (recorded "2027-01-01-first"))
      (is (not (recorded "2027-01-02-broken")))
      (migration! "2027-01-02-broken" (note "second"))
      (is (zero? (run "install" "tool")))
      (is (zero? (run "install" "tool")))
      (is (= ["first" "second" "install" "install"] (lines))))))

(deftest plan-leaves-state-file-absent
  (fs/with-temp-dir [root {}]
    (let [env (make-env root {:host "derby"})]
      (expected-plan env ["install"] "core/zsh\ndev/base\nextra/syncthing\nai/agents\nai/local\ncore/unix\narch/server\nextra/backup\n")
      (is (not (fs/exists? (:state-dir env))))
      (fs/create-dirs (:state-dir env))
      (spit (:state-file env) "dev|installed\n")
      (expected-plan env ["install" "ai/agents"] "dev/base\nai/agents\n")
      (is (not (fs/exists? (fs/file (:state-dir env) "host")))))))

(deftest dot-entrypoint-plans
  (fs/with-temp-dir [root {}]
    (let [state (str (fs/path root "state"))
          result @(proc/process {:cmd [(str (fs/path repo "dotsh")) "--plan"]
                                 :dir repo
                                 :out :string
                                 :err :string
                                 :extra-env {"HOME" (str (fs/path root "home"))
                                             "XDG_STATE_HOME" state
                                             "DOT_HOST" "DERBY.example"
                                             "DOT_OS" "linux"
                                             "DOT_DISTRO" "arch"
                                             "DOT_NO_BOOTSTRAP" "1"}})]
      (is (zero? (:exit result)) (:err result))
      (is (= "core/zsh\ndev/base\nextra/syncthing\nai/agents\nai/local\ncore/unix\narch/server\nextra/backup\n" (:out result)))
      (is (not (fs/exists? state))))))

(def ^:private repo (str (fs/canonicalize ".")))

(deftest no-halt-reports-failed-setup-phases
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost" :os "darwin" :distro "macos"})
          failing [{:desc "fail" :fn (constantly false)}]]
      (module! tree "tool" {})
      (with-redefs [compat/compat-ensure-deps (constantly failing)
                    migrate/global-migrations (constantly [{:id "dot/broken" :steps (constantly failing)}])]
        (let [{:keys [exit out err]} (cli env "--no-halt" "install" "tool")]
          (is (= 1 exit))
          (is (str/includes? err "Failed setup: macOS Requirements, Migrations"))
          (is (not (str/includes? (str out err) "All tasks complete")))
          (is (state/installed? (state/read-state env) "tool") "the modules still run"))))))

(deftest unknown-commands-and-extra-arguments-are-named
  (fs/with-temp-dir [root {}]
    (let [env (make-env root {:host "testhost"})]
      (doseq [[args message] [[["statu"] "Unknown command: statu"]
                              [["status" "core/zsh"] "status does not accept module names"]
                              [["status" "install"] "Unexpected argument: install"]]]
        (let [{:keys [exit err]} (apply cli env args)]
          (is (= 1 exit) args)
          (is (str/includes? err message) args))))))

(deftest load-errors-name-the-module-file
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})
          file (str (fs/path tree "bad" "module.clj"))]
      (put! file "(dot.module/defmodule bad {})\n\n(install (symlink))")
      (expect-failure env ["install" "bad"] (str file ":3:"))
      (put! file "(dot.module/defmodule bad {})\n(/ 1 0)")
      (expect-failure env ["install" "bad"] (str file ": Divide by zero"))
      (is (= 1 (:exit (plan env "install" "bad")))))))

(deftest state-keeps-modules-this-checkout-lacks
  (fs/with-temp-dir [root {}]
    (let [tree (str (fs/path root "tree"))
          env (make-env root {:repo-dir tree :host "testhost"})]
      (module! tree "here" {})
      (fs/create-dirs (:state-dir env))
      (spit (:state-file env) "elsewhere/gone|installed|abc\n")
      (state/write-installed! env "here")
      (is (= "elsewhere/gone|installed|abc" (first (state/read-state env))))
      (is (state/installed? (state/read-state env) "here")))))

(defn- put! [file content]
  (fs/create-dirs (fs/parent file))
  (spit file content))

(defn- module! [repo module header]
  (put! (fs/file repo module "module.clj")
        (str "(dot.module/defmodule " module " " (pr-str header) ")\n(install)")))

(defn- raw-module! [repo module metadata]
  (put! (fs/file repo module "module.clj")
        (str "(dot.module/defmodule " module " {})\n"
             "(dot.module/declare-header! "
             (pr-str (assoc metadata :packages (or (:packages metadata) []))) ")\n"
             "(install)")))

(defn- make-env
  ([root] (make-env root {}))
  ([root {:keys [repo-dir host distro] :as opts}]
   (let [vars {"HOME" (str (fs/path root "home"))
               "XDG_STATE_HOME" (str (fs/path root "state"))
               "DOT_OS" (or (:os opts) "linux")
               "DOT_DISTRO" (or distro "arch")}
         base (os/platform vars)]
     (assoc base
            :repo (or repo-dir repo)
            :host (os/host base (or host "DERBY.example"))
            :env vars))))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))

(defn- plan [env & args]
  (apply cli env "--plan" args))

(defn- expected-plan [env args expected]
  (let [{:keys [exit out err]} (apply plan env args)]
    (is (zero? exit) (str "plan failed: " err))
    (is (= expected out))))

(defn- expect-failure [env args message]
  (let [{:keys [exit err]} (apply plan env args)]
    (is (pos? exit) (str "expected failure containing " message))
    (is (str/includes? err message) (str "expected " (pr-str message) " in " (pr-str err)))))

(defn- os-fixture! [tree]
  (doseq [[module header] {"linux_only" {:os #{:linux}}
                           "mac_only" {:os #{:macos}}
                           "arch_only" {:os #{:arch}}
                           "dep1" {}
                           "soft_dep" {}}]
    (module! tree module header))
  (doseq [[module deps] {"cond_hard" [{:to "dep1" :kind :hard :os "linux"}]
                         "mac_cond" [{:to "dep1" :kind :hard :os "macos"}]
                         "cond_soft" [{:to "soft_dep" :kind :order-only :os "linux"}]
                         "bad" [{:to "" :kind :hard :os "linux"}]}]
    (raw-module! tree module {:depends deps})))
