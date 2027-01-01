(ns dot.state
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def renamed
  "Module names before modules moved into group folders."
  {"ai" "ai/agents", "arch_desktop" "arch/desktop", "arch_server" "arch/server", "dev" "dev/runtimes",
   "emacs" "dev/emacs", "kitty" "extra/kitty", "local-ai" "ai/local", "macos" "macos/desktop",
   "syncthing" "extra/syncthing", "unix_base" "core/unix", "zsh" "core/zsh"})

(declare current-row row-module)

(defn read-state
  "The state file's rows, old module names read as the new ones."
  [{:keys [state-file]}]
  (if (fs/regular-file? state-file)
    (into [] (comp (remove empty?) (map current-row) (distinct)) (str/split (slurp state-file) #"\n"))
    []))

(defn row-module [row]
  (let [end (str/index-of row "|")]
    (if end (subs row 0 end) row)))

(defn- current-row [row]
  (let [module (row-module row)]
    (str (renamed module module) (subs row (count module)))))

(defn installed? [rows module]
  (let [prefix (str module "|installed")]
    (boolean (some #(str/starts-with? % prefix) rows))))

(defn write-installed! [{:keys [repo state-file] :as env} module]
  (let [parent (fs/parent (fs/absolutize state-file))
        rows (read-state env)]
    (fs/create-dirs parent)
    (let [tmp (fs/create-temp-file {:dir parent :prefix ".state-"})]
      (try
        (with-open [out (io/writer (fs/file tmp))]
          (doseq [row rows
                  :let [name (row-module row)]
                  :when (and (not= module name) (fs/directory? (str repo "/" name)))]
            (.write out (str row "\n")))
          (.write out (str module "|installed\n")))
        (fs/move tmp state-file {:replace-existing true :atomic-move true})
        (finally (fs/delete-if-exists tmp))))))

(defn remember-host! [{:keys [state-dir host]}]
  (let [file (fs/file state-dir "host")]
    (when-not (fs/exists? file)
      (fs/create-dirs state-dir)
      (spit file (str host "\n")))))

(defn- migrations-file [{:keys [state-dir]}]
  (fs/file state-dir "migrations.txt"))

(defn migrated?
  "True when the migration is recorded for this host."
  [{:keys [host] :as env} id]
  (let [file (migrations-file env)]
    (and (fs/regular-file? file)
         (boolean (some #{(str host "|" id)} (str/split-lines (slurp file)))))))

(defn record-migration! [{:keys [state-dir host] :as env} id]
  (fs/create-dirs state-dir)
  (spit (migrations-file env) (str host "|" id "\n") :append true))
