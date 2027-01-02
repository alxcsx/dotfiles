(ns dot.mod.dev-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.exec :as exec]
            [dot.module :as module]
            [dot.step :as step]
            [dot.ui :as ui]))

(declare dev-module repo dev-manifest backend-manifest gamedev-manifest devops-manifest local-ai-manifest
         make-ctx dry-run! refuse-execution find-step run-local!)

(deftest platform-specific-packages-and-steps
  (fs/with-temp-dir [root {}]
    (let [dev-linux (make-ctx root "dev/base" :os-name "linux")
          dev-mac (make-ctx root "dev/base" :os-name "darwin")
          back-linux (make-ctx root "dev/backend" :os-name "linux")
          back-mac (make-ctx root "dev/backend" :os-name "darwin")
          ai-linux (make-ctx root "ai/local" :os-name "linux")
          ai-mac (make-ctx root "ai/local" :os-name "darwin")
          dev-linux-steps ((:install dev-manifest) dev-linux)
          dev-mac-steps ((:install dev-manifest) dev-mac)
          ai-linux-steps ((:install local-ai-manifest) ai-linux)
          ai-mac-steps ((:install local-ai-manifest) ai-mac)]
      (with-redefs [fs/which (constantly nil)]
        (is (str/includes? (:desc (first ((:requires backend-manifest) back-linux))) "inotify-tools"))
        (is (not (str/includes? (:desc (first ((:requires backend-manifest) back-mac))) "inotify-tools")))
        (is (= "Install packages: jq curl llama-cpp deno"
               (:desc (first ((:requires local-ai-manifest) ai-linux)))))
        (is (= "Install packages: jq curl llama.cpp deno"
               (:desc (first ((:requires local-ai-manifest) ai-mac)))))
        (is (= "Install or update huggingface-hub (uv)"
               (:desc (last ((:requires local-ai-manifest) ai-linux))))))
      (is (some #(= "Enable podman.socket (user)" (:desc %)) dev-linux-steps))
      (is (some #(= "Create Elixir runner work directory" (:desc %)) ((:install backend-manifest) back-linux)))
      (is (nil? (find-step dev-mac-steps "Enable podman.socket (user)")))
      (is (nil? (find-step dev-linux-steps "Init Podman Machine")))
      (is (= ["mise" "exec" "podman" "--" "podman" "machine" "init"]
             (step/command (find-step dev-mac-steps "Init Podman Machine") dev-mac)))
      (is (= (str (fs/path (:config (:dirs ai-linux)) "llamacpp" "llama-router.sh"))
             (nth (:cmd (find-step ai-linux-steps "Symlink llama-router.sh")) 3)))
      (is (= (str (fs/path (:bin (:dirs ai-linux)) "local-ai-pull"))
             (nth (:cmd (find-step ai-linux-steps "Symlink local-ai-pull")) 3)))
      (is (= (str (fs/path (:units (:dirs ai-linux)) "llamacpp-daemon.service"))
             (nth (:cmd (find-step ai-linux-steps "Symlink llamacpp-daemon.service")) 3)))
      (is (nil? (find-step ai-mac-steps "Symlink llamacpp-daemon.service")))
      (is (nil? (find-step ai-mac-steps "Reload systemd user units")))
      (is (some #(= "Symlink llama-proxy.ts" (:desc %)) ai-mac-steps)))))

(deftest languages-install-before-what-builds-on-them
  (fs/with-temp-dir [root {}]
    (let [descs (mapv :desc (concat ((:install dev-manifest) (make-ctx root "dev/base"))
                                    ((:install backend-manifest) (make-ctx root "dev/backend"))))
          chain ["Install python@latest through mise" "Install erlang@29.0.4 through mise"
                 "Install elixir@latest through mise" "Link mise's current Elixir"
                 "Symlink Elixir runner path for elixir-ls"]]
      (is (= chain (filterv (set chain) descs))))))

(deftest gitconfig-move-never-overwrites
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev/base")
          home (:home (:dirs ctx))
          old (fs/file home ".gitconfig")
          target (fs/file home ".config" "git" "config")
          steps [(first (filter #(str/starts-with? (:desc %) "Move Existing Git Config") ((:install dev-manifest) ctx)))]]
      (spit old "old")
      (is (zero? (:exit (run-local! ctx steps))))
      (is (= "old" (slurp target)))
      (spit old "newer")
      (is (zero? (:exit (run-local! ctx steps))))
      (is (= ["newer" "old"] [(slurp old) (slurp target)])))))

(deftest existing-emacs-d-is-backed-up-not-deleted
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev/emacs")
          home (:home (:dirs ctx))
          module-dir (str (fs/path repo "dev/emacs"))
          manifest (module/load-module module-dir)
          steps (filter #(= "Back up existing ~/.emacs.d" (:desc %))
                        ((:install manifest) (assoc ctx :module-dir module-dir)))]
      (fs/create-dirs (fs/path home ".emacs.d"))
      (spit (str (fs/path home ".emacs.d" "init.el")) "mine")
      (is (zero? (:exit (run-local! ctx steps))))
      (is (not (fs/exists? (fs/path home ".emacs.d"))))
      (is (= ["mine"] (mapv #(slurp (fs/file % "init.el")) (fs/glob home ".emacs.d.bak-*" {:hidden true})))))))

(deftest markdown-preview-cannot-break-out-of-its-script
  (when (fs/which "emacs")
    (fs/with-temp-dir [root {}]
      (let [script (str (fs/path root "preview.el"))
            source (str (fs/path repo "dev/emacs/config/lisp/lang/docs.el"))]
        (spit script (str "(defvar my/markdown-wrapped-tables nil)\n"
                          "(defun my/markdown-unwrap-tables ())\n"
                          "(defun browse-url (url) (with-temp-buffer (insert-file-contents (substring url 7))"
                          " (princ (buffer-string))))\n"
                          "(with-temp-buffer (insert-file-contents " (pr-str source) ")\n"
                          " (search-forward \"(defun my/markdown-preview-browser\") (goto-char (match-beginning 0))\n"
                          " (eval (read (current-buffer))))\n"
                          "(with-temp-buffer (insert \"</script><img src=x onerror=alert(1)>\") (my/markdown-preview-browser))\n"))
        (let [{:keys [exit out err]} @(proc/process {:cmd ["emacs" "-Q" "--batch" "-l" script]
                                                     :extra-env {"TMPDIR" (str root)} :out :string :err :string})]
          (is (zero? exit) err)
          (is (str/includes? out "const raw = \"\\u003c/script>\\u003cimg src=x onerror=alert(1)>\";"))
          (is (str/includes? out "DOMPurify.sanitize(marked.parse(raw))")))))))

(deftest dry-runs-stay-read-only
  (fs/with-temp-dir [root {}]
    (let [unexpected (fn [& _] (throw (ex-info "Prompted outside runtime" {})))]
      (with-redefs [fs/which (constantly nil)
                    ui/ask-input unexpected
                    ui/ask-yn unexpected]
        (doseq [[module manifest os-name] [["dev/base" dev-manifest "linux"]
                                           ["dev/base" dev-manifest "darwin"]
                                           ["dev/backend" backend-manifest "linux"]
                                           ["dev/backend" backend-manifest "darwin"]
                                           ["dev/gamedev" gamedev-manifest "linux"]
                                           ["dev/devops" devops-manifest "darwin"]
                                           ["ai/local" local-ai-manifest "linux"]
                                           ["ai/local" local-ai-manifest "darwin"]]]
          (let [ctx (make-ctx root module :os-name os-name)
                steps ((:install manifest) ctx)]
            (is (zero? (:exit (dry-run! ctx steps))) (str module " on " os-name))
            (is (not (fs/exists? (fs/path (:config (:dirs ctx)) "elixir_ls"))))
            (is (not (fs/exists? (fs/path (:config (:dirs ctx)) "llamacpp" "models-preset.ini"))))))))))

(deftest elixir-link-resolves-at-runtime
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "dev/backend")
          dest (fs/path (:home (:dirs ctx)) ".local/share/mise/current-elixir")
          target (fs/path root "elixir version ")
          result (atom nil)
          probes (atom [])
          steps [(find-step ((:install backend-manifest) ctx) "Link mise's current Elixir")]]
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

(deftest local-ai-preset-and-model-prompts-run-in-order
  (doseq [[vram expected] [[nil "cpu"] ["6999 MiB\n" "cpu"] ["7000 MiB\n" "gpu-8gb"]
                           ["13999 MiB\n" "gpu-8gb"] ["14000 MiB\n" "gpu-16gb"]]]
    (fs/with-temp-dir [root {}]
      (let [ctx (make-ctx root "ai/local")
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
                selected [(first steps) (find-step steps "Choose llama.cpp hardware profile")
                          (find-step steps "Configure llama.cpp preset")
                          (find-step steps "Download local AI models")]]
            (is (zero? (:exit (dry-run! ctx selected))))
            (is (empty? @prompts))
            (is (not (fs/exists? preset)))
            (fs/create-dirs (fs/path config "models"))
            (let [{:keys [exit err]} (run-local! ctx (subvec selected 1))]
              (is (zero? exit) err)
              (is (= [expected "Download models (--profile gpu-8gb) now?"] @prompts))
              (is (str/includes? err "To download models later: local-ai-pull --profile gpu-8gb"))
              (let [template (slurp (str (fs/path repo "ai/local" "profiles" "gpu-8gb.ini")))]
                (is (= (str/replace template "__MODELS_DIR__" (str (fs/path config "models"))) (slurp preset)))))))))))

(deftest local-ai-displays-diff-and-backs-up-confirmed-preset
  (fs/with-temp-dir [root {}]
    (let [ctx (make-ctx root "ai/local" :host "janga")
          config (fs/create-dirs (fs/path root "config" "llamacpp"))
          preset (fs/file config "models-preset.ini")
          original "custom-preset=true\n"
          accept? (atom false)
          steps (filterv #(#{"Show llama.cpp preset differences" "Replace llama.cpp preset"} (:desc %))
                         ((:install local-ai-manifest) ctx))]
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
    (let [ctx (make-ctx root "ai/local" :host "janga")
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
    (let [ctx (make-ctx root "dev/gamedev" :os-name "linux")
          step (find-step ((:install gamedev-manifest) ctx)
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
    (let [ctx (make-ctx root "dev/base" :os-name "linux" :distro "arch")]
      (with-redefs [fs/which (fn [cmd] (when (= cmd "pacman") "/usr/bin/pacman"))
                    proc/process (fn [{:keys [cmd]}]
                                   (delay (if (= cmd ["pacman" "-Qq" "mise"])
                                            {:exit 0 :out "mise\n"}
                                            {:exit 1})))]
        (let [steps ((:requires dev-manifest) ctx)]
          (is (not-any? #(= "Install or update mise" (:desc %)) steps)))))))

(def ^:private repo (str (fs/canonicalize ".")))

(defn- dev-module [module]
  (module/load-module (str (fs/path repo "dev" module))))

(def ^:private dev-manifest (dev-module "base"))
(def ^:private backend-manifest (dev-module "backend"))
(def ^:private gamedev-manifest (dev-module "gamedev"))
(def ^:private devops-manifest (dev-module "devops"))

(def ^:private local-ai-manifest
  (module/load-module (str (fs/path repo "ai/local"))))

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

(defn- dry-run! [ctx steps]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (with-redefs-fn {#'step/execute! refuse-execution}
      #(binding [*out* out *err* err]
         (step/run-steps! :dry-run ctx steps)))))

(defn- refuse-execution
  "Stands in for step/execute!, so a broken dry run fails here instead of changing this machine."
  [_ {:keys [desc]}]
  (throw (ex-info (str "Dry run executed: " desc) {})))

(defn- find-step [steps desc]
  (first (filter #(= desc (:desc %)) steps)))

(defn- run-local! [ctx steps]
  (let [err (java.io.StringWriter.)]
    (binding [*err* err]
      (assoc (step/run-steps! :run (assoc ctx :dry-run false) steps) :err (str err)))))
