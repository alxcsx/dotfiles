(ns dot.state
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dot.system :as system])
  (:import (java.security MessageDigest)))

(def renamed
  "Module names before modules moved into group folders."
  {"ai" "ai/agents", "arch_desktop" "arch/desktop", "arch_server" "arch/server", "dev" "dev/base",
   "emacs" "dev/emacs", "kitty" "extra/kitty", "local-ai" "ai/local", "macos" "macos/desktop",
   "syncthing" "extra/syncthing", "unix_base" "core/unix", "zsh" "core/zsh"})

(declare current-row row-module module-hash content-hash)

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

(defn changed?
  "True when the module's files differ from the hash recorded at install. Rows without a hash never do."
  [env rows module]
  (let [recorded (some #(let [[name _ digest] (str/split % #"\|")]
                          (when (= name module) digest))
                       rows)]
    (boolean (and recorded (not= recorded (module-hash env module))))))

(defn write-installed!
  "Record the module's row. Other rows stay, even for modules this checkout does not have."
  [{:keys [state-file] :as env} module]
  (let [parent (fs/parent (fs/absolutize state-file))
        rows (read-state env)]
    (fs/create-dirs parent)
    (let [tmp (fs/create-temp-file {:dir parent :prefix ".state-"})]
      (try
        (with-open [out (io/writer (fs/file tmp))]
          (doseq [row rows
                  :let [name (row-module row)]
                  :when (not= module name)]
            (.write out (str row "\n")))
          (.write out (str module "|installed|" (module-hash env module) "\n")))
        (fs/move tmp state-file {:replace-existing true :atomic-move true})
        (finally (fs/delete-if-exists tmp))))))

(defn remember-host! [{:keys [state-dir host]}]
  (let [file (fs/file state-dir "host")]
    (when-not (fs/exists? file)
      (fs/create-dirs state-dir)
      (spit file (str host "\n")))))

(defn- module-hash
  "The hash of the module folder and of what the config root adds to it on this host."
  [env module]
  (content-hash (fs/file (system/root env :module-root) module)
                (system/config-dirs env module)
                (system/root env :config-root)))

(defn- content-hash
  "SHA-256 over the relative path, size and bytes of every file in dir, then in the extra folders,
  whose paths are taken from config."
  [dir extra config]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (doseq [[base folder] (cons [dir dir] (map (fn [folder] [config folder]) extra))
            file (sort-by str (fs/glob folder "**" {:hidden true}))
            :when (fs/regular-file? file)]
      (let [content (fs/read-all-bytes file)]
        (.update digest (.getBytes (str (fs/relativize base file) "\u0000" (count content) "\u0000") "UTF-8"))
        (.update digest content)))
    (format "%064x" (BigInteger. 1 (.digest digest)))))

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
