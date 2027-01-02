(ns dot.doctor
  "Read-only health report for this host: dangling links, stopped units and pending manual steps."
  (:refer-clojure :exclude [run!])
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.os :as os]
            [dot.system :as system]
            [dot.systemd :as systemd]))

(declare module-problems link-problems unit-problems scan-roots dangling-links entries target inside-repo?)

(defn run!
  "Print the problems of the resolved modules. Returns 1 when there is one, else 0."
  [env {:keys [modules definitions]}]
  (let [units (atom [])
        pending (binding [systemd/*declared* units]
                  (into [] (mapcat #(module-problems env % (definitions %))) modules))
        problems (concat (link-problems env) (unit-problems env (distinct @units)) pending)]
    (if (seq problems)
      (do (doseq [problem problems] (println "[!]" problem))
          1)
      (do (println "[OK] No problems found.")
          0))))

(defn- module-problems
  "Build the module's steps, which collects its units, and return its pending manual steps."
  [env module {:keys [module-dir requires install checks]}]
  (let [ctx (assoc env :module module :module-dir module-dir)]
    (try
      (requires ctx)
      (install ctx)
      (vec (for [{:keys [desc ok]} (checks ctx)
                 :when (not ok)]
             (str module ": pending: " desc)))
      (catch Exception e
        [(str module ": cannot check: " (ex-message e))]))))

(defn- unit-problems
  "Without a user bus every user unit looks stopped, so that is reported once instead."
  [env units]
  (let [no-bus? (and (some :user? units) (not (systemd/user-bus? env)))]
    (cond->> (for [{:keys [unit user?] :as opts} units
                   :when (not (and user? no-bus?))
                   :let [missing (remove nil? [(when-not (systemd/unit-enabled? env opts unit) "enabled")
                                               (when-not (systemd/unit-active? env opts unit) "active")])]
                   :when (seq missing)]
               (str "unit " unit (when user? " (user)") " is not " (str/join " or " missing)))
      no-bus? (cons "cannot check user units: no user session bus"))))

(defn- link-problems [env]
  (let [roots (distinct (mapcat (fn [root] [(str (fs/absolutize root)) (str (fs/real-path root))])
                                (system/roots env)))]
    (for [link (distinct (mapcat (fn [[dir depth]] (dangling-links dir depth)) (scan-roots env)))
          :when (inside-repo? roots (target link))]
      (str "dangling link " link " -> " (fs/read-link link)))))

(defn- scan-roots
  "The directories dot links into, each with how many levels to look at."
  [{:keys [dirs] :as env}]
  (let [zdot (or (not-empty (os/env env "ZDOTDIR")) (str (fs/path (:config dirs) "zsh")))]
    [[(:home dirs) 1]
     [(:config dirs) 5]
     [(:bin dirs) 1]
     [(:units dirs) 2]
     [(str (fs/path zdot "conf.d")) 2]]))

(defn- dangling-links
  "Dangling links at most `depth` levels into dir. Linked directories are not entered."
  [dir depth]
  (mapcat (fn [path]
            (cond
              (fs/sym-link? path) (when-not (fs/exists? path) [(str path)])
              (and (< 1 depth) (fs/directory? path)) (dangling-links path (dec depth))))
          (entries dir)))

(defn- entries [dir]
  (try
    (if (fs/directory? dir) (sort-by str (fs/list-dir dir)) [])
    ;; Other programs own some folders under these roots; skip the unreadable ones.
    (catch java.io.IOException _ [])))

(defn- target [link]
  (let [to (fs/read-link link)]
    (fs/normalize (if (fs/absolute? to) to (fs/path (fs/parent link) to)))))

(defn- inside-repo? [roots path]
  (boolean (some #(fs/starts-with? path %) roots)))
