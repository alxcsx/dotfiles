(dot.module/defmodule ai.local
  {:needs [dev/runtimes]
   :after [core/zsh]
   :os #{:linux :macos}
   :packages ["jq" "curl" "arch:llama.cpp" "macos:llama.cpp" "arch:deno" "macos:deno"]
   :require [[babashka.fs :as fs]
             [babashka.process :as proc]
             [clojure.string :as str]
             [dot.btrfs :as btrfs]
             [dot.link :as link]
             [dot.os :as os]
             [dot.systemd :as systemd]
             [dot.ui :as ui]
             [ai.local.local-ai-pull :as pull]]})

(declare detect-local-ai-profile configure-preset! pull-models! enable-daemon-step enable-gpu-mode-step)

(requires
  (uv "huggingface-hub"))

(install
  (let [config-dir (config "llamacpp")
        models-dir (str (config "llamacpp" "models"))
        preset-dst (config "llamacpp" "models-preset.ini")
        host-preset (host-file "preset.ini")
        profile (delay (let [detected (detect-local-ai-profile)]
                         (if (or host-preset (fs/regular-file? preset-dst))
                           detected
                           (ui/ask-input (ctx) "Hardware profile (gpu-16gb, gpu-8gb, cpu)" detected))))]
    [(mkdir models-dir (bin) (units))
     (btrfs/ensure-btrfs-subvol (ctx) models-dir)
     (step "Configure llama.cpp preset"
       :interactive true
       (let [label (if host-preset (:host (ctx)) @profile)
             source (or host-preset (here "profiles" (str label ".ini")))]
         (configure-preset! (ctx) preset-dst source models-dir label)))
     (link "llamacpp/llama-router.sh" "llamacpp/llama-proxy.ts" :into config-dir)
     (link/remove-stale-links (str (config "llamacpp" "llama-proxy"))
                              (str (config "llamacpp" "llamacpp-daemon.service"))
                              (str (config "llamacpp" ".gitignore")))
     (link "bin/local-ai-pull" :into (bin))
     (link "bin/local-ai-key" :into (bin))
     (on :linux (link "bin/gpu-mode" :into (bin)))
     (on :linux (link/link-units (ctx) {:user? true} (here "llamacpp")))
     (step "Download local AI models"
       :interactive true
       (pull-models! (ctx) @profile models-dir))
     (on :linux [(enable-daemon-step) (enable-gpu-mode-step)])]))

(defn- detect-local-ai-profile []
  (let [text (out "nvidia-smi" "--query-gpu=memory.total" "--format=csv,noheader,nounits")
        vram (if text
               (let [line (first (str/split-lines text))
                     field (first (str/split (str/trim (or line "")) #"\s+"))
                     digits (str/replace (or field "") #"[^0-9]" "")]
                 (or (parse-long digits) 0))
               0)]
    (cond
      (>= vram 14000) "gpu-16gb"
      (>= vram 7000) "gpu-8gb"
      :else "cpu")))

(defn- timestamp []
  (.format (java.time.LocalDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyyMMddHHmmss")))

(defn- configure-preset! [ctx dst source models-dir label]
  (let [expected (str/replace (slurp (str source)) "__MODELS_DIR__" models-dir)]
    (if-not (fs/regular-file? dst)
      (spit (str dst) expected)
      (when (not= expected (slurp (str dst)))
        (fs/with-temp-dir [tmp {}]
          (let [candidate (fs/path tmp "models-preset.ini")]
            (spit (str candidate) expected)
            (ui/line! "Installed llama.cpp preset differs from " label ":")
            (let [{:keys [exit out]} @(proc/process {:cmd ["diff" "-u" (str dst) (str candidate)]
                                                     :out :string :err :inherit})]
              (when (> exit 1)
                (throw (ex-info "Could not compare llama.cpp presets." {})))
              (doseq [line (take 40 (str/split-lines out))] (ui/line! line)))))
        (when (ui/ask-yn ctx (str "Replace installed preset with " label " (backup kept)?") :n)
          (fs/copy dst (str dst ".bak-" (timestamp)) {:replace-existing true})
          (spit (str dst) expected)
          (when (os? :linux)
            (ui/line! "Restart to apply: systemctl --user restart llamacpp-daemon")))))))

(defn- models-present? [manifest-file kind profile models-dir]
  (and (fs/regular-file? manifest-file)
       (let [single-profile? (and (seq profile) (not (str/includes? profile ",")))]
         (every? (fn [{:keys [alias profiles] :as entry}]
                   (or (str/blank? alias)
                       (and (= kind :global)
                            (not (and single-profile? (pull/profile-matches? profiles profile))))
                       (let [{:keys [local-file]} (pull/normalize-entry entry)]
                         (and (seq local-file) (pull/installed? models-dir local-file)))))
                 (pull/parse-manifest (slurp (str manifest-file)) kind)))))

(defn- pull-models! [ctx profile models-dir]
  (let [host-manifest (host-file "models.manifest")
        manifest (or host-manifest (here "models.manifest"))
        args (if host-manifest ["--host" (:host ctx)] ["--profile" profile])
        label (str/join " " args)]
    (when-not (models-present? manifest (if host-manifest :host :global) profile models-dir)
      (if (ui/ask-yn ctx (str "Download models (" label ") now?") :n)
        (let [hf-home (or (not-empty (os/env ctx "HF_HOME"))
                          (str (data "huggingface")))]
          (sh {:env {"HF_HOME" hf-home} :out :inherit}
              (bin "local-ai-pull") args))
        (ui/line! "To download models later: local-ai-pull " label)))))

(defn- enable-daemon-step []
  (let [{:keys [desc skip-if run-if cmd]}
        (systemd/systemd-enable (ctx) {:user? true} "llamacpp-daemon.service")]
    (step desc
      :when (run-if (ctx))
      :unless (skip-if (ctx))
      :interactive true
      (when (ui/ask-yn (ctx) "Enable and start llamacpp-daemon.service now?" :n)
        (sh {:out :inherit} cmd)))))

(defn- enable-gpu-mode-step []
  (let [{:keys [desc skip-if run-if cmd]}
        (systemd/systemd-enable (ctx) {:user? true} "gpu-mode.service")]
    (step desc
      :when (run-if (ctx))
      :unless (skip-if (ctx))
      (sh {:out :inherit} cmd))))
