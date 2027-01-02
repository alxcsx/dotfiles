(dot.module/defmodule ai.local
  {:needs [dev/base]
   :after [core/zsh]
   :os #{:linux :macos}
   :packages ["jq" "curl" "arch:llama-cpp" "macos:llama.cpp" "arch:deno" "macos:deno"]
   :require [[babashka.fs :as fs]
             [babashka.process :as proc]
             [clojure.string :as str]
             [dot.btrfs :as btrfs]
             [dot.link :as link]
             [dot.os :as os]
             [dot.systemd :as systemd]
             [dot.ui :as ui]
             [ai.local.local-ai-pull :as pull]]})

(declare detect-local-ai-profile preset-steps model-download-step enable-unit-step)

(requires
  (uv "huggingface-hub"))

(install
  (let [config-dir (config "llamacpp")
        models-dir (str (config "llamacpp" "models"))
        preset-dst (config "llamacpp" "models-preset.ini")
        host-preset (host-file "preset.ini")
        detected (delay (detect-local-ai-profile))
        chosen (atom nil)
        rejected (atom false)
        profile #(or @chosen @detected)]
    [(mkdir models-dir (bin) (units))
     (btrfs/ensure-btrfs-subvol (ctx) models-dir)
     (step "Choose llama.cpp hardware profile"
       :unless (or host-preset (fs/regular-file? preset-dst))
       :ask {:id "llama-profile" :default @detected
             :question "Hardware profile (gpu-16gb, gpu-8gb, cpu)"
             :choices (pull/profiles (here "profiles"))}
       (reset! rejected true)
       (reset! chosen (pull/known-profile (here "profiles") (:answer (ctx))))
       (reset! rejected false)
       ;; A step that returns false fails.
       nil)
     (preset-steps preset-dst host-preset models-dir profile rejected)
     (link "llamacpp/llama-router.sh" "llamacpp/llama-proxy.ts" :into config-dir)
     (link "bin/local-ai-pull" :into (bin))
     (link "bin/local-ai-key" :into (bin))
     (on :linux (link "bin/gpu-mode" :into (bin)))
     (on :linux (link/link-units (ctx) {:user? true} (here "llamacpp")))
     (model-download-step profile models-dir rejected)
     (on :linux
       [(enable-unit-step "llamacpp-daemon.service" "Enable and start llamacpp-daemon.service now?")
        (enable-unit-step "gpu-mode.service" nil)])]))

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

(defn- show-diff! [dst expected label]
  (fs/with-temp-dir [tmp {}]
    (let [candidate (fs/path tmp "models-preset.ini")]
      (spit (str candidate) expected)
      (ui/line! "Installed llama.cpp preset differs from " label ":")
      (let [{:keys [exit out]} @(proc/process {:cmd ["diff" "-u" (str dst) (str candidate)]
                                               :out :string :err :inherit})]
        (when (> exit 1)
          (throw (ex-info "Could not compare llama.cpp presets." {})))
        (doseq [line (take 40 (str/split-lines out))] (ui/line! line))))))

(defn- preset-steps
  "Install the preset of this host or hardware profile, asking before replacing an edited one."
  [dst host-preset models-dir profile rejected]
  (let [label #(if host-preset (:host (ctx)) (profile))
        expected #(-> (str (or host-preset (dot.module/resource (str "profiles/" (profile) ".ini"))))
                      slurp
                      (str/replace "__MODELS_DIR__" models-dir))
        differs? #(and (not @rejected) (fs/regular-file? dst) (not= (expected) (slurp (str dst))))]
    [(step "Configure llama.cpp preset"
       :when (not @rejected)
       :unless (fs/regular-file? dst)
       (spit (str dst) (expected)))
     (step "Show llama.cpp preset differences"
       :interactive true
       :when (differs?)
       (show-diff! dst (expected) (label)))
     (step "Replace llama.cpp preset"
       :interactive true
       :when (and (not @rejected) (fs/regular-file? dst))
       :unless (not (differs?))
       :ask {:id "llama-preset" :default false
             :question (str "Replace installed preset with " (label) " (backup kept)?")}
       (fs/copy dst (str dst ".bak-" (timestamp)) {:replace-existing true})
       (spit (str dst) (expected))
       (when (os? :linux)
         (ui/line! "Restart to apply: systemctl --user restart llamacpp-daemon")))]))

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

(defn- model-download-step [profile models-dir rejected]
  (let [host-manifest (host-file "models.manifest")
        manifest (or host-manifest (dot.module/resource "models.manifest"))
        args #(if host-manifest ["--host" (:host (ctx))] ["--profile" (profile)])
        label #(str/join " " (args))]
    (step "Download local AI models"
      :interactive true
      :when (not @rejected)
      :unless (models-present? manifest (if host-manifest :host :global) (profile) models-dir)
      :ask {:id "llama-models" :default false
            :question (str "Download models (" (label) ") now?")
            :hint (str "To download models later: local-ai-pull " (label))}
      (let [hf-home (or (not-empty (os/env (ctx) "HF_HOME"))
                        (str (data "huggingface")))]
        (sh {:env {"HF_HOME" hf-home} :out :inherit}
            (bin "local-ai-pull") (args))))))

(defn- enable-unit-step
  "Enable and start a user unit, asking first when there is a question."
  [unit question]
  (let [{:keys [desc skip-if run-if cmd]} (systemd/systemd-enable (ctx) {:user? true} unit)]
    (step desc
      :when (run-if (ctx))
      :unless (skip-if (ctx))
      :interactive (some? question)
      :ask (when question
             {:id (str/replace unit #"\.service$" "") :default false :question question})
      (sh {:out :inherit} cmd))))
