(ns ai.local.gpu-mode
  "Gives the GPU back to the person: stops the local AI while a game or a render runs, starts it again after."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]))

(declare busy-app processes state-dir pin reconcile! watch! status)

(def units
  {:idle []
   :gaming ["llamacpp-daemon.service"]
   ;; halt also stops the runner, which ends the agent jobs it is running
   :halt ["llamacpp-daemon.service" "alexshub-runner.service"]})

(def usage
  "usage: gpu-mode [status|gaming|halt|auto|watch]
  gaming  free the GPU until `auto` (stops the local AI)
  halt    gaming, and stop the alexshub runner and its jobs
  auto    follow running games and renders (the default)
  watch   the loop gpu-mode.service runs")

(defn -main [& [command]]
  (case (or command "status")
    "status" (status)
    ("gaming" "halt") (do (spit (str (fs/path (state-dir) "pin")) command) (reconcile! (busy-app (processes))) 0)
    "auto" (do (fs/delete-if-exists (fs/path (state-dir) "pin")) (reconcile! (busy-app (processes))) 0)
    "watch" (watch!)
    (do (println usage) 2)))

(def default-apps #{"blender" "Unity"})

(defn busy-app
  "Names what is using the GPU among the argument vectors of the running processes, or nil."
  ([procs] (busy-app procs (if-let [apps (System/getenv "GPU_MODE_APPS")] (set (str/split apps #",")) default-apps)))
  ([procs apps]
   (some (fn [[exe & args]]
           (let [app (str (fs/file-name (or exe "")))
                 [_ id install] (drop-while #(not= "SteamLaunch" %) args)]
             (cond
               (contains? apps app) app
               (and (= "reaper" app) id (not= "Install=1" install)) (str "Steam " id))))
         procs)))

(defn mode
  "A pinned mode wins over what is running."
  [pinned app]
  (cond pinned (keyword pinned) app :gaming :else :idle))

(defn- processes []
  (for [dir (fs/list-dir "/proc")
        :when (re-matches #"\d+" (str (fs/file-name dir)))
        :let [line (try (slurp (str (fs/path dir "cmdline"))) (catch java.io.IOException _ ""))]
        :when (seq line)]
    (str/split line #"\u0000")))

(defn- state-dir []
  (let [dir (fs/path (or (System/getenv "XDG_RUNTIME_DIR") "/tmp") "gpu-mode")]
    (fs/create-dirs dir)
    dir))

(defn- pin []
  (let [file (fs/path (state-dir) "pin")]
    (when (fs/exists? file) (str/trim (slurp (str file))))))

(defn- systemctl [& args]
  (:exit @(proc/process (into ["systemctl" "--user"] args) {:out :string :err :string})))

(defn- reconcile!
  "Stops what the mode needs down and starts again only what an earlier call stopped."
  [app]
  (let [down (set (units (mode (pin) app)))
        marker #(fs/path (state-dir) (str "stopped-" %))]
    (doseq [unit (units :halt)]
      (cond
        (and (down unit) (zero? (systemctl "is-active" "--quiet" unit)))
        (do (spit (str (marker unit)) "")
            (systemctl "stop" unit)
            (println "stopped" unit (str "(" (or (pin) app) ")")))
        (and (not (down unit)) (fs/exists? (marker unit)))
        (when (zero? (systemctl "start" unit))
          (fs/delete (marker unit))
          (println "started" unit))))
    (flush)))

(def poll-ms 3000)
(def cooldown-ms 30000)

(defn- watch!
  "Keeps the last app for a while after it exits, so a game restarting does not reload the model in between."
  []
  (loop [seen nil]
    (let [now (System/currentTimeMillis)
          app (busy-app (processes))
          seen (if app [app now] seen)
          [recent at] seen]
      (reconcile! (when (and at (< (- now at) cooldown-ms)) recent))
      (Thread/sleep poll-ms)
      (recur seen))))

(defn- status []
  (let [app (busy-app (processes))]
    (println "mode:" (name (mode (pin) app)) (if (pin) "(pinned)" "(auto)"))
    (println "busy:" (or app "nothing"))
    (doseq [unit (units :halt)]
      (println (str unit ":") (if (zero? (systemctl "is-active" "--quiet" unit)) "running" "stopped")))
    0))
