(ns dot.os
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]))

(declare probe)

(defn normalize-os [os]
  (if (= "macos" os) "darwin" os))

(defn is-os [{:keys [os distro]} & names]
  (boolean
   (some #(case %
            ("macos" "darwin") (= os "darwin")
            "linux" (= os "linux")
            (= distro %))
         names)))

(defn env
  "Look up k in the ctx :env map when present, else in the process environment."
  [{:keys [env]} k]
  (if env (env k) (System/getenv k)))

(defn distro [os override]
  (or (not-empty override)
      (case os
        "darwin" "macos"
        "linux" (when (fs/regular-file? "/etc/os-release")
                  ;; ID is a shell-compatible, optionally quoted identifier, not code.
                  (when-let [[_ id] (re-find #"(?m)^ID=(.*)$" (slurp "/etc/os-release"))]
                    (str/replace id #"^(['\"])(.*)\1$" "$2")))
        nil)
      ""))

(defn arch []
  (probe ["uname" "-m"]))

(defn dirs [vars]
  (let [home (or (not-empty (get vars "HOME")) (System/getProperty "user.home" ""))
        state-home (or (not-empty (get vars "XDG_STATE_HOME")) (str home "/.local/state"))]
    {:home home
     :bin (or (not-empty (get vars "XDG_BIN_HOME")) (str home "/.local/bin"))
     :config (or (not-empty (get vars "XDG_CONFIG_HOME")) (str home "/.config"))
     :cache (or (not-empty (get vars "XDG_CACHE_HOME")) (str home "/.cache"))
     :data (or (not-empty (get vars "XDG_DATA_HOME")) (str home "/.local/share"))
     :units (str home "/.config/systemd/user")
     :state-home state-home
     :state (str state-home "/dotfiles")}))

(defn platform [vars]
  (let [os (normalize-os (or (not-empty (vars "DOT_OS"))
                             (some-> (probe ["uname" "-s"]) str/lower-case)))
        dirs (dirs vars)]
    {:os os :distro (distro os (vars "DOT_DISTRO")) :dirs dirs
     :state-dir (:state dirs)
     :state-file (or (not-empty (vars "STATE_FILE")) (str (:state dirs) "/state.txt"))}))

(defn host
  "Resolve DOT_HOST, persisted host, macOS LocalHostName, then hostname -s (uname on failure)."
  ([env override] (host env override probe))
  ([{:keys [state-dir] :as env} override command]
   (let [file (fs/file state-dir "host")
         raw (or (not-empty override)
                 (when (fs/regular-file? file)
                   (not-empty (first (str/split (slurp file) #"\n" 2))))
                 (when (is-os env "macos")
                   (not-empty (command ["scutil" "--get" "LocalHostName"])))
                 (command ["hostname" "-s"])
                 (command ["uname" "-n"]))]
     (some-> raw (str/split #"\." 2) first
             (str/replace #"\s" "") str/lower-case not-empty))))

(defn- probe [argv]
  (when (fs/which (first argv))
    (let [{:keys [exit out]} @(proc/process {:cmd argv :out :string :err :discard})]
      (when (zero? exit) (str/trim-newline out)))))
