(ns dot.mod.dev-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.exec :as exec]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]
            [dot.step :as step]
            [dot.ui :as ui]))

(declare repo dev-manifest local-ai-manifest make-ctx cli dry-run! descs index-of index-matching find-step run-local!)

(deftest manifests-load-without-side-effects
  (doseq [[label manifest] [["dev" dev-manifest] ["local-ai" local-ai-manifest]]]
    (testing label
      (is (map? manifest))
      (is (vector? (:depends manifest)))
      (is (vector? (:os manifest)))
      (is (fn? (:requires manifest)))
      (is (fn? (:install manifest)))))
  (is (= [{:to "zsh" :kind :order-only}] (:depends dev-manifest)))
  (is (= [{:to "dev" :kind :hard} {:to "zsh" :kind :order-only}]
         (:depends local-ai-manifest)))
  (is (= ["linux" "macos"] (:os dev-manifest)))
  (is (= ["linux" "macos"] (:os local-ai-manifest))))

(deftest plan-includes-modules-and-dependencies
  (fs/with-temp-dir [root {}]
    (let [vars {"HOME" (str (fs/path root "home"))
                "XDG_STATE_HOME" (str (fs/path root "state"))
                "DOT_OS" "linux"
                "DOT_DISTRO" "arch"}
          env (assoc (os/platform vars) :repo repo :host "janga")]
      (let [{:keys [exit out err]} (cli env "--plan" "install" "dev")]
        (is (zero? exit) err)
        (is (= "dev\n" out)))
      (let [{:keys [exit out err]} (cli env "--plan" "install" "local-ai")]
        (is (zero? exit) err)
        (is (= "dev\nlocal-ai\n" out)))
      (is (not (fs/exists? (:state-dir env)))))))

(deftest requires-steps-declare-packages
  (fs/with-temp-dir [root {}]
    (with-redefs [fs/which (constantly nil)]
      (let [linux-ctx (make-ctx root "dev" :os-name "linux" :distro "arch")
            mac-ctx (make-ctx root "dev" :os-name "darwin" :distro "macos")
            linux-steps ((:requires dev-manifest) linux-ctx)
            mac-steps ((:requires dev-manifest) mac-ctx)]
        (is (str/includes? (:desc (first linux-steps)) "inotify-tools"))
        (is (not (str/includes? (:desc (first mac-steps)) "inotify-tools")))
        (is (= (str "Install packages: git podman podman-compose direnv fd ripgrep openssl pkgconf xh "
                    "bash-language-server wxwidgets libffi unixodbc inotify-tools")
               (:desc (last linux-steps))))
        (is (zero? (:exit (dry-run! linux-ctx linux-steps))))
        (is (zero? (:exit (dry-run! mac-ctx mac-steps)))))
      (let [linux-ctx (make-ctx root "local-ai" :os-name "linux" :distro "arch")
            mac-ctx (make-ctx root "local-ai" :os-name "darwin" :distro "macos")
            linux-steps ((:requires local-ai-manifest) linux-ctx)
            mac-steps ((:requires local-ai-manifest) mac-ctx)]
        (is (= "Install packages: jq curl llama.cpp deno" (:desc (first linux-steps))))
        (is (= "Install packages: jq curl llama.cpp deno" (:desc (first mac-steps))))
        (is (= "Install or update huggingface-hub (uv)" (:desc (last linux-steps))))
        (is (zero? (:exit (dry-run! linux-ctx linux-steps))))
        (is (zero? (:exit (dry-run! mac-ctx mac-steps))))))))

(deftest dev-dry-run-linux-steps
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev" :os-name "linux" :host "testhost")
          steps ((:install dev-manifest) ctx)
          ds (descs steps)]
      (doseq [desc ["Set default Git name"
                    "Set global Git email"
                    "Move Existing Git Config to"
                    "Install python@latest through mise"
                    "Install dotnet@11 through mise"
                    "Install or update csharp-ls via dotnet tool"
                    "Install or update OmniSharp language server"
                    "Install or update fsautocomplete via dotnet tool"
                    "Install erlang@29.0.4 through mise"
                    "Install elixir-ls@latest through mise"
                    "Link mise's current Elixir"
                    "Create Elixir runner work directory"
                    "Symlink Elixir runner path for elixir-ls"
                    "Install shfmt@latest through mise"
                    "Enable podman.socket (user)"
                    "Shell module 'dev' (env)"
                    "Shell module 'dev' (rc)"]]
        (is (some #(str/includes? % desc) ds) (str "missing step " desc)))
      (is (< (index-of steps "Install python@latest through mise")
             (index-of steps "Install erlang@29.0.4 through mise")
             (index-of steps "Install elixir@latest through mise")
             (index-of steps "Install elixir-ls@latest through mise")
             (index-of steps "Link mise's current Elixir")
             (index-of steps "Create Elixir runner work directory")
             (index-of steps "Symlink Elixir runner path for elixir-ls")
             (index-of steps "Install rust@latest through mise")
             (index-of steps "Enable podman.socket (user)")
             (index-of steps "Shell module 'dev' (env)")))
      (is (= ["npm" "install" "-g" "typescript-language-server" "typescript"]
             (step/command (find-step steps "Install typescript-language-server (npm)") ctx)))
      (is (= ["sudo" "mkdir" "-p" "/home/runner/work/elixir"]
             (step/command (find-step steps "Create Elixir runner work directory") ctx)))
      (is (= ["sudo" "ln" "-sfn"
              (str (fs/path (:home (:dirs ctx)) ".local/share/mise/current-elixir"))
              "/home/runner/work/elixir/elixir"]
             (step/command (find-step steps "Symlink Elixir runner path for elixir-ls") ctx)))
      (is (= ["systemctl" "--user" "enable" "--now" "podman.socket"]
             (:cmd (find-step steps "Enable podman.socket (user)"))))
      (is (nil? (find-step steps "Init Podman Machine")))
      (with-redefs [fs/which (constantly nil)]
        (is (zero? (:exit (dry-run! ctx steps)))))
      (is (not (fs/exists? (fs/path (:config (:dirs ctx)) "elixir_ls")))))))

(deftest dev-dry-run-macos-steps
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev" :os-name "darwin" :host "testhost")
          steps ((:install dev-manifest) ctx)]
      (is (= ["mise" "exec" "podman" "--" "podman" "machine" "init"]
             (step/command (find-step steps "Init Podman Machine") ctx)))
      (is (nil? (find-step steps "Create Elixir runner work directory")))
      (is (nil? (find-step steps "Enable podman.socket (user)")))
      (with-redefs [fs/which (constantly nil)]
        (is (zero? (:exit (dry-run! ctx steps))))))))

(deftest local-ai-dry-run-linux-and-macos
  (fs/with-temp-dir [root {}]
    (let [linux-ctx (make-ctx root "local-ai" :os-name "linux" :host "janga")
          mac-ctx (make-ctx root "local-ai" :os-name "darwin" :host "janga")
          unexpected (fn [& _] (throw (ex-info "Prompted outside runtime" {})))]
      (with-redefs [fs/which (constantly nil)
                    ui/ask-input unexpected
                    ui/ask-yn unexpected]
        (let [steps ((:install local-ai-manifest) linux-ctx)
              ds (descs steps)]
          (doseq [desc ["Create directories:"
                        "Ensure btrfs subvolume"
                        "Configure llama.cpp preset"
                        "Symlink llama-router.sh"
                        "Symlink llama-proxy.ts"
                        "Remove stale links"
                        "Symlink local-ai-pull"
                        "Symlink llamacpp-daemon.service"
                        "Reload systemd user units"
                        "Shell module 'local-ai' (env)"]]
            (is (some #(str/includes? % desc) ds) (str "missing step " desc)))
          (is (< (index-matching steps #(str/starts-with? % "Create directories:"))
                 (index-matching steps #(str/starts-with? % "Ensure btrfs subvolume"))
                 (index-of steps "Configure llama.cpp preset")
                 (index-of steps "Symlink llama-router.sh")
                 (index-of steps "Symlink llama-proxy.ts")
                 (index-of steps "Symlink llamacpp-daemon.service")
                 (index-of steps "Shell module 'local-ai' (env)")))
          (is (= ["mkdir" "-p"
                  (str (fs/path (:config (:dirs linux-ctx)) "llamacpp" "models"))
                  (:bin (:dirs linux-ctx))
                  (:units (:dirs linux-ctx))]
                 (:cmd (first steps))))
          (is (= (str (fs/path (:config (:dirs linux-ctx)) "llamacpp" "llama-router.sh"))
                 (nth (:cmd (find-step steps "Symlink llama-router.sh")) 3)))
          (is (= (str (fs/path (:bin (:dirs linux-ctx)) "local-ai-pull"))
                 (nth (:cmd (find-step steps "Symlink local-ai-pull")) 3)))
          (is (= (str (fs/path (:units (:dirs linux-ctx)) "llamacpp-daemon.service"))
                 (nth (:cmd (find-step steps "Symlink llamacpp-daemon.service")) 3)))
          (is (zero? (:exit (dry-run! linux-ctx steps))))
          (is (not (fs/exists? (fs/path (:config (:dirs linux-ctx)) "llamacpp" "models-preset.ini")))))
        (let [steps ((:install local-ai-manifest) mac-ctx)]
          (is (some #(= "Symlink llama-router.sh" (:desc %)) steps))
          (is (some #(= "Symlink llama-proxy.ts" (:desc %)) steps))
          (is (nil? (find-step steps "Symlink llamacpp-daemon.service")))
          (is (nil? (find-step steps "Reload systemd user units")))
          (is (zero? (:exit (dry-run! mac-ctx steps)))))))))

(deftest elixir-link-resolves-at-runtime
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev")
          dest (fs/path (:home (:dirs ctx)) ".local/share/mise/current-elixir")
          target (fs/path root "elixir version ")
          result (atom nil)
          probes (atom [])
          steps [(find-step ((:install dev-manifest) ctx) "Link mise's current Elixir")]]
      (with-redefs [exec/probe (fn [cmd out]
                                 (swap! probes conj [cmd out])
                                 @result)]
        (is (zero? (:exit (dry-run! ctx steps))))
        (is (empty? @probes))
        (doseq [response [nil {:exit 1 :out (str target "\n")} {:exit 0 :out "\n"} {:exit 0 :out (str target "\n")}]]
          (reset! result response)
          (is (zero? (:exit (run-local! ctx steps))))
          (is (not (fs/exists? (fs/parent dest)))))
        (fs/create-dirs target)
        (is (zero? (:exit (run-local! ctx steps))))
        (is (= target (fs/read-link dest)))
        (fs/delete dest)
        (fs/create-sym-link dest (fs/path root "missing-version"))
        (is (zero? (:exit (run-local! ctx steps))))
        (is (= target (fs/read-link dest)))
        (let [upgrade (fs/create-dirs (fs/path root "upgraded-elixir"))]
          (reset! result {:exit 0 :out (str upgrade "\n")})
          (is (zero? (:exit (run-local! ctx steps))))
          (is (= upgrade (fs/read-link dest)))
          (fs/delete dest)
          (let [relative (fs/relativize (fs/parent dest) upgrade)]
            (fs/create-sym-link dest relative)
            (is (zero? (:exit (run-local! ctx steps))))
            (is (= relative (fs/read-link dest)))))
        (is (= #{[["mise" "where" "elixir"] :string]} (set @probes)))))))

(deftest retires-only-the-installer-owned-elixir-hook
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev")
          dest (fs/path (:config (:dirs ctx)) "elixir_ls" "setup.sh")
          old-source (fs/path (:module-dir ctx) "elixir_ls" "setup.sh")
          other-source (fs/path root "other-setup.sh")
          steps [(find-step ((:install dev-manifest) ctx) (str "Remove link " dest))]]
      (fs/create-dirs (fs/parent dest))
      (fs/create-sym-link dest old-source)
      (is (zero? (:exit (dry-run! ctx steps))))
      (is (= old-source (fs/read-link dest)))
      (is (zero? (:exit (run-local! ctx steps))))
      (is (not (fs/sym-link? dest)))
      (fs/create-sym-link dest other-source)
      (is (zero? (:exit (run-local! ctx steps))))
      (is (= other-source (fs/read-link dest)))
      (fs/delete dest)
      (spit (str dest) "user script")
      (is (zero? (:exit (run-local! ctx steps))))
      (is (= "user script" (slurp (str dest)))))))

(deftest local-ai-preset-and-model-prompts-run-in-order
  (doseq [[vram expected] [[nil "cpu"] ["6999 MiB\n" "cpu"] ["7000 MiB\n" "gpu-8gb"]
                           ["13999 MiB\n" "gpu-8gb"] ["14000 MiB\n" "gpu-16gb"]]]
    (fs/with-temp-dir [root {}]
      (let [ctx (make-ctx root "local-ai")
            config (fs/path root "config" "llamacpp")
            preset (fs/file config "models-preset.ini")
            prompts (atom [])]
        (with-redefs [fs/which (fn [cmd] (when (and vram (= cmd "nvidia-smi")) cmd))
                      proc/process (fn [{:keys [cmd]}]
                                     (is (= "nvidia-smi" (first cmd)))
                                     (delay {:exit 0 :out vram}))
                      ui/ask-input (fn [_ _ default]
                                     (is (fs/directory? (fs/path config "models")))
                                     (swap! prompts conj default)
                                     "gpu-8gb")
                      ui/ask-yn (fn [_ prompt _]
                                  (is (fs/regular-file? preset))
                                  (swap! prompts conj prompt)
                                  false)]
          (let [steps ((:install local-ai-manifest) ctx)
                selected [(first steps) (find-step steps "Configure llama.cpp preset")
                          (find-step steps "Download local AI models")]]
            (is (zero? (:exit (dry-run! ctx selected))))
            (is (empty? @prompts))
            (is (not (fs/exists? preset)))
            (fs/create-dirs (fs/path config "models"))
            (let [{:keys [exit err]} (run-local! ctx (subvec selected 1))]
              (is (zero? exit) err)
              (is (= [expected "Download models (--profile gpu-8gb) now?"] @prompts))
              (is (str/includes? err "To download models later: local-ai-pull --profile gpu-8gb"))
              (let [template (slurp (str (fs/path repo "local-ai" "profiles" "gpu-8gb.ini")))]
                (is (= (str/replace template "__MODELS_DIR__" (str (fs/path config "models"))) (slurp preset)))))))))))

(deftest local-ai-displays-diff-and-backs-up-confirmed-preset
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "local-ai" :host "janga")
          config (fs/create-dirs (fs/path root "config" "llamacpp"))
          preset (fs/file config "models-preset.ini")
          original "custom-preset=true\n"
          accept? (atom false)
          steps [(find-step ((:install local-ai-manifest) ctx) "Configure llama.cpp preset")]]
      (spit preset original)
      (with-redefs [ui/ask-yn (fn [_ prompt _]
                                (is (str/includes? prompt "with janga"))
                                @accept?)]
        (let [{:keys [exit err]} (run-local! ctx steps)]
          (is (zero? exit) err)
          (is (str/includes? err "-custom-preset=true"))
          (is (not (str/includes? err "Restart to apply")))
          (is (= original (slurp preset))))
        (reset! accept? true)
        (let [{:keys [exit err]} (run-local! ctx steps)
              backups (fs/glob config "models-preset.ini.bak-*")]
          (is (zero? exit) err)
          (is (str/includes? err "Restart to apply: systemctl --user restart llamacpp-daemon"))
          (is (= [original] (mapv #(slurp (str %)) backups)))
          (is (not= original (slurp preset))))))))

(deftest local-ai-enables-daemon-only-after-confirmation
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "local-ai" :host "janga")
          calls (atom [])
          accept? (atom false)]
      (with-redefs [fs/which (fn [cmd] (when (= cmd "systemctl") cmd))
                    proc/process (fn [{:keys [cmd]}]
                                   (swap! calls conj cmd)
                                   (delay {:exit (if (some #{"is-enabled" "is-active"} cmd) 1 0)}))
                    ui/ask-yn (fn [_ prompt _]
                                (is (str/includes? prompt "Enable and start"))
                                @accept?)]
        (let [steps [(find-step ((:install local-ai-manifest) ctx) "Enable llamacpp-daemon.service (user)")]
              enable ["systemctl" "--user" "enable" "--now" "llamacpp-daemon.service"]]
          (is (empty? @calls))
          (is (zero? (:exit (run-local! ctx steps))))
          (is (not-any? #{enable} @calls))
          (reset! accept? true)
          (is (zero? (:exit (run-local! ctx steps))))
          (is (= enable (peek @calls))))))))

(deftest omnisharp-downloads-to-temp-file
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev" :os-name "linux")
          step (find-step ((:install dev-manifest) ctx)
                          "Install or update OmniSharp language server")
          payload (byte-array (map unchecked-byte [0x1f 0x8b 0x08 0x00 0xff 0xfe 0x80 0x00 0x9c]))
          tmp-file (atom nil)
          tar-bytes (atom nil)]
      (is (some? step))
      (let [exit (with-redefs [proc/process
                               (fn [{:keys [cmd out]}]
                                 (cond
                                   (= "curl" (first cmd))
                                   (do (is (not= :string out) "curl must not decode binary to string")
                                       (is (some? out))
                                       (reset! tmp-file (fs/file out))
                                       (with-open [o (java.io.FileOutputStream. @tmp-file)]
                                         (.write o payload))
                                       (delay {:exit 0}))

                                   (= "tar" (first cmd))
                                   (let [dest-dir (nth cmd 4)
                                         tpath (nth cmd 2)]
                                     (reset! tar-bytes
                                             (java.nio.file.Files/readAllBytes
                                              (.toPath (fs/file tpath))))
                                     (fs/create-dirs dest-dir)
                                     (with-open [o (java.io.FileOutputStream.
                                                    (fs/file (fs/path dest-dir "OmniSharp")))]
                                       (.write o (byte-array [1 2 3])))
                                     (delay {:exit 0}))

                                   :else (delay {:exit 1})))]
                   ((:fn step) ctx))]
        (is (= 0 exit))
        (is (= (seq payload) (seq @tar-bytes)))
        (is (fs/sym-link? (fs/path (:bin (:dirs ctx)) "omnisharp")))
        (is (fs/sym-link? (fs/path (:bin (:dirs ctx)) "OmniSharp")))
        (is (some? @tmp-file))
        (is (not (fs/exists? @tmp-file)))))))

(deftest requires-skips-mise-when-pacman-managed
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev" :os-name "linux" :distro "arch")]
      (with-redefs [fs/which (fn [cmd] (when (= cmd "pacman") "/usr/bin/pacman"))
                    proc/process (fn [{:keys [cmd]}]
                                   (delay (if (= cmd ["pacman" "-Qq" "mise"])
                                            {:exit 0 :out "mise\n"}
                                            {:exit 1})))]
        (let [steps ((:requires dev-manifest) ctx)]
          (is (not-any? #(= "Install or update mise" (:desc %)) steps)))))))

(def ^:private repo (str (fs/canonicalize ".")))

(def ^:private dev-manifest
  (module/load-module (str (fs/path repo "dev"))))

(def ^:private local-ai-manifest
  (module/load-module (str (fs/path repo "local-ai"))))

(defn- test-dirs [root]
  {:home (str (fs/path root "home"))
   :bin (str (fs/path root "bin"))
   :config (str (fs/path root "config"))
   :cache (str (fs/path root "cache"))
   :data (str (fs/path root "data"))
   :units (str (fs/path root "units"))
   :state-home (str (fs/path root "state"))
   :state (str (fs/path root "state" "dotfiles"))})

(defn- make-ctx [root module & {:keys [os-name host distro]}]
  (let [dirs (test-dirs root)]
    (doseq [dir [(:home dirs) (:bin dirs) (:config dirs) (:data dirs)
                 (:units dirs) (:state-home dirs)]]
      (fs/create-dirs dir))
    {:module module
     :module-dir (str (fs/path repo module))
     :repo repo
     :host (or host "testhost")
     :os (or os-name "linux")
     :distro (or distro (if (= (or os-name "linux") "darwin") "macos" "arch"))
     :arch "x86_64"
     :state-dir (:state dirs)
     :state-file (str (fs/path (:state dirs) "state.txt"))
     :dry-run true
     :verbose false
     :halt? true
     :dirs dirs
     :env {}}))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))

(defn- dry-run! [ctx steps]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (binding [*out* out *err* err]
      (step/run-steps! :dry-run ctx steps))))

(defn- descs [steps]
  (mapv :desc steps))

(defn- index-of [steps desc]
  (first (keep-indexed (fn [i s] (when (= desc (:desc s)) i)) steps)))

(defn- index-matching [steps pred]
  (first (keep-indexed (fn [i s] (when (pred (:desc s)) i)) steps)))

(defn- find-step [steps desc]
  (first (filter #(= desc (:desc %)) steps)))

(defn- run-local! [ctx steps]
  (let [err (java.io.StringWriter.)]
    (binding [*err* err]
      (assoc (step/run-steps! :run (assoc ctx :dry-run false) steps) :err (str err)))))
