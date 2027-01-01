(ns ai.agents.privileged-request
  "Request one reviewed privileged script."
  (:require [ai.agents.proc :as proc]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare stdout-line err-line exit-with usage platform use-pkexec?
         strip-trailing-newlines only-whitespace? run-inherit)

(defn -main [& argv]
  (let [env (into {} (System/getenv))
        argv (vec argv)
        first-arg (first argv)
        plat (platform env)]
    (cond
      (= first-arg "check")
      (let [code
            (cond
              (str/starts-with? plat "darwin")
              (do
                (when (proc/which-in env "osascript")
                  (stdout-line "macOS: native administrator dialog available"))
                0)
              (str/starts-with? plat "linux")
              (if (use-pkexec? env)
                (do (stdout-line "Linux: Polkit dialog available") 0)
                (do (stdout-line "Linux: no Polkit dialog available") 1))
              :else
              (do (stdout-line (str "unsupported platform: " plat)) 1))]
        (exit-with code))

      (= first-arg "run")
      (do
        (when (not= (count argv) 2) (usage))
        (let [reason (second argv)
              body (strip-trailing-newlines (slurp *in*))]
          (when (only-whitespace? body)
            (err-line "privileged-request: empty script")
            (System/exit 2))
          (let [tmpdir (or (value/present (get env "TMPDIR")) "/tmp")
                tmp (str (fs/create-temp-file {:dir tmpdir :prefix "privileged-request."}))
                code
                (try
                  (fs/set-posix-file-permissions tmp "rwx------")
                  (spit tmp (str body "\n") :encoding "UTF-8")
                  (binding [*out* *err*]
                    (print (str "Privileged request: " reason "\n--- script ---\n" body "\n--- end script ---\n"))
                    (flush))
                  (cond
                    (str/starts-with? plat "darwin")
                    (run-inherit ["osascript"
                                  "-e" "on run argv"
                                  "-e" "do shell script \"/bin/bash \" & quoted form of item 1 of argv with administrator privileges"
                                  "-e" "end run"
                                  tmp])
                    (str/starts-with? plat "linux")
                    (if (use-pkexec? env)
                      (run-inherit ["pkexec" "/bin/bash" tmp])
                      (do
                        (err-line "privileged-request: Polkit dialog unavailable (headless or no display)")
                        1))
                    :else
                    (do
                      (err-line (str "privileged-request: unsupported platform '" plat "'"))
                      1))
                  (finally
                    (fs/delete-if-exists tmp)))]
            (exit-with code))))

      :else
      (usage))))

(defn- stdout-line [s]
  (println s)
  (flush))

(defn- err-line [s]
  (binding [*out* *err*] (println s) (flush)))

(defn- exit-with [code]
  (flush)
  (System/exit code))

(defn- usage []
  (binding [*out* *err*]
    (println "Request one reviewed privileged script. Agents never receive reusable sudo.")
    (println "  privileged-request check")
    (println "  privileged-request run \"why this needs root\" < script.sh")
    (flush))
  (System/exit 2))

(defn- default-ostype []
  (let [os (str/lower-case (or (System/getProperty "os.name") ""))]
    (cond
      (str/includes? os "mac") "darwin"
      (str/includes? os "linux") "linux-gnu"
      :else "")))

(defn- platform [env]
  (if (contains? env "OSTYPE")
    (get env "OSTYPE")
    (default-ostype)))

(defn- has-no-new-privs? []
  (try
    (let [text (slurp "/proc/self/status" :encoding "UTF-8")]
      (boolean (some #(re-matches #"NoNewPrivs:\s*1" %) (str/split-lines text))))
    (catch Exception _ false)))

(defn- use-pkexec? [env]
  (and (some? (proc/which-in env "pkexec"))
       (not (has-no-new-privs?))
       (not (value/present (get env "SSH_TTY")))
       (not (value/present (get env "SSH_CONNECTION")))
       (or (value/present (get env "DISPLAY"))
           (value/present (get env "WAYLAND_DISPLAY")))))

(defn- strip-trailing-newlines [^String s]
  (str/replace s #"\n+$" ""))

(defn- only-whitespace? [^String s]
  (empty? (str/replace s #"[ \t\n\r\v\f]" "")))

(defn- run-inherit [argv]
  (try
    (:exit (proc/run-process {:cmd argv :inherit true} nil))
    (catch Exception e
      (err-line (str "privileged-request: " (.getMessage e)))
      1)))
