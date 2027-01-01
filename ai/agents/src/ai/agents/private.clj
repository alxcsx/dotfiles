(ns ai.agents.private
  "Local-only mode: whether it holds, and where a local-only child's words are kept.
  The mode belongs to the orchestrator's terminal (toggle file or ASK_LOCAL_ONLY=1); a
  child started under it carries it in its label and environment."
  (:require [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare safe-name)

(def env-var "ASK_LOCAL_ONLY")
(def label "local_only")

(defn env-on? [env]
  (= "1" (get env env-var)))

(defn toggle-path [env terminal]
  (state/join-path (state/agents-dir env) "local-only" (safe-name terminal)))

(defn on?
  "True when the mode holds for the caller in `terminal`."
  [env terminal]
  (boolean (or (env-on? env)
               (and (value/present terminal) (fs/exists? (toggle-path env terminal))))))

(defn child?
  "True for a local-only child, by its terminal labels or its own environment."
  [env labels]
  (or (env-on? env) (= "1" (get labels label))))

(defn dir
  "Held reports. Hidden from sandboxed children and denied to Claude's Read tool."
  [env]
  (state/join-path (state/agents-dir env) "private"))

(defn report-path [env child]
  (state/join-path (dir env) (str (safe-name child) ".txt")))

(defn ensure-dir! [env]
  (let [path (dir env)]
    (fs/create-dirs path)
    (fs/set-posix-file-permissions path "rwx------")
    path))

(defn save!
  "Keep `text` for `ask --open <child>`, readable by the user only. Returns the path."
  [env child text]
  (ensure-dir! env)
  (let [path (report-path env child)
        tmp (str (fs/create-temp-file {:dir (dir env) :prefix ".tmp-"}))]
    (try
      (fs/set-posix-file-permissions tmp "rw-------")
      (spit tmp text)
      (fs/move tmp path {:replace-existing true :atomic-move true})
      path
      (finally
        (fs/delete-if-exists tmp)))))

(defn counts
  "The pass counts of an acceptance result; its command strings are task text."
  [acceptance]
  (when acceptance
    (not-empty (into (state/omap) (filter (comp integer? val)) (select-keys acceptance ["passed" "total"])))))

(defn held-message
  "All the parent is told about a report: fixed words and numbers."
  [child text acceptance]
  (let [{:strs [passed total]} (counts acceptance)]
    (str "the report is held (" (count (str/split-lines text)) " lines, " (count text) " chars"
         (when (and passed total) (str ", checks " passed "/" total))
         "). Run `ask --open " child "` in your own terminal.")))

(defn printable
  "`text` without the control characters that could drive a terminal."
  [text]
  (str/replace text #"[\p{Cc}\p{Cf}&&[^\n\t]]" ""))

(defn- safe-name [s]
  (str/replace (str s) #"[^A-Za-z0-9._-]+" "_"))
