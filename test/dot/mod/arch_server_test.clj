(ns dot.mod.arch-server-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [dot.module :as module]
            [dot.os :as os]
            [dot.step :as step]
            [dot.systemd :as systemd]
            [dot.ui :as ui]))

(deftest installs-server-scripts-and-user-units
  (fs/with-temp-dir [root {}]
    (let [vars {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch"}
          repo (str (fs/real-path "."))
          module-dir (fs/path repo "arch/server")
          {:keys [install requires]} (module/load-module module-dir)
          {:keys [dirs] :as ctx} (assoc (os/platform vars)
                                        :repo repo :host "derby" :module "arch/server" :module-dir module-dir
                                        :env vars)
          actions (filter #(re-find #"^Install (network|healthguard) submodule" (:desc %)) (install ctx))]
      (is (some #{"deno"} (str/split (:desc (first (requires ctx))) #" ")))
      (with-redefs [ui/ask-yn (constantly true) systemd/user-bus? (constantly false)]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx actions))))))
      (doseq [[dir script unit] [["network" "cloudflare-ddns.ts=cloudflare-ddns" "cloudflare-ddns"]
                                 ["healthguard" "healthguard" "healthguard"]]]
        (let [[from to] (str/split script #"=" 2)
              command (fs/path (:bin dirs) (or to from))]
          (is (fs/executable? command))
          (is (= (fs/real-path (fs/path module-dir dir from)) (fs/real-path command))))
        (when unit
          (is (str/includes? (slurp (str (fs/path (:units dirs) (str unit ".service"))))
                             (str "ExecStart=%h/.local/bin/" (last (str/split script #"=")) "\n")))
          (is (fs/regular-file? (fs/path (:units dirs) (str unit ".timer"))))))
      (fs/delete-tree (:bin dirs))
      (fs/delete-tree (:units dirs))
      (fs/create-dirs (:bin dirs))
      (fs/create-dirs (:units dirs))
      (with-redefs [ui/ask-yn (constantly false) systemd/user-bus? (constantly false)]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx actions))))))
      (is (empty? (fs/list-dir (:bin dirs))))
      (is (empty? (fs/list-dir (:units dirs)))))))

(deftest backup-module-links-scripts-and-user-units
  (fs/with-temp-dir [root {}]
    (let [vars {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch"}
          repo (str (fs/real-path "."))
          module-dir (fs/path repo "extra/backup")
          {:keys [install]} (module/load-module module-dir)
          {:keys [dirs] :as ctx} (assoc (os/platform vars)
                                        :repo repo :host "derby" :module "extra/backup" :module-dir module-dir
                                        :env vars)]
      (with-redefs [systemd/user-bus? (constantly false)]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx (install ctx)))))))
      (doseq [script ["backup.sh" "btrfs-snapshot.sh" "maintenance-scan.sh"]]
        (is (fs/executable? (fs/path (:bin dirs) script))))
      (is (= #{"backup.service" "backup.timer"} (set (map (comp str fs/file-name) (fs/list-dir (:units dirs)))))))))

(deftest tailscale-auth-key-stays-out-of-argv
  (fs/with-temp-dir [root {}]
    (let [vars {"HOME" (str root) "DOT_OS" "linux" "DOT_DISTRO" "arch" "TAILSCALE_AUTHKEY" "tskey-secret"}
          repo (str (fs/real-path "."))
          module-dir (fs/path repo "arch/server")
          ctx (assoc (os/platform vars)
                     :repo repo :host "derby" :module "arch/server" :module-dir module-dir :env vars)
          steps (filter #(str/starts-with? (:desc %) "Sync or authenticate Tailscale")
                        ((:install (module/load-module module-dir)) ctx))
          seen (atom nil)]
      (with-redefs [proc/process (fn [{:keys [cmd]}]
                                   (if-let [arg (first (filter #(str/starts-with? % "--auth-key=") cmd))]
                                     (let [file (subs arg (count "--auth-key=file:"))]
                                       (reset! seen {:cmd (vec cmd) :file file :key (slurp file)
                                                     :perms (fs/posix->str (fs/posix-file-permissions file))})
                                       (delay {:exit 0 :out "" :err ""}))
                                     (delay {:exit (if (some #{"status"} cmd) 1 0) :out "" :err ""})))]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx steps))))))
      (is (= ["tskey-secret" "rw-------"] ((juxt :key :perms) @seen)))
      (is (not-any? #(str/includes? % "tskey-secret") (:cmd @seen)))
      (is (not (fs/exists? (:file @seen)))))))

(deftest jellyfin-publishes-on-loopback-only
  (is (= ["127.0.0.1:8096:8096"]
         (mapv second (re-seq #"(?m)^PublishPort=(.*)$"
                              (slurp "arch/server/services/samples/jellyfin/jellyfin.container"))))))
