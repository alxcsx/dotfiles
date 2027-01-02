;; Peer-to-peer file sync over the LAN (or Tailscale): no cloud, no relays.
;; What syncs is in folders.edn, who syncs is in devices.edn; the config root's
;; overrides/extra/syncthing/ replaces either.
(dot.module/defmodule extra.syncthing
  {:needs [dev/base]
   :after [core/zsh]
   :os #{:linux :macos}
   :packages ["syncthing"]
   :require [[babashka.http-client :as http]
             [cheshire.core :as json]
             [clojure.edn :as edn]
             [clojure.string :as str]
             [dot.pkg :as pkg]
             [dot.systemd :as systemd]
             [dot.ui :as ui]]})

(declare configure! lingering?)

(install
  [(on :linux
     (systemd/systemd-enable (ctx) {:user? true} "syncthing.service")
     (step "Keep user services running without a login"
       :interactive true
       :unless (lingering?)
       (sh-interactive "loginctl" "enable-linger")))
   (on :macos
     (step "Start syncthing at login"
       (sh (pkg/brew) "services" "start" "syncthing")))
   (step "Configure syncthing folders and devices"
     (configure! (ctx)
                 (edn/read-string (slurp (dot.module/resource "folders.edn")))
                 (edn/read-string (slurp (dot.module/resource "devices.edn")))))])

(defn- lingering? []
  (= "Linger=yes" (some-> (out "loginctl" "show-user" (System/getProperty "user.name") "-p" "Linger")
                          str/trim)))

(defn- request
  "Call the local REST API and return the parsed reply."
  [api-key method path body]
  (let [reply (http/request (cond-> {:method method
                                     :uri (str "http://127.0.0.1:8384/rest/" path)
                                     :headers {"X-API-Key" api-key "Content-Type" "application/json"}}
                              body (assoc :body (json/generate-string body))))]
    (json/parse-string (:body reply) true)))

(defn- connect
  "Wait for a freshly started daemon, then return [api-key own-device-id], or nil."
  []
  (loop [tries 20]
    (or (try
          (when-let [api-key (some-> (out "syncthing" "cli" "config" "gui" "apikey" "get")
                                     str/trim not-empty)]
            [api-key (:myID (request api-key :get "system/status" nil))])
          (catch java.io.IOException _ nil))
        (when (pos? tries)
          (Thread/sleep 500)
          (recur (dec tries))))))

(defn- peers
  "Devices this host connects to: the hub takes every client, a client only the hub."
  [{:keys [hub devices]} host]
  (for [[peer {:keys [id]}] devices
        :when (and id (not= peer host) (or (= host hub) (= peer hub)))]
    {:name peer :id id}))

(defn- configure! [ctx folders {:keys [hub devices] :as topology}]
  (if-let [[api-key own-id] (connect)]
    (let [host (:host ctx)
          linked (peers topology host)]
      (request api-key :patch "config/options"
               {:globalAnnounceEnabled false
                :relaysEnabled false
                :natEnabled false
                :localAnnounceEnabled true
                :urAccepted -1})
      (doseq [{:keys [name id]} linked]
        (request api-key :put (str "config/devices/" id)
                 {:deviceID id
                  :name name
                  ;; LAN discovery, then the host name (resolves over Tailscale MagicDNS).
                  :addresses ["dynamic" (str "tcp://" name ":22000")]}))
      (doseq [{:keys [id path ignore]} folders
              :let [dir (str (home path))]]
        (.mkdirs (java.io.File. dir))
        (request api-key :put (str "config/folders/" id)
                 (cond-> {:id id
                          :label id
                          :path dir
                          :devices (for [peer linked] {:deviceID (:id peer)})}
                   ;; The hub keeps old and deleted files for a year.
                   (= host hub) (assoc :versioning {:type "staggered" :params {:maxAge "31536000"}})))
        (request api-key :post (str "db/ignores?folder=" id) {:ignore ignore}))
      (when (not= own-id (get-in devices [host :id]))
        (ui/line! "Add to overrides/extra/syncthing/devices.edn: \"" host "\" {:id \"" own-id "\"}"))
      0)
    (do (ui/line! "Syncthing did not answer on 127.0.0.1:8384")
        1)))
