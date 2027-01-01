(ns ai.agents.project
  "What a person can pick up in one project: pending handoffs and runnable commands."
  (:require [ai.agents.handoff :as handoff]
            [ai.agents.models :as models]
            [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [edamame.core :as edamame])
  (:import (java.util.regex Pattern)))

(declare pending-handoffs commands just-commands bb-commands package-commands script-commands
         command line-of read-file just-path needs-args?)

(defn snapshot
  "Handoffs and commands for the project containing cwd. Nothing in the project is executed."
  [env cwd]
  (let [root (handoff/project-root cwd)]
    (state/omap
     "root" root
     "name" (str (fs/file-name root))
     "handoffs" (pending-handoffs cwd root)
     "commands" (commands env root)
     "agents" (try (models/available) (catch Exception _ [])))))

(defn pending-handoffs [cwd root]
  (->> (handoff/notes cwd root)
       (filter #(= "pending" (:status %)))
       (map (fn [note]
              (state/omap
               "path" (:path note)
               "title" (handoff/note-title note)
               "at" (quot (fs/file-time->millis (fs/last-modified-time (:path note))) 1000))))
       (sort-by #(- (get % "at")))
       vec))

(defn commands [env root]
  (vec (mapcat (fn [source]
                 ;; One broken manifest must not hide the other sources.
                 (try (vec (source env root)) (catch Exception _ [])))
               [just-commands bb-commands package-commands script-commands])))

(defn just-recipes [dump file text]
  (for [recipe (sort-by #(get % "name") (vals (get dump "recipes")))
        :when (not (get recipe "private"))
        :let [recipe-name (get recipe "name")]]
    (command "just" recipe-name (get recipe "doc") ["just" recipe-name]
             (boolean (some needs-args? (get recipe "parameters")))
             file (line-of text (str "(?m)^@?" (Pattern/quote recipe-name) "(?=[ \\t:])(?![ \\t]*:=)")))))

(defn- just-commands [env root]
  (when-let [file (some #(when (fs/exists? (fs/path root %)) %) ["justfile" "Justfile" ".justfile"])]
    (when-let [just (just-path env)]
      (let [result (proc/run-capture {:cmd [just "--dump" "--dump-format" "json"] :dir root :env env} 5000)]
        (when (zero? (:exit result))
          (just-recipes (state/parse-json (:out result) {})
                        (str (fs/path root file))
                        (read-file root file)))))))

(defn- bb-commands [_env root]
  (when-let [text (read-file root "bb.edn")]
    (for [[task spec] (sort-by (comp str key) (:tasks (edamame/parse-string text {:all true})))
          :when (and (symbol? task)
                     (not (str/starts-with? (str task) "-"))
                     (not (and (map? spec) (:private spec))))]
      (command "bb" (str task) (when (map? spec) (:doc spec)) ["bb" "run" (str task)] false
               (str (fs/path root "bb.edn")) (:row (meta task))))))

(defn- package-commands [_env root]
  (when-let [text (read-file root "package.json")]
    (let [runner (or (some (fn [[lock runner]] (when (fs/exists? (fs/path root lock)) runner))
                           [["pnpm-lock.yaml" "pnpm"] ["yarn.lock" "yarn"] ["bun.lock" "bun"] ["bun.lockb" "bun"]])
                     "npm")]
      (for [[script body] (get (state/parse-json text {}) "scripts")]
        (command runner script body [runner "run" script] false
                 (str (fs/path root "package.json"))
                 (line-of text (str "(?s)\"scripts\"\\s*:.*?" (Pattern/quote (str \" script \")) "\\s*:")))))))

(defn- script-commands [_env root]
  (for [dir ["." "bin"]
        :let [folder (fs/path root dir)]
        :when (fs/directory? folder)
        file (sort-by str (fs/list-dir folder))
        :when (and (fs/regular-file? file)
                   (fs/executable? file)
                   (not (fs/hidden? file)))
        :let [path (str "./" (fs/relativize root (fs/normalize file)))]]
    ;; A script's arguments are unknown, so always offer to type them.
    (command "script" path nil [path] true (str (fs/normalize file)) nil)))

(defn- command [source label about argv args? file line]
  (state/omap
   "id" (str source ":" label)
   "source" source
   "name" label
   "about" (or (value/present about) "")
   "argv" argv
   "args" args?
   "file" file
   "line" line))

(defn- line-of
  "The line where pattern's match ends, or nil. Imported recipes are not in the main file."
  [text pattern]
  (let [matcher (re-matcher (re-pattern pattern) (or text ""))]
    (when (.find matcher)
      (inc (count (filter #{\newline} (subs text 0 (.end matcher))))))))

(defn- needs-args? [parameter]
  (and (nil? (get parameter "default"))
       (not= "star" (get parameter "kind"))))

(defn- read-file [root file]
  (let [path (fs/path root file)]
    (when (fs/regular-file? path)
      (slurp (str path)))))

(defn- just-path
  "The desktop app's PATH has no mise tools, and `mise exec` may resolve or install a whole toolchain."
  [env]
  (or (proc/which-in env "just")
      (let [data (or (value/present (get env "MISE_DATA_DIR"))
                     (str (fs/path (get env "HOME" "") ".local" "share" "mise")))]
        (some #(proc/which-in env (str (fs/path data %)))
              ["installs/just/latest/just" "shims/just"]))))
