(ns dot.mod.arch-server-test
  (:require [babashka.fs :as fs]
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
          module-dir (fs/path repo "arch_server")
          {:keys [install requires]} (module/load-module module-dir)
          {:keys [dirs] :as ctx} (assoc (os/platform vars)
                                        :repo repo :host "derby" :module "arch_server" :module-dir module-dir
                                        :env vars)
          actions (filter #(re-find #"^Install (backup|network|healthguard) submodule" (:desc %)) (install ctx))]
      (is (some #{"deno"} (str/split (:desc (first (requires ctx))) #" ")))
      (with-redefs [ui/ask-yn (constantly true) systemd/user-bus? (constantly false)]
        (is (zero? (:exit (binding [*err* (java.io.StringWriter.)]
                            (step/run-steps! :run ctx actions))))))
      (doseq [[dir script unit] [["backup" "backup.sh" "backup"]
                                 ["backup" "btrfs-snapshot.sh" nil]
                                 ["network" "cloudflare-ddns.ts=cloudflare-ddns" "cloudflare-ddns"]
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
