(ns ai.agents.quota
  "Shared quota board, read live from each harness’s own CLI."
  (:require [ai.agents.disabled :as disabled]
            [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered])
  (:import [java.time LocalDate ZoneId]))

(declare run-probe account-label identity-of report-windows iso-to-epoch claude-reset)

;; ---------------------------------------------------------------------------
;; quota implementation

(def ^:private cache-ttl 120)
;; A long window this close to its reset, with this much left, would go to waste.
(def ^:private prefer-now (* 24 3600))
(def ^:private spare 0.3)
(def ^:private low 0.2)
(def ^:private omp-providers
  (ordered/ordered-map "opencode-go" "omp"
                       "openai-codex" "codex"
                       "github-copilot" "copilot"))
(def ^:private agents
  ["omp" "codex" "copilot" "agy" "agy-3p" "claude"])
(def ^:private display-names
  (ordered/ordered-map "omp" "OpenCode Go"
                       "agy" "agy-gemini"
                       "agy-3p" "agy-claude"))

(def ^:private quota-doc
  (str "Shared quota board, read live from each harness's own CLI.\n"
       "\n"
       "  agent-quota                          show every provider, routing state and economy mode\n"
       "  agent-quota economy [on|off|auto]    get or set token economy mode (default: auto)\n"
       "  agent-quota --refresh                ignore the cache\n"
       "  agent-quota --json                   the same board for programs\n"
       "\n"
       "omp (OpenCode Go, Codex, Copilot) comes from `omp usage --json`, agy from\n"
       "`agy usage --json` and claude from `claude -p /usage` (spends no tokens)."))

(defn quota-row [agent model]
  (let [agent (or agent "")
        model (or model "")]
    (cond
      (= agent "omp")
      (if (str/starts-with? model "local-")
        "llamacpp"
        (let [i (.indexOf ^String model "/")
              head (if (neg? i) model (subs model 0 i))]
          (get {"openai-codex" "codex" "github-copilot" "copilot" "llamacpp" "llamacpp"}
               head "omp")))
      (= agent "agy")
      (if (#{"opus" "sonnet" "gpt-oss"} model) "agy-3p" "agy")
      (= agent "opencode") "opencode"
      :else agent)))

(defn quota-snapshot [ctx provider]
  (try
    (let [data (state/read-json (state/quota-path (:env ctx)))
          entries (get data provider [])]
      (when (sequential? entries)
        (reduce
         (fn [m w]
           (let [v (when (sequential? w) (nth w 1 nil))]
             (if (number? v)
               (assoc m (nth w 0) (value/round (double v) 4))
               m)))
         (ordered/ordered-map)
         entries)))
    (catch Exception _ (ordered/ordered-map))))

(defn quota-age [ctx]
  (try
    (let [mtime (/ (double (.toMillis (fs/last-modified-time (state/quota-path (:env ctx))))) 1000.0)]
      (long (- ((:now-fn ctx)) mtime)))
    (catch Exception _ nil)))

(def ^:private month-names
  {"jan" 1 "feb" 2 "mar" 3 "apr" 4 "may" 5 "jun" 6
   "jul" 7 "aug" 8 "sep" 9 "oct" 10 "nov" 11 "dec" 12})

(def ^:private llama-client
  (delay (http/client {:connect-timeout 1000 :follow-redirects :never
                       :proxy {:type :direct} :version :http1.1})))

(defn omp-pools
  "Windows per pool from `omp usage --json`. With several accounts, each gets a
  pool:account row and the pool itself is the account with most quota left.
  Accounts omp cannot read (rejected login) get a row without windows.
  Metadata :accounts has the plan and account behind each row."
  [usage]
  (let [entries (concat
                 (for [report (get usage "reports")
                       :let [windows (report-windows report)]
                       :when (seq windows)]
                   [(get report "provider") (get report "metadata") windows])
                 (for [account (get usage "accountsWithoutUsage")]
                   [(get account "provider") account []]))
        worst (fn [windows] (apply min (map second windows)))]
    (reduce
     (fn [found [provider accounts]]
       (if-let [pool (get omp-providers provider)]
         (let [put (fn [found key [_ account windows]]
                     (vary-meta (assoc found key windows) assoc-in [:accounts key] (identity-of account)))
               readable (filter (comp seq peek) accounts)
               found (if (seq readable)
                       (put found pool (apply max-key (comp worst peek) readable))
                       found)]
           (if (= 1 (count accounts))
             found
             (reduce
              (fn [found [index [_ account :as entry]]]
                (let [base (str pool ":" (account-label account (inc index)))
                      key (first (remove #(contains? found %)
                                         (cons base (map #(str base "-" %) (iterate inc 2)))))]
                  (put found key entry)))
              found
              (map-indexed vector accounts))))
         found))
     (ordered/ordered-map)
     (group-by first entries))))

(defn omp-windows [env]
  (omp-pools (state/parse-json (run-probe env ["omp" "usage" "--json"]))))

(defn agy-windows [env]
  (let [data (state/parse-json (run-probe env ["agy" "usage" "--json"]))
        groups (get-in data ["command" "data" "groups"])]
    (reduce
     (fn [found group]
       (let [gname (get group "name")
             name (if (str/starts-with? gname "Gemini") "agy" "agy-3p")]
         (reduce
          (fn [found b]
            (if (true? (get b "disabled"))
              found
              (let [window (get b "window")
                    remaining (get b "remaining_fraction")]
                (if (and (some? window) (number? remaining))
                  (let [reset (some-> (value/present (get b "reset_time")) iso-to-epoch)]
                    (update found name (fnil conj []) [window remaining reset]))
                  found))))
          found
          (get group "buckets"))))
     (ordered/ordered-map)
     groups)))

(defn claude-windows [env]
  (let [dir (when-not (contains? env "CLAUDE_CONFIG_DIR") (state/claude-config-dir env))
        env (cond-> env
              (and dir (fs/directory? dir)) (assoc "CLAUDE_CONFIG_DIR" dir))
        out (state/parse-json (run-probe env ["claude" "-p" "/usage" "--output-format" "json" "--no-session-persistence"]))
        result (get out "result")
        patterns [["5h" #"Current session: ([0-9]+(?:\.[0-9]+)?)% used(?:[^\n]*? · resets ([^\n]+))?"]
                  ["7d" #"Current week \(all models\): ([0-9]+(?:\.[0-9]+)?)% used(?:[^\n]*? · resets ([^\n]+))?"]]
        windows (reduce
                 (fn [acc [label pat]]
                   (let [matcher (re-matcher pat result)]
                     (if (.find matcher)
                       (let [used-s (.group matcher 1)
                             reset-s (or (.group matcher 2) "")
                             used (Double/parseDouble used-s)
                             left (- 1.0 (/ used 100.0))
                             reset (claude-reset reset-s)]
                         (conj acc [label left reset]))
                       acc)))
                 []
                 patterns)]
    (if (seq windows)
      (with-meta (state/omap "claude" windows)
        {:accounts (try {"claude" (identity-of (state/parse-json (run-probe env ["claude" "auth" "status" "--json"])))}
                        (catch Exception _ nil))})
      (ordered/ordered-map))))

(defn duration [seconds]
  (let [s (max 0 (long seconds))
        days (quot s 86400)
        hours (quot (rem s 86400) 3600)
        minutes (quot (rem s 3600) 60)]
    (if (pos? days)
      (str days "d" hours "h")
      (str hours "h" minutes "m"))))

(defn pool-row [name state route note windows]
  (state/omap "name" name
              "display_name" (get display-names name name)
              "state" state
              "route" route
              "note" note
              "windows" windows))

(defn- boost-left
  "Seconds left of a usage boost (agents/boosts.json), once inside its last `days`."
  [{:strs [until days]} now]
  (when until
    (let [end (-> (LocalDate/parse until) (.plusDays 1) (.atStartOfDay (ZoneId/systemDefault)) .toEpochSecond)
          left (- end now)]
      (when (< 0 left (inc (* days 24 3600)))
        left))))

(defn- boosts []
  (let [path (fs/path (fs/parent (state/tool-bin-dir)) "config" "boosts.json")]
    (if (fs/exists? path) (state/parse-json! (slurp (str path))) {})))

(defn row [name windows now & [boost]]
  (if-let [windows (seq (filter #(number? (second %)) windows))]
    (let [worst (apply min (map second windows))
          state (cond (<= worst 0) "out"
                      (<= worst low) "low"
                      :else "ok")
          usage (mapv (fn [[label left raw-reset]]
                        (let [reset (when (number? raw-reset) raw-reset)]
                          (state/omap "label" label
                                      "used_percent" (value/round (* (- 1 left) 100))
                                      "reset_epoch" reset
                                      "resets_in" (when (some? reset)
                                                    (duration (- reset now))))))
                      windows)
          notes (map (fn [u]
                       (str (state/value-text (get u "label")) " " (state/value-text (get u "used_percent")) "%"
                            (when (get u "resets_in")
                              (str " (" (get u "resets_in") ")"))))
                     usage)
          ;; The 5h window refills all day; only longer ones expire unused.
          long-windows (filter (fn [[label _ reset]]
                                 (and (not= "5h" label) (number? reset) (not (zero? reset))))
                               windows)
          boosted (boost-left boost now)
          route (cond
                  (= state "out") "wait"
                  ;; Boosted capacity is lost when the boost ends: use it even when low.
                  boosted "prefer-now"
                  ;; A week that ends soon, unless the month it draws on is short.
                  (and (= state "ok")
                       (every? #(>= (second %) spare) long-windows)
                       (some #(<= 0 (- (nth % 2) now) prefer-now) long-windows)) "prefer-now"
                  :else "normal")]
      (pool-row name state route (str "used: " (str/join ", " notes)
                                      (when boosted (str "; boost ends in " (duration boosted))))
                usage))
    (pool-row name "unknown" "unknown" "no usage data; check login" [])))

(defn llamacpp-note
  "Names the models whose last load failed; the router lists them as if they worked."
  [body]
  (let [failed (keep #(when (get-in % ["status" "failed"]) (get % "id"))
                     (get (state/parse-json body) "data"))]
    (if (seq failed)
      (str "cannot load " (str/join ", " failed) " (see agent-doctor); other models ready")
      "llama.cpp models ready")))

(defn llamacpp [env]
  (try
    (let [{:keys [status body]}
          (http/get (str (state/llama-url env) "/v1/models")
                    {:client @llama-client :timeout 1000 :throw false
                     :as :stream :decompress-body false})]
      (with-open [_ body]
        (if (< status 400)
          ["ok" "local" (llamacpp-note (slurp body))]
          ["out" "local" "daemon not responding"])))
    (catch Exception _
      ["out" "local" "daemon not responding"])))

(defn carry-over
  "Keep the last windows of pools whose probe failed. Account rows (pool:account)
  are dropped once their pool has fresh data: that login was removed or rejected."
  [fresh prev now]
  (reduce
   (fn [m [k windows]]
     (if (and (not (contains? fresh k))
              (not (contains? fresh (first (str/split k #":" 2))))
              (some (fn [[_ _ reset]] (or (not (number? reset)) (> reset now))) windows))
       (assoc m k windows)
       m))
   fresh
   prev))

(defn- accounts-path [env]
  (str (fs/path (state/agents-dir env) "quota-accounts.json")))

(defn- read-accounts [env]
  (let [found (try (state/read-json (accounts-path env)) (catch Exception _ nil))]
    (if (map? found) found {})))

(defn collect [env refresh?]
  (let [cache (state/quota-path env)
        [prev prev-age]
        (try
          (let [ft (fs/last-modified-time cache)
                inst (.toInstant ft)
                age (- (proc/now-seconds)
                       (+ (double (.getEpochSecond inst))
                          (/ (double (.getNano inst)) 1e9)))]
            [(state/read-json cache (ordered/ordered-map)) age])
          (catch Exception _ [(ordered/ordered-map) 0.0]))]
    (if (and (not refresh?) (map? prev) (seq prev) (< prev-age cache-ttl))
      prev
      (let [probe-futures
            (mapv (fn [probe]
                    (future (try (probe env)
                                 (catch Throwable _ (ordered/ordered-map)))))
                  [omp-windows agy-windows claude-windows])
            results (mapv deref probe-futures)
            fresh (reduce
                   (fn [m probe-res]
                     (reduce (fn [m [k v]] (assoc m k v)) m probe-res))
                   (ordered/ordered-map)
                   results)
            now (proc/now-seconds)
            found (if (and (map? prev) (seq prev) (< prev-age 3600))
                    (carry-over fresh prev now)
                    fresh)]
        (state/write-json! cache found)
        (state/write-json! (accounts-path env)
                           (into (read-accounts env) (mapcat (comp :accounts meta)) results))
        (state/append-jsonl! (state/quota-history-path env)
                             (state/omap "at" (long (proc/now-seconds)) "windows" found))
        found))))

(defn run-cli [argv env]
  (let [state-dir (state/agents-dir env)]
    (fs/create-dirs state-dir)
    (cond
      (and (= "economy" (first argv)) (> (count argv) 1))
      (if (and (= 2 (count argv)) (#{"on" "off" "auto"} (nth argv 1)))
        (do (spit (state/economy-path env) (str (nth argv 1) "\n"))
            0)
        (do (binding [*out* *err*]
              (println "agent-quota: usage: agent-quota economy [on|off|auto]"))
            1))

      (not (#{[] ["--refresh"] ["--json"] ["economy"]} (vec argv)))
      (do (binding [*out* *err*]
            (println quota-doc))
          1)

      :else
      (let [found (collect env (= argv ["--refresh"]))
            now (proc/now-seconds)
            pool-keys (vec
                       (mapcat
                        (fn [name]
                          (cons name
                                (sort (filter #(str/starts-with? % (str name ":"))
                                              (keys found)))))
                        agents))
            off (disabled/entries (state/tool-bin-dir))
            accounts (read-accounts env)
            boosted (boosts)
            rows (mapv (fn [name]
                         (let [pool (first (str/split name #":" 2))]
                           (merge
                            (if (disabled/pool-disabled? off pool)
                              (pool-row name "disabled" "off" (str "switched off; ask --enable " pool) [])
                              (row name (get found name) now (get boosted name)))
                            (get accounts name))))
                       pool-keys)
            base-rows (filterv #(not (str/includes? (get % "name") ":")) rows)
            economy-path (state/economy-path env)
            pref (if (fs/exists? economy-path)
                   (str/trim (slurp economy-path))
                   "auto")
            [economy why]
            (if (#{"on" "off"} pref)
              [pref "forced"]
              (let [healthy (count (filter #(= "ok" (get % "state")) base-rows))
                    tight (str/join ", "
                                    (map #(str (get % "name") " " (get % "state"))
                                         (filter #(#{"low" "out"} (get % "state")) base-rows)))]
                [(if (< healthy 2) "on" "off")
                 (str "auto: " healthy " healthy"
                      (when (seq tight) (str "; tight: " tight)))]))]
        (if (= argv ["economy"])
          (do (println (str economy " (" why ")")) 0)
          (let [[lstate lroute lnote] (llamacpp env)
                rows (conj rows (pool-row "llamacpp" lstate lroute lnote []))]
            (if (= argv ["--json"])
              (do (println (state/json-string
                            (state/omap "economy" economy "why" why "rows" rows)))
                  0)
              (do
                (let [width (reduce max 8 (map #(count (state/value-text (get % "name"))) rows))
                      columns (str "%-" width "s %-7s %-12s %s")]
                  (println (format columns "agent" "state" "route" "note"))
                  (doseq [r rows]
                    (println (format columns (state/value-text (get r "name"))
                                     (state/value-text (get r "state"))
                                     (state/value-text (get r "route"))
                                     (state/value-text (get r "note"))))))
                (println (str "economy: " (str/upper-case economy) " (" why ")"))
                0))))))))

(defn -main [& args]
  (let [code (run-cli (vec args) (into {} (System/getenv)))]
    (when-not (zero? code)
      (System/exit code))))

(defn- child-env [env]
  (into {} (remove (fn [[k _]] (or (str/starts-with? k "ASK_")
                                   (= k "HC_TERMINAL_ID")))
                   env)))

(defn- run-probe [env argv]
  (let [res (proc/run-process {:cmd (mapv str argv)
                               :dir (state/agents-dir env)
                               :in ""
                               :out :string
                               :err :string
                               :env (child-env env)}
                              45000)]
    (when-not (zero? (:exit res))
      (throw (ex-info "probe failed" {:exit (:exit res)})))
    (:out res)))

(defn- identity-of
  "Plan and account for display. An account id that is only a UUID says nothing, so it is left out."
  [account]
  (let [field (fn [& keys] (some #(value/present (get account %)) keys))
        id (field "accountId")]
    {"plan" (field "planType" "plan" "subscriptionType" "orgName")
     "account" (or (field "email")
                   (when-not (re-matches #"[0-9a-fA-F-]{36}" (str id)) id))}))

(defn- account-label
  "Email name and plan, such as `ana-plus`; no spaces, since the board is read by column."
  [account index]
  (let [clean (fn [v] (-> (str v) (str/replace #"[^A-Za-z0-9._-]+" "-") (str/replace #"^-+|-+$" "")))
        email (get account "email")
        who (clean (if (value/present email)
                     (first (str/split email #"@" 2))
                     (or (get account "credentialId") index)))
        plan (clean (some #(value/present (get account %)) ["planType" "plan" "orgName"]))]
    (str/join "-" (remove str/blank? [who plan]))))

(defn- report-windows [report]
  (reduce
   (fn [acc limit]
     (let [amount (get limit "amount" {})
           left (get amount "remainingFraction")]
       (if (number? left)
         (let [window (get limit "window")
               reset (get window "resetsAt")
               reset-s (when (and (number? reset) (not (zero? reset)))
                         (/ (double reset) 1000.0))]
           (conj acc [(or (value/present (get window "id")) (get limit "id")) left reset-s]))
         acc)))
   []
   (get report "limits" [])))

(defn- iso-to-epoch [text]
  (let [s (str/replace text "Z" "+00:00")
        s (if (str/includes? s " ") (str/replace s " " "T") s)]
    (try
      (let [odt (java.time.OffsetDateTime/parse s)]
        (+ (double (.toEpochSecond odt)) (/ (double (.getNano odt)) 1e9)))
      (catch Exception e
        (try
          (let [ldt (java.time.LocalDateTime/parse s)
                zdt (.atZone ldt (java.time.ZoneId/systemDefault))]
            (+ (double (.toEpochSecond zdt)) (/ (double (.getNano zdt)) 1e9)))
          (catch Exception _
            (throw e)))))))

(defn- claude-reset [text]
  (let [m (re-find #"(?U)\A(\w{3}) (\d+),(?: \d{4},)? (\d+)(?::(\d+))?(am|pm) \(([^)]+)\)" (str text))]
    (if-not m
      nil
      (let [[_ month day hour minute half zone] m
            month-n (get month-names (str/lower-case month))
            _ (when-not month-n (throw (ex-info "bad month" {})))
            day-n (Long/parseLong day)
            hour-n (Long/parseLong hour)
            minute-n (if minute (Long/parseLong minute) 0)
            cron-hour (+ (mod hour-n 12) (if (= half "pm") 12 0))
            zone-id (java.time.ZoneId/of zone)
            now (java.time.ZonedDateTime/now zone-id)
            year (.getYear now)
            local-date (java.time.LocalDate/of year (int month-n) (int day-n))
            local-time (java.time.LocalTime/of (int cron-hour) (int minute-n))
            when0 (java.time.ZonedDateTime/of local-date local-time zone-id)
            secs (.getSeconds (java.time.Duration/between when0 now))
            when1 (if (>= secs (* 181 86400))
                    (let [ld (java.time.LocalDate/of (inc year) (int month-n) (int day-n))]
                      (java.time.ZonedDateTime/of ld local-time zone-id))
                    when0)]
        (+ (double (.toEpochSecond when1)) (/ (double (.getNano when1)) 1e9))))))
