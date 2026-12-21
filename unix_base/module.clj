(ns unix-base
  (:require [babashka.fs :as fs]
            [dot.exec :as exec]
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
 :requires (fn [ctx] (pkg/require-pkgs ctx "linux:systemd"))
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
              (into [(prewarm-step)] linux)))}
