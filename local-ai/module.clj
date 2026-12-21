(ns dot.mod.local-ai
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.btrfs :as btrfs]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.system :as system]
            [dot.systemd :as systemd]
            [dot.ui :as ui]
            [ops.local-ai-pull :as pull]))

(declare detect-local-ai-profile configure-preset! pull-models! enable-daemon-step)

(defn- requires-steps [ctx]
  (conj (pkg/require-pkgs ctx "jq" "curl" "arch:llama.cpp" "macos:llama.cpp" "arch:deno" "macos:deno")
        (pkg/uv-tool-step "huggingface-hub")))

(defn- install-steps [{:keys [dirs module-dir] :as ctx}]
  (let [config-dir (fs/path (:config dirs) "llamacpp")
        models-dir (str (fs/path config-dir "models"))
        units-dir (fs/path (:units dirs))
        bin-dir (fs/path (:bin dirs))
        preset-dst (fs/path config-dir "models-preset.ini")
        host-preset (system/host-file ctx module-dir "preset.ini")
        profile (delay (let [detected (detect-local-ai-profile)]
                         (if (or host-preset (fs/regular-file? preset-dst))
                           detected
                           (ui/ask-input ctx "Hardware profile (gpu-16gb, gpu-8gb, cpu)" detected))))]
    (vec
     (concat
      [(link/ensure-dir models-dir bin-dir units-dir)
       (btrfs/ensure-btrfs-subvol ctx models-dir)]
      [{:desc "Configure llama.cpp preset"
        :interactive true
        :fn (fn [run-ctx]
              (let [label (if host-preset (:host ctx) @profile)
                    source (or host-preset (fs/path module-dir "profiles" (str label ".ini")))]
                (configure-preset! run-ctx preset-dst source models-dir label)))}]
      (link/link-files (fs/path module-dir "llamacpp") config-dir
                       "llama-router.sh" "llama-proxy.ts")
      [(link/remove-stale-links (str (fs/path config-dir "llama-proxy"))
                                (str (fs/path config-dir "llamacpp-daemon.service"))
                                (str (fs/path config-dir ".gitignore")))]
      (link/link-files (fs/path module-dir "bin") bin-dir "local-ai-pull")
      (when (os/is-os ctx "linux")
        (link/link-units ctx {:user? true} (fs/path module-dir "llamacpp")))
      [{:desc "Download local AI models"
        :interactive true
        :fn (fn [run-ctx] (pull-models! run-ctx @profile models-dir))}]
      (when (os/is-os ctx "linux") [(enable-daemon-step ctx)])
      (link/link-shell-module ctx "local-ai" module-dir)))))

(defn- detect-local-ai-profile []
  (let [out (system/command-output ["nvidia-smi" "--query-gpu=memory.total"
                                      "--format=csv,noheader,nounits"] identity)
        vram (if out
               (let [line (first (str/split-lines out))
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
          (when (os/is-os ctx "linux")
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

(defn- pull-models! [{:keys [dirs repo] :as ctx} profile models-dir]
  (let [host-manifest (system/host-file ctx (:module-dir ctx) "models.manifest")
        manifest (or host-manifest (fs/path (:module-dir ctx) "models.manifest"))
        args (if host-manifest ["--host" (:host ctx)] ["--profile" profile])
        label (str/join " " args)]
    (when-not (models-present? manifest (if host-manifest :host :global) profile models-dir)
      (if (ui/ask-yn ctx (str "Download models (" label ") now?") :n)
        (let [hf-home (or (not-empty (os/env ctx "HF_HOME"))
                          (str (fs/path (:data dirs) "huggingface")))]
          (:exit @(proc/process {:cmd (into [(str (fs/path (:bin dirs) "local-ai-pull"))] args)
                                 :dir repo :in "" :out :inherit :err :inherit
                                 :extra-env {"HF_HOME" hf-home}})))
        (ui/line! "To download models later: local-ai-pull " label)))))

(defn- enable-daemon-step [ctx]
  (let [{:keys [cmd] :as enable} (systemd/systemd-enable ctx {:user? true} "llamacpp-daemon.service")]
    (assoc (dissoc enable :cmd)
           :interactive true
           :fn (fn [run-ctx]
                 (when (ui/ask-yn run-ctx "Enable and start llamacpp-daemon.service now?" :n)
                   (:exit @(proc/process {:cmd cmd :out :inherit :err :inherit})))))))

{:depends [{:to "dev" :kind :hard}
           {:to "zsh" :kind :order-only}]
 :os ["linux" "macos"]
 :requires (fn [ctx] (requires-steps ctx))
 :install (fn [ctx] (install-steps ctx))}
