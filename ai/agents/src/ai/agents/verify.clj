(ns ai.agents.verify
  "Acceptance command execution, scope snapshots and verification."
  (:require [ai.agents.scope :as scope]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered])
  (:import [java.io OutputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files NoSuchFileException OpenOption]
           [java.security DigestInputStream MessageDigest]
           [java.util HexFormat]))

(declare snapshot-digest sibling-edit?)

(defn scope-snapshot
  "Fingerprint out-of-scope changes in the index and worktree."
  [ctx root base allowed]
  (let [root (state/resolve-path* root)
        base (state/resolve-path* base)
        done (spec/run-bytes ctx ["git" "-C" root "status" "--porcelain=v2" "-z" "-uall" "--no-renames"])]
    (when (zero? (:exit done))
      (try
        (reduce
         (fn [snapshot record]
           (if-let [fields (case (first record) \1 9 \u 11 \? 2 nil)]
             (let [parts (str/split record #" " fields)
                   name (peek parts)
                   path (fs/path root name)]
               (if (or (str/starts-with? name ".agents/")
                       (scope/in-spec-scope (str path) allowed root base))
                 snapshot
                 (assoc snapshot name (snapshot-digest path (pop parts)))))
             snapshot))
         (ordered/ordered-map)
         (str/split (String. ^bytes (:out done) StandardCharsets/UTF_8) #"\x00"))
        (catch Exception _ nil)))))

(defn scope-note
  "Which files changed since the child started that its spec did not allow."
  [ctx]
  (let [env (:env ctx)
        root (get env "ASK_WORKSPACE")
        baseline (get env "ASK_BASELINE")]
    (if (or (not (value/present root)) (nil? baseline))
      ""
      (let [before (state/parse-json! baseline)
            base (or (value/present (get env "ASK_BASE")) root)
            allowed (vec (text/split-lines-or-empty (or (get env "ASK_SPEC_FILES") "")))
            after (when (some? before) (scope-snapshot ctx root base allowed))]
        (if (nil? after)
          "SCOPE unavailable: could not snapshot worktree\n"
          (let [before-map (if (map? before) before {})
                after-map (if (map? after) after {})
                changed (sort (filter (fn [p] (not= (get before-map p) (get after-map p)))
                                      (into (set (keys before-map)) (keys after-map))))
                outside (str/join ", " (map (fn [p] (if (text/printable-text? p) p (text/value-repr p))) changed))]
            (if (seq changed)
              (str "SCOPE: outside files[]: " (text/slice-code-points outside 0 1000) "\n")
              "SCOPE ok\n")))))))

(defn without-sibling-edits
  "Drop files that runs sharing the worktree account for from a report's SCOPE line.
  Runs outside the sandbox, where the shared history is readable."
  [ctx name report]
  (if-let [[line listed] (re-find #"(?m)^SCOPE: outside files\[\]: (.*)$" report)]
    (let [events (state/read-journal (state/history-path (:env ctx)))
          files (str/split listed #", ")
          {siblings true own false} (group-by #(sibling-edit? events name %) files)]
      (if (seq siblings)
        (str/replace-first
         report line
         (str/re-quote-replacement
          (str (if (seq own) (str "SCOPE: outside files[]: " (str/join ", " own)) "SCOPE ok")
               "\nSIBLING edits ignored: " (count siblings))))
        report))
    report))

(defn run-accept
  "Run commands under one shared deadline. Return the summary fields and structured :acceptance results."
  ([ctx commands] (run-accept ctx commands {}))
  ([ctx commands {:keys [cwd timeout verbose]}]
   (let [commands (vec commands)
         deadline (when (some? timeout) (+ (spec/mono-now ctx) (double timeout)))
         cwd* (when cwd (spec/resolve-dir ctx cwd))
         results (atom [])
         passed (atom 0)
         failed (atom [])
         skipped (atom [])
         timed-out (atom [])
         execution-errors (atom [])]
     (doseq [[index command] (map-indexed vector commands)]
       (let [left (when deadline (- deadline (spec/mono-now ctx)))]
         (if (and (some? left) (<= (double left) 0.0))
           (do
             (swap! skipped conj command)
             (swap! results conj (state/omap "index" (inc index) "status" "skipped" "command" command))
             (when verbose
               (println (str "[SKIP] " command " — acceptance deadline expired"))))
           (let [outcome
                 (try
                   (let [r (spec/run ctx ["bash" "-c" command]
                                     (cond-> {:merge-stderr? true}
                                       cwd* (assoc :dir cwd*)
                                       (some? left) (assoc :timeout left)))]
                     (if (zero? (:exit r))
                       (do (swap! passed inc) ["passed" (:out r) false])
                       ["failed" (:out r) false]))
                   (catch clojure.lang.ExceptionInfo e
                     (if (= :timeout (:type (ex-data e)))
                       ["timed_out" "timed out" false]
                       (do
                         (swap! execution-errors conj command)
                         ["failed" (str "execution error: " (ex-message e)) true])))
                   (catch Exception e
                     (swap! execution-errors conj command)
                     ["failed" (str "execution error: " (.getMessage e)) true]))
                 [status out _exec?] outcome]
             (when (= status "failed") (swap! failed conj command))
             (when (= status "timed_out") (swap! timed-out conj command))
             (swap! results conj (state/omap "index" (inc index) "status" status "command" command))
             (when verbose
               (let [last-line (or (first (filter #(not (empty? (text/trim-whitespace %)))
                                                  (reverse (text/split-lines-or-empty out))))
                                   "")
                     suffix (cond
                              (= status "timed_out") " — timed out"
                              (and (= status "failed")
                                   (some #{command} @execution-errors)) " — execution error"
                              (not= "" last-line) (str " — " last-line)
                              :else "")]
                 (println (str (if (= status "passed") "[PASS] " "[FAIL] ") command suffix))))))))
     {:passed @passed
      :failed @failed
      :skipped @skipped
      :timed-out @timed-out
      :execution-errors @execution-errors
      :acceptance (when (seq commands)
                    (state/omap "passed" @passed
                                "total" (count commands)
                                "results" @results))})))

(defn check-accept-result
  "Run the spec's accept[] and return [summary acceptance]."
  [ctx]
  (let [env (:env ctx)
        raw (get env "ASK_ACCEPT")
        parsed (state/parse-json raw)]
    (if (or (not (sequential? parsed)) (empty? parsed))
      ["" nil]
      (let [commands (vec parsed)
            cwd (value/present (get env "ASK_BASE"))
            r (run-accept ctx commands {:cwd cwd :timeout (:check-seconds ctx)})
            failed (:failed r)
            skipped (:skipped r)
            timed (:timed-out r)
            execs (:execution-errors r)
            summary (str "CHECKS " (:passed r) "/" (count commands))
            summary (cond-> summary
                      (seq failed)
                      (str " (failed: "
                           (text/slice-code-points (str/join "; " (remove (set execs) failed)) 0 200)
                           ")"
                           (when (seq execs)
                             (str " (execution error: "
                                  (text/slice-code-points (str/join "; " execs) 0 200) ")")))
                      (seq timed)
                      (str " (timed out: " (text/slice-code-points (str/join "; " timed) 0 200) ")")
                      (seq skipped)
                      (str " (not run: " (count skipped) "; deadline expired: "
                           (text/slice-code-points (str/join "; " skipped) 0 200) ")"))]
        [(str summary "\n" (scope-note ctx)) (:acceptance r)]))))

(defn verify
  "Run the spec's accept[] commands verbosely. Returns 0 or 1."
  [ctx path directory]
  (let [commands (get (spec/load-spec ctx path directory) "accept")
        t0 (spec/mono-now ctx)
        r (run-accept ctx commands {:cwd directory :verbose true})
        passed (:passed r)
        failed (:failed r)
        skipped (:skipped r)
        timed (:timed-out r)
        acceptance (:acceptance r)]
    (spec/log ctx "verify" (spec/path-stem path)
              (str passed "/" (count commands))
              "passed" passed
              "total" (count commands)
              "duration_s" (value/round (- (spec/mono-now ctx) t0) 1)
              "failed" (vec (concat failed skipped))
              "acceptance" acceptance
              "timed_out" timed)
    (if (or (seq failed) (seq skipped) (seq timed)) 1 0)))

(defn- sibling-edit?
  "True when another run on this worktree, alive since `name` started, wrote or owns `file`."
  [events name file]
  (let [named? #(= name (get % "name"))
        start (last (filter #(and (named? %) (= "start" (get % "event"))) events))
        root (get start "worktree")
        since (get start "at")]
    (boolean
     (when (and root since)
       (let [path (str (fs/path root file))
             wrote? #(and (= "write_gate" (get % "event"))
                          (= path (get % "path"))
                          (not= "blocked" (get % "action"))
                          (>= (get % "at" 0) since))
             ended (into {} (keep #(when (#{"report" "exit" "done"} (get % "event"))
                                     [(get % "name") (get % "at" 0)]))
                         events)
             owns? #(and (= "start" (get % "event"))
                         (= root (get % "worktree"))
                         (seq (get % "files"))
                         (>= (get ended (get % "name") since) since)
                         (scope/in-spec-scope path (get % "files") root (get % "cwd" root)))]
         (and (not-any? #(and (named? %) (wrote? %)) events)
              (some #(and (not (named? %)) (or (wrote? %) (owns? %))) events)))))))

(defn- digest-text! [^MessageDigest digest ^String s]
  (.update digest (.getBytes s StandardCharsets/UTF_8)))

(def ^:private ^HexFormat hex (HexFormat/of))

(defn- snapshot-digest [path fields]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (digest-text! digest (str/join " " fields))
    (try
      (let [mode (long (fs/get-attribute path "unix:mode" {:nofollow-links true}))]
        (digest-text! digest (str mode))
        (case (bit-and mode 0170000)
          0120000 (digest-text! digest (str (fs/read-link path)))
          0100000 (with-open [in (DigestInputStream. (Files/newInputStream path (into-array OpenOption [])) digest)]
                    (.transferTo in (OutputStream/nullOutputStream)))
          nil))
      (catch NoSuchFileException _ nil))
    (.formatHex hex (.digest digest))))
