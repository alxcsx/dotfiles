(dot.module/defmodule core.unix
  {:needs [dev/base] ; the bin scripts run on bb
   :packages ["linux:systemd"
              "arch:sshfs" "macos:cask:macfuse" "macos:gromgit/fuse/sshfs-mac"]
   :require [[babashka.fs :as fs]
             [clojure.edn :as edn]
             [dot.systemd :as systemd]
             [dot.ui :as ui]]})

(declare prewarm-step ssh-key-step stub-linked?)

(def ^:private stub-resolv "/run/systemd/resolve/stub-resolv.conf")

(install
  (prewarm-step)
  (let [linked-before? (delay (stub-linked? (ctx)))]
    (on :linux
      (systemd/systemd-enable (ctx) "systemd-resolved")
      (step "Point /etc/resolv.conf to systemd-resolved stub"
        :unless @linked-before?
        (sh "sudo" "ln" "-sf" stub-resolv "/etc/resolv.conf"))
      (step "Restart tailscaled for systemd-resolved DNS"
        :when (and (not @linked-before?) (systemd/unit-active? (ctx) "tailscaled"))
        (sh "sudo" "systemctl" "restart" "tailscaled"))
      (step "Restart NetworkManager for systemd-resolved DNS"
        :when (and (not @linked-before?) (systemd/unit-active? (ctx) "NetworkManager"))
        (sh "sudo" "systemctl" "restart" "NetworkManager"))))
  (mkdir (bin) (home "mnt"))
  (link "bin/mntssh" :into (bin))
  (on :linux
    (link "bin/caffeinate" :into (bin)))
  (ssh-key-step))

(defn- stub-linked? [_]
  (and (fs/exists? "/etc/resolv.conf")
       (= stub-resolv (str (fs/real-path "/etc/resolv.conf")))))

(defn- prewarm-step []
  (let [bb-edn (str (fs/path (:repo (ctx)) "bb.edn"))
        deps (delay (:deps (edn/read-string (slurp bb-edn))))]
    (step "Warm Babashka Maven cache (malli)"
      :unless (let [version (get-in @deps ['metosin/malli :mvn/version])]
                (fs/regular-file?
                 (fs/path (System/getProperty "user.home") ".m2" "repository" "metosin" "malli"
                          version (str "malli-" version ".jar"))))
      (when-not (zero? (sh {:out :discard}
                           "bb" "-e"
                           (str "(require '[babashka.deps :as deps]) (deps/add-deps '" (pr-str {:deps @deps}) ")")))
        (ui/line! "[WARNING] Could not download malli into the Maven cache; offline? It will be fetched on first use."))
      0)))

(defn- ssh-key-step []
  (let [ssh-dir (home ".ssh")
        key-file (home ".ssh" "id_ed25519")]
    (step "Create ed25519 SSH key if requested"
      :interactive true
      :unless (seq (fs/glob ssh-dir "id_*.pub"))
      (if-not (ui/ask-yn (ctx) "No SSH key found in ~/.ssh. Create an ed25519 SSH key?" :y)
        0
        (let [passphrase (if-let [console (System/console)]
                           (do (binding [*out* *err*]
                                 (print "[?] SSH key passphrase (leave empty for none): ")
                                 (flush))
                               (String. (.readPassword console)))
                           "")]
          (when-not (and (fs/directory? ssh-dir)
                         (= "rwx------" (fs/posix->str (fs/posix-file-permissions ssh-dir))))
            (fs/create-dirs ssh-dir)
            (sh "chmod" "700" (str ssh-dir)))
          (if (fs/regular-file? key-file)
            0
            (sh "ssh-keygen" "-q" "-t" "ed25519" "-f" (str key-file) "-N" passphrase)))))))
