;; Fails when a package a module declares, or an address it downloads from, no longer exists.
;; Runs in CI on Arch and macOS, each checking its own package names: bb test/check_sources.clj
(ns check-sources
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.compat :as compat]
            [dot.module :as module]
            [dot.os :as os]))

(defn- found? [& cmd]
  (zero? (:exit @(proc/process {:cmd (vec cmd) :out :discard :err :discard}))))

(defn- url-exists? [url]
  (found? "curl" "-fsSL" "--retry" "3" "--max-time" "60" "-r" "0-0" "-o" "/dev/null" url))

(defn- package-exists? [macos? package]
  (let [[_ kind name] (re-matches #"(?:(aur|cask):)?(.*)" package)]
    (cond
      macos? (let [[owner tap formula] (str/split name #"/")
                   flag (if (= kind "cask") "--cask" "--formula")]
               ;; brew only reads a third-party item once it is trusted; a full-name install does that itself.
               (when formula
                 (found? "brew" "tap" (str owner "/" tap))
                 (found? "brew" "trust" flag name))
               (found? "brew" "info" flag name))
      ;; The AUR answers 200 for any name, so look for a result in the reply.
      (= kind "aur") (str/includes? (:out (proc/sh "curl" "-fsSL" "--retry" "3" "-G" "https://aur.archlinux.org/rpc/v5/info"
                                                   "--data-urlencode" (str "arg[]=" name)))
                                    "\"resultcount\":1")
      ;; -Sp also resolves groups and virtual packages.
      :else (found? "pacman" "-Sp" name))))

(defn- steps
  "Every step of every module that supports this OS."
  [{:keys [repo] :as env}]
  (concat (compat/compat-ensure-deps env)
          (for [file (sort (map str (fs/glob repo "**/module.clj")))
                :when (not (re-find #"^(src|test)/" (str (fs/relativize repo file))))
                :let [dir (str (fs/parent file))
                      {:keys [requires install] constraints :os} (module/load-module dir)
                      ctx (assoc env :module (str (fs/relativize repo dir)) :module-dir dir)]
                :when (or (empty? constraints) (apply os/is-os env constraints))
                step (concat (requires ctx) (install ctx))]
            (assoc step :ctx ctx))))

(defn- urls
  "Addresses written in the modules, plus those in plain commands. Ones completed at run time are skipped."
  [{:keys [repo]} steps]
  (let [files (cons (fs/path repo "src/dot/compat.clj") (fs/glob repo "**/module.clj"))
        written (mapcat #(re-seq #"https://[^\s\"')]+" (slurp (str %))) files)
        commands (for [{:keys [cmd ctx]} steps
                       :when cmd
                       arg (if (fn? cmd) (cmd ctx) cmd)
                       :when (str/starts-with? arg "https://")]
                   arg)]
    (->> (concat written commands)
         (remove #(or (re-find #"[/-]$" %) (str/includes? % "127.0.0.1")))
         distinct
         sort)))

(let [vars (into {} (System/getenv))
      env (assoc (os/platform vars) :env vars :repo (str (fs/cwd)) :host "ci")
      macos? (os/is-os env "macos")
      all (steps env)
      packages (sort (distinct (mapcat :pkgs all)))
      addresses (urls env all)
      missing (concat (remove #(package-exists? macos? %) packages)
                      (remove url-exists? addresses))]
  (println "Checked" (count packages) "packages and" (count addresses) "addresses.")
  (doseq [source missing]
    (println "Missing:" source))
  (when (or (empty? packages) (seq missing))
    (System/exit 1)))
