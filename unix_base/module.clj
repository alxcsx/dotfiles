(ns unix-base
  (:require [babashka.fs :as fs]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.systemd :as systemd]
            [dot.ui :as ui]))

(def ^:private stub-resolv "/run/systemd/resolve/stub-resolv.conf")

(def ^:private malli-coords
  "{:deps {metosin/malli {:mvn/version \"0.16.4\"}}}")

(defn- stub-linked? [_]
  (and (fs/exists? "/etc/resolv.conf")
       (= stub-resolv (str (fs/real-path "/etc/resolv.conf")))))

(defn- service-active? [ctx unit]
  (systemd/unit-active? ctx unit))

(defn- ssh-dir-ready? [ssh-dir]
  (and (fs/directory? ssh-dir)
       (= "rwx------" (fs/posix->str (fs/posix-file-permissions ssh-dir)))))

(defn- ssh-key-step [{:keys [dirs] :as ctx}]
  (let [ssh-dir (fs/path (:home dirs) ".ssh")
        key-file (fs/path ssh-dir "id_ed25519")]
    {:desc "Create ed25519 SSH key if requested"
     :interactive true
     :skip-if (fn [_] (boolean (seq (fs/glob ssh-dir "id_*.pub"))))
     :fn (fn [_]
           (if-not (ui/ask-yn ctx "No SSH key found in ~/.ssh. Create an ed25519 SSH key?" :y)
             0
             (let [passphrase (if-let [console (System/console)]
                                (do (binding [*out* *err*]
                                      (print "[?] SSH key passphrase (leave empty for none): ")
                                      (flush))
                                    (String. (.readPassword console)))
                                "")]
               (when-not (ssh-dir-ready? ssh-dir)
                 (fs/create-dirs ssh-dir)
                 (exec/run! ["chmod" "700" (str ssh-dir)] {:in ""}))
               (if (fs/regular-file? key-file)
                 0
                 (exec/run! ["ssh-keygen" "-q" "-t" "ed25519" "-f" (str key-file) "-N" passphrase]
                            {:in ""})))))}))

(defn- mntssh-steps [{:keys [dirs module-dir]}]
  (cons (link/ensure-dir (:bin dirs) (fs/path (:home dirs) "mnt"))
        (link/link-file (fs/path module-dir "bin" "mntssh")
                        (fs/path (:bin dirs) "mntssh"))))

(defn- caffeinate-steps [{:keys [dirs module-dir] :as ctx}]
  ;; macOS ships its own caffeinate, which ~/.local/bin would shadow.
  (when (os/is-os ctx "linux")
    (link/link-file (fs/path module-dir "bin" "caffeinate")
                    (fs/path (:bin dirs) "caffeinate"))))

(defn- prewarm-step []
  {:desc "Warm Babashka Maven cache (malli)"
   :skip-if (fn [_]
              (fs/regular-file? (fs/path (System/getProperty "user.home") ".m2" "repository"
                                         "metosin" "malli" "0.16.4" "malli-0.16.4.jar")))
   :fn (fn [_]
         (when-not (zero? (exec/run! ["bb" "-e"
                                      (str "(require '[babashka.deps :as deps]) (deps/add-deps '"
                                           malli-coords ")")]))
           (ui/line! "[WARNING] Could not download malli into the Maven cache; offline? It will be fetched on first use."))
         0)})

{:depends []
 :os []
 :requires (fn [ctx]
             (pkg/require-pkgs ctx "linux:systemd"
                               "arch:sshfs" "macos:cask:macfuse" "macos:gromgit/fuse/sshfs-mac"))
 :install (fn [ctx]
            (let [linux (when (os/is-os ctx "linux")
                          (let [linked-before? (delay (stub-linked? ctx))]
                            [(systemd/systemd-enable ctx "systemd-resolved")
                             {:desc "Point /etc/resolv.conf to systemd-resolved stub"
                              :skip-if (fn [_] @linked-before?)
                              :cmd ["sudo" "ln" "-sf" stub-resolv "/etc/resolv.conf"]}
                             {:desc "Restart tailscaled for systemd-resolved DNS"
                              :run-if (fn [ctx] (and (not @linked-before?) (service-active? ctx "tailscaled")))
                              :cmd ["sudo" "systemctl" "restart" "tailscaled"]}
                             {:desc "Restart NetworkManager for systemd-resolved DNS"
                              :run-if (fn [ctx] (and (not @linked-before?) (service-active? ctx "NetworkManager")))
                              :cmd ["sudo" "systemctl" "restart" "NetworkManager"]}]))]
              (vec (concat [(prewarm-step)] linux (mntssh-steps ctx) (caffeinate-steps ctx) [(ssh-key-step ctx)]))))}
