(ns ai.agents.ask.report
  "A child's report: collect the result, deliver it to the parent, journal it."
  (:require [ai.agents.acceptance :as acceptance]
            [ai.agents.change :as change]
            [ai.agents.grade :as grade]
            [ai.agents.kit :as kit]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.quota :as quota]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :refer [code-point-count slice-code-points split-lines-or-empty trim-whitespace]]
            [ai.agents.usage :as usage]
            [ai.agents.value :as value]
            [ai.agents.verify :as verify]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.file CopyOption Files StandardCopyOption]))

(declare collect-result hand-over! report-to-parent deliver! journal! run-accept
         reported-marker close-later save-handoff-report refresh-quota move-replace!)

(def ^:private report-chars 1200)

(def ^:private report-max-lines 15)

(defn trusted-run-id
  ([ctx] (trusted-run-id ctx nil true))
  ([ctx labels] (trusted-run-id ctx labels true))
  ([ctx labels allow-env]
   (let [value (when (map? labels) (get labels "run_id"))]
     (if (state/valid-run-id? value)
       value
       (when allow-env
         (let [env-value (get (:env ctx) "ASK_RUN_ID")]
           (when (state/valid-run-id? env-value) env-value)))))))

(defn report
  "Send a child's result to the parent; returns an exit code."
  [ctx text]
  (if-let [outbox (value/present (get (:env ctx) "ASK_OUTBOX"))]
    (hand-over! ctx outbox text)
    (report-to-parent ctx text)))

(defn reported-marker [ctx name]
  (state/join-path (state/reported-dir (:env ctx))
                   (str/replace (str name) #"[^A-Za-z0-9._-]+" "_")))

(defn drop-packet!
  "Leave a packet for the process outside the sandbox."
  [ctx outbox prefix text]
  (let [token ((:token-hex ctx) 4)
        draft (str (fs/path outbox (str "." prefix "-" token)))]
    (fs/spit draft text)
    (move-replace! draft (str (fs/path outbox (str prefix "-" token ".json"))))
    0))

(defn close-later [ctx address]
  (try
    (proc/detach! {:cmd [(:hc ctx) "kill" address] :delay 3
                   :env (:env ctx) :dir (spec/resolve-dir ctx (:cwd ctx))})
    (catch Exception _ nil)))

(defn refresh-quota [ctx]
  (let [age (quota/quota-age ctx)]
    (when-not (and (some? age) (< age 20))
      (try
        (spec/run ctx [(str (fs/path (:bin-dir ctx) "agent-quota")) "--refresh"] {:timeout 60})
        (catch Exception _ nil)))))

(defn- hand-over!
  "Inside the sandbox: check the result here and leave it for the process outside."
  [ctx outbox text]
  (let [{:keys [accept-s acceptance kit-res]} (collect-result ctx text nil)]
    (if (:bounce kit-res)
      (do
        (println (:bounce kit-res))
        5)
      (let [env (:env ctx)
            tokens (usage/from-env env)
            work (usage/work-from-env env)
            payload (cond-> (state/omap "text" (:text kit-res))
                      tokens (assoc "tokens" tokens)
                      (some? accept-s) (assoc "accept_s" accept-s)
                      (some? acceptance) (assoc "acceptance" acceptance)
                      (some? (:kit-checks kit-res)) (assoc "kit_checks" (:kit-checks kit-res))
                      (some? (:kit-bounces kit-res)) (assoc "kit_bounces" (:kit-bounces kit-res))
                      (some? (:kit-result kit-res)) (assoc "kit_result" (:kit-result kit-res))
                      (some? work) (assoc "work" work))
            token ((:token-hex ctx) 4)
            draft (str (fs/path (str outbox) (str ".report-" token)))
            final (str (fs/path (str outbox) (str "report-" token ".json")))]
        (fs/spit draft (state/json-string payload))
        (move-replace! draft final)
        0))))

(defn- report-to-parent [ctx text]
  (let [own (spawn/me ctx)
        own-info (spawn/terminal ctx own)]
    (when (or (not (map? own-info))
              (not= "1" (get-in own-info ["labels" "ask"]))
              (not (value/present (get own-info "parent"))))
      (spec/die "this terminal is not a delegated child"))
    (let [name (or (value/present (get own-info "name"))
                   (get own-info "address"))
          close! #(when (not= "1" (get-in own-info ["labels" "keep"]))
                    (close-later ctx (get own-info "address")))]
      (if (fs/exists? (reported-marker ctx name))
        (do
          (println (str "ask: " name " already reported; do not retry --reply"))
          (close!)
          0)
        (let [child {:info own-info
                     :name name
                     :local? (private/child? (:env ctx) (get own-info "labels"))}
              {:keys [kit-res] :as result} (collect-result ctx text child)]
          (if (:bounce kit-res)
            (do
              (println (:bounce kit-res))
              5)
            (let [delivery (deliver! ctx child result)]
              (journal! ctx child result delivery)
              (close!)
              (if (:delivered delivery) 0 3))))))))

(defn- collect-result
  "Run accept[] and the kit checks on a child's text. `child` is nil inside the sandbox."
  [ctx text {:keys [info name local?] :as child}]
  (let [env (:env ctx)
        raw (when child (get env "ASK_ACCEPTANCE"))
        given (when (value/present raw)
                (acceptance/normalize (state/parse-json raw)))
        env-seconds (when (and child (value/present (get env "ASK_ACCEPT_S")))
                      (try (Double/parseDouble (str/trim (get env "ASK_ACCEPT_S")))
                           (catch Exception _ nil)))
        ;; A local-only child's accept[] only ever runs inside its offline sandbox.
        [accept-s accept-out acceptance] (if (or local? (some? given))
                                           [env-seconds "" given]
                                           (run-accept ctx))
        accept-s (if (some? accept-s) accept-s env-seconds)
        rid (trusted-run-id ctx (when child (or (get info "labels") {})) true)
        stripped (trim-whitespace text)
        body (str accept-out (if (empty? stripped) "finished" stripped))
        body (if child (verify/without-sibling-edits ctx name body) body)
        ;; Nor do kit checks: only relayed results count.
        kit-res (kit/finalize-report (cond-> ctx local? (assoc-in [:env "ASK_KIT_DONE"] "1"))
                                     rid stripped acceptance body)]
    {:accept-s accept-s :acceptance acceptance :rid rid :kit-res kit-res}))

(defn- run-accept
  "[seconds or nil, output, acceptance] of running accept[] now."
  [ctx]
  (let [t0 (spec/mono-now ctx)
        [accept-out acceptance] (verify/check-accept-result ctx)
        seconds (when (value/present (get (:env ctx) "ASK_ACCEPT"))
                  (value/round (- (spec/mono-now ctx) t0) 1))]
    [seconds accept-out acceptance]))

(defn- deliver!
  "Send the report, or a preview or notice of it, to the parent. A long, held or
  undeliverable report is saved to a file."
  [ctx {:keys [info name local?]} {:keys [acceptance kit-res]}]
  (let [env (:env ctx)
        text (:text kit-res)
        lines (split-lines-or-empty text)
        long? (or (> (code-point-count text) report-chars)
                  (> (count lines) report-max-lines))
        saved (cond
                local? (private/save! env name text)
                long? (save-handoff-report ctx name text))
        kit-header (re-find #"(?m)^KIT .+$" text)
        raw-preview (when long?
                      (slice-code-points (str/join "\n" (take 5 lines)) 0 300))
        preview (when long?
                  (if (and (some? kit-header) (not (str/includes? raw-preview kit-header)))
                    (str raw-preview "\n" kit-header)
                    raw-preview))
        message (cond
                  local? (private/held-message name text acceptance)
                  long? (str preview "… (full report: " saved ")")
                  :else text)
        parent-info (spawn/terminal ctx (get info "parent"))
        marker (reported-marker ctx name)
        ;; Before sending, so no FAILED can follow the report.
        _ (try
            (fs/create-dirs (fs/parent marker))
            (fs/spit marker (str (long ((:now-fn ctx)))))
            (catch Exception _ nil))
        delivered (if (some? parent-info)
                    (zero? (:exit (spec/run ctx [(:hc ctx) "send"
                                                 (get info "parent")
                                                 (str "REPORT(" name "): " message)])))
                    false)]
    (if delivered
      {:delivered true :saved saved}
      (let [path (if local? saved (save-handoff-report ctx name text))]
        (println (str "ask: parent unreachable; report saved to " path
                      ". Do not retry; stop now."))
        {:delivered false :saved path}))))

(defn- journal!
  "Record the report in the history, and the grade when the child was a review."
  [ctx {:keys [info name local?]} {:keys [accept-s acceptance rid kit-res]} {:keys [delivered saved]}]
  (let [env (:env ctx)
        text (:text kit-res)
        labels (or (get info "labels") {})
        work (usage/work-from-env env)
        found (re-find #"^CHECKS (\d+)/(\d+)" text)
        checks-kvs (if found
                     ["checks" [(parse-long (nth found 1))
                                (parse-long (nth found 2))]]
                     [])
        provider (quota/quota-row (or (get labels "agent") "")
                                  (or (get labels "model") ""))
        _ (refresh-quota ctx)
        scope-match (re-find #"(?m)^SCOPE: outside files\[\]: (.*)$" text)
        scope-out (if scope-match
                    (count (str/split (nth scope-match 1) #", " -1))
                    (when (str/includes? text "SCOPE ok") 0))
        snap (quota/quota-snapshot ctx provider)
        extra (state/omap
               "turns" (get info "turn")
               "tokens" (usage/from-env env)
               "accept_s" accept-s
               "quota" (when (seq snap) snap)
               "quota_age_s" (quota/quota-age ctx)
               "pool" provider
               "delivered" delivered
               "report_path" saved
               "scope_out" scope-out
               "run_id" rid
               "acceptance" (if local? (private/counts acceptance) acceptance)
               "kit_checks" (:kit-checks kit-res)
               "kit_bounces" (:kit-bounces kit-res)
               "kit_result" (when-not local? (:kit-result kit-res))
               "work" work
               "change" (change/measure! ctx rid))
        extra-kvs (mapcat (fn [[k v]] (when (some? v) [k v])) extra)]
    (apply spec/log ctx "report" name (if local? "" text) (concat checks-kvs extra-kvs))
    (when-let [reviewed (value/present (get env "ASK_REVIEWS"))]
      ;; The reason after the verdict word is the child's own text.
      (let [verdict (if local? (str (re-find #"(?mi)^VERDICT \w+" text)) text)]
        (grade/record-verdict! ctx verdict reviewed name)))))

(defn- save-handoff-report [ctx name text]
  (let [root (spec/project-root ctx)
        dir (state/handoff-dir root)
        path (state/join-path dir (str name ".md"))]
    (fs/create-dirs dir)
    (when-not (fs/starts-with? (state/resolve-path* path) (state/resolve-path* root))
      (spec/die (str "refusing to write the report outside the project: " path)))
    (fs/spit path (str "# Report from " name "\n\n" text "\n"))
    path))

(defn- move-replace! [from to]
  ;; fs/move interprets an existing directory as a destination container.
  (Files/move (fs/path from) (fs/path to)
              (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))
