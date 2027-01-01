(ns ai.agents.gate-io
  "Shared pending-request files and PERM_REQUEST messages for the permission gate."
  (:require [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io IOException]
           [java.nio.file NoSuchFileException]))

(declare request-summary decision-path unlink-ignore)

(defn pending-requests
  "Read pending request maps in dir: *.req.json without a matching decision,
  sorted by path. Missing directories, malformed JSON and empty objects are skipped."
  [dir]
  (let [req-dir (fs/path (str dir))
        paths (if (fs/directory? req-dir)
                (sort-by str (fs/glob req-dir "*.req.json"))
                [])]
    (vec
     (keep (fn [path]
             (when-not (fs/exists? (decision-path path))
               (let [request (state/read-json (str path) nil)]
                 (when (and (map? request) (seq request))
                   request))))
           paths))))

(defn write-decision!
  "Atomically write a decision for request id into dir. Returns the path."
  [dir id decision reason]
  (state/write-json! (state/join-path dir (str id ".decision.json"))
                     (state/omap "decision" decision "reason" reason)))

(defn log-decision!
  "Journal the decision on a sandboxed child's request; the others journal their own."
  [env {:strs [sandboxed worker client tool tag at]} decision reason]
  (when (and sandboxed (state/gate-history-path env))
    (let [now (quot (System/currentTimeMillis) 1000)
          default (if (= "allow" decision) "Approved by orchestrator" "Denied by orchestrator")]
      (state/append-jsonl! (state/gate-history-path env)
                           {"event" "gate" "name" worker "client" client "tool" tool "tag" tag
                            "decision" decision "reason" (or (value/present reason) default)
                            "wait_s" (if (integer? at) (max 0 (- now at)) 0) "at" now}))))

(defn drop-request-files!
  "Delete a request and its decision file, ignoring missing files.
  Takes the requests dir and id, or a map {:request path :decision path}."
  ([{:keys [request decision]}]
   (unlink-ignore request)
   (unlink-ignore decision))
  ([dir id]
   (drop-request-files! {:request (state/join-path dir (str id ".req.json"))
                         :decision (state/join-path dir (str id ".decision.json"))})))

(defn perm-request-message
  "Message asking a parent terminal to decide a pending permission request.
  Metadata, when present, is appended after the worker as ' (client tool)'."
  ([request] (perm-request-message request nil))
  ([request metadata]
   (let [id (state/value-text (get request "id"))
         tag (state/value-text (get request "tag"))
         worker (state/value-text (get request "worker"))
         detail (request-summary request)]
     (str "PERM_REQUEST(" id ") [" tag "] from " worker
          (when (seq metadata) (str " (" metadata ")"))
          ": " detail
          " — decide: ask --allow " id " | ask --deny " id " '<reason>'"))))

(defn- request-summary
  [request]
  (let [raw (or (value/present (get request "command"))
                (value/present (get request "path"))
                (value/present (get request "tool"))
                "")
        joined (str/join " " (re-seq #"[^\s]+" raw))]
    (text/slice-code-points joined 0 200)))

(defn- decision-path
  [request-path]
  (fs/path (fs/parent request-path)
           (str/replace (str (fs/file-name request-path)) ".req.json" ".decision.json")))

(defn- unlink-ignore
  [path]
  (let [p (fs/path (str path))]
    (try
      (when (and (fs/directory? p) (not (fs/sym-link? p)))
        (throw (IOException. (str "is a directory: " p))))
      (fs/delete-if-exists p)
      (catch NoSuchFileException _ nil))))
