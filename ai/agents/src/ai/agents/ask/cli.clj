(ns ai.agents.ask.cli
  "The command-line side of `ask` that needs only its arguments and context."
  (:require [ai.agents.ask.reap :as reap]
            [ai.agents.change :as change]
            [ai.agents.gate-io :as gate-io]
            [ai.agents.grade :as grade]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.spawn :as spawn]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.text :refer [trim-whitespace]]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [flatland.ordered.map :as ordered])
  (:import [java.io IOException]
           [java.nio.charset StandardCharsets]
           [java.security SecureRandom]
           [java.util HexFormat]))

(declare require-cli-args exec-inherit ordered-environ)

(def doc-text
  (str "Delegate to a child agent in Herdr core (hc).\n"
       "\n"
       "  ask [options] <role|agent[:model]> <task...>   start a named child for one task\n"
       "  ask [options] <role|agent[:model]> --spec <file.json>\n"
       "      <role:model> keeps the role's sandbox and limits but runs only that model, with no fallback:\n"
       "         ask read:local-general ..., ask review:agy:sonnet ...\n"
       "      --effort <level>   --sudo <reason>   --keep (stay open after reporting)\n"
       "      --kit <a,b>        attach kits from agents/kits.json (skills, brief, stop checks; see agent-kit);\n"
       "                         without it a spec's files[] choose them; `none` attaches nothing\n"
       "      --sandbox <level>  overrides the spec's `sandbox`, then the role's; Linux, not agy:\n"
       "         offline  as `on`, without network except this machine's llama.cpp (default for `local`, `read`)\n"
       "         on       writes only to the project, secrets hidden, network open (default)\n"
       "         off      no sandbox (also --no-sandbox, and what --sudo implies)\n"
       "  ask auto <task...>               let the judge model choose the role\n"
       "  ask --to <child> <text...>       follow up with one of your children\n"
       "  ask --local-only on|off|status   only llama.cpp children, offline; their reports are held from you\n"
       "                                   (also ASK_LOCAL_ONLY=1, which `off` cannot override)\n"
       "  ask --open <child>               print a held report, in your own terminal only\n"
       "  ask --reply <text...>            (child) report to your parent\n"
       "  ask --progress [n/m] <text...>   (child) record progress; omp and agy todo lists do it by themselves\n"
       "  ask --ls                         your live children and their latest progress\n"
       "  ask --wait [child]               wait until your children (or one child) stop working\n"
       "  ask --done <child>|--all         close children\n"
       "  ask --prune                      close done/idle children and remove finished terminals\n"
       "  ask --pending                    permission requests addressed to you\n"
       "  ask --allow|--deny <req-id> [reason...]\n"
       "  ask --verify <spec.json> [dir]   run the spec's accept[] commands\n"
       "  ask --for <child> review ...      a review child grades <child> (its report starts \"VERDICT <grade> <reason>\")\n"
       grade/help
       "  ask --why <child>                one run: grade, task, checks, cost, what was kept, likely cause\n"
       "  ask --stats [--detail] [--days N] reports, duration and accept[] results per model\n"
       "                                   (last 30 days; --days 0 for all, also with --milestones)\n"
       "  ask --stats --milestones [--days N] time, errors and pains per milestone kind; split of the work\n"
       "  ask --disable|--enable <id>      switch an agent, provider (copilot), provider/model or agent:model off or on\n"
       "  ask --disabled                   list what is switched off\n"
       "  ask --guide                      how to delegate: roles, specs, kits, grades, model ranking, local models\n"
       "  ask --sync                       regenerate omp's model roles from roles.json\n"
       "\n"
       "Roles are listed in agents/roles.json; the first candidate with quota wins.\n"
       "Pools that reset within a day with 30% or more left go first (route prefer-now).\n"
       "Children send CHECKIN(<child>) every 25 minutes of work and keep going\n"
       "(ASK_CHECKIN_MINUTES, 0 = never; ASK_MAX_TIME=<duration> adds a hard stop).\n"
       "A child whose model fails sends FAILED(<child>): quota and outage errors restart\n"
       "the task on the next model, and the failed one is skipped until its reset time\n"
       "(30 minutes if unknown; ask --disabled lists it, ask --enable <agent:model> clears it).\n"
       "A child that sits idle or ends without a report sends FAILED(<child>) as well: each\n"
       "has a watcher that reads its hc state, costs no tokens and ends with it.\n"
       "A child belongs to the terminal and git project that started it, ends with its\n"
       "parent, and is closed and removed once it has reported."))

(def ^:private ^HexFormat hex (HexFormat/of))

(def spawn-flags
  {"--effort" [:effort 1]
   "--sudo" [:sudo 1]
   "--for" [:review-of 2]
   "--keep" [:keep 0 true]
   "--sandbox" [:sandbox 1]
   "--no-sandbox" [:sandbox 0 "off"]
   "--kit" [:kit 1]})

(defn options-after-role
  "[task args, opts] of the arguments after the role: options are also taken there,
  before the task and on both sides of --spec, and never become the task's text."
  [args opts]
  (loop [args (vec args) opts opts spec nil]
    (let [[flag value] args
          [option minimum fixed] (get spawn-flags flag)]
      (cond
        (and option (zero? minimum)) (recur (subvec args 1) (assoc opts option fixed) spec)
        option (do (require-cli-args args 2)
                   (recur (subvec args 2) (assoc opts option value) spec))
        (and (= "--spec" flag) (nil? spec)) (do (require-cli-args args 2)
                                                (recur (subvec args 2) opts value))
        (and flag (re-matches #"--[a-z][a-z-]*" flag)) (spec/die (str "unknown option after the role: " flag))
        (and spec flag) (spec/die (str "--spec takes no task text: " flag))
        :else [(if spec ["--spec" spec] args) opts]))))

(defn require-cli-args [args minimum]
  (when (< (count args) minimum) (spec/die doc-text 2)))

(defn decide
  "Atomically write a permission decision for a pending request."
  [ctx decision request reason]
  (let [env (:env ctx)
        dir (state/gate-requests-dir env)
        path (fs/path dir (str request ".req.json"))]
    (when (or (str/includes? request "/") (not (fs/regular-file? path)))
      (spec/die (str "no pending request '" request "'")))
    (let [req (state/parse-json! (fs/slurp path))
          owner (if (contains? req "parent") (get req "parent") "")
          own (get env "HC_TERMINAL_ID")]
      (when-not (or (nil? own) (= "" own) (= own owner))
        (spec/die (str "request '" request "' belongs to '" (state/value-text owner) "'")))
      (gate-io/write-decision! dir request decision reason)
      (gate-io/log-decision! env req decision reason)
      (println (str decision " " request (if (value/present reason) (str " (" reason ")") "")))
      0)))

(defn pending
  "Print pending permission requests addressed to this terminal."
  [ctx]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")
        requests (gate-io/pending-requests (state/gate-requests-dir env))
        found (atom false)]
    (doseq [r requests
            :when (not (and (value/present own) (not= (get r "parent") own)))]
      (reset! found true)
      (let [val (or (value/present (get r "command"))
                    (get r "path"))]
        (println (str (state/value-text (get r "id")) "\t[" (state/value-text (get r "tag")) "]\t"
                      (state/value-text (get r "worker")) " (" (state/value-text (get r "client")) " "
                      (state/value-text (get r "tool")) "): " (state/value-text val)))))
    (when-not @found (println "no pending permission requests"))
    0))

(defn latest-progress
  "Child name -> its newest progress as text, `n/m note`."
  [ctx]
  (into {} (for [{:strs [event name text done total]} (try (spawn/read-history ctx) (catch IOException _ nil))
                 :when (= event "progress")]
             [name (str/trim (str (when total (str done "/" total " ")) text))])))

(defn list-children [ctx]
  (doseq [:let [progress (latest-progress ctx)]
          t (spawn/children ctx)]
    (let [labels (get t "labels")]
      (println (str (state/value-text (get t "name")) "\t"
                    (state/value-text (get labels "agent")) ":" (state/value-text (get labels "model" ""))
                    "\tturn " (state/value-text (get t "turn"))
                    (when-let [p (get progress (get t "name"))] (str "\t" p))))))
  (spawn/print-ungraded ctx "")
  0)

(defn wait-cli
  "Wait for the `found` child, or else for all of them."
  [ctx found]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")
        waited (cond found [found] (value/present own) (spawn/children ctx))
        ;; hc's output can quote a child's screen.
        quiet? (or (private/on? env own) (some #(private/child? env (get % "labels")) waited))
        target (if found [(get found "address")] ["--children" "all"])
        {:keys [exit out err]} (spec/run ctx (into [(:hc ctx) "wait"] target))
        out (trim-whitespace out)]
    (when-not (zero? exit)
      (spec/die (if quiet? "hc wait failed" (or (not-empty (trim-whitespace err)) out))))
    (cond
      quiet? (println "stopped waiting; output withheld (local-only)")
      (not-empty out) (println out))
    0))

(defn local-only
  "`ask --local-only on|off|status`, for the caller's own terminal."
  [ctx action]
  (let [env (:env ctx)
        own (get env "HC_TERMINAL_ID")]
    (case action
      "on" (let [path (private/toggle-path env (spawn/me ctx))]
             (fs/create-dirs (fs/parent path))
             (fs/spit path "")
             (println "local-only on; children already running are not affected"))
      "off" (do (fs/delete-if-exists (private/toggle-path env (spawn/me ctx)))
                (when (private/env-on? env)
                  (spec/die "local-only stays on: ASK_LOCAL_ONLY=1 is set"))
                (println "local-only off"))
      "status" (println (str "local-only " (cond (private/env-on? env) "on (ASK_LOCAL_ONLY=1)"
                                                 (private/on? env own) "on"
                                                 :else "off")))
      (spec/die "usage: ask --local-only on|off|status" 2))
    0))

(defn open-held
  "Print a held report to the user, never to a program that captures the output."
  [ctx child]
  (when-not ((:tty-fn ctx))
    (spec/die "ask --open prints only in your own terminal (stdin and stdout must be a terminal)"))
  (let [path (private/report-path (:env ctx) child)]
    (when-not (fs/regular-file? path)
      (spec/die (str "no held report for '" child "'")))
    (println (private/printable (slurp path)))
    0))

(defn own-terminal? [env]
  (zero? (:exit (proc/run-process {:cmd ["sh" "-c" "test -t 0 && test -t 1"]
                                   :in :inherit :out :inherit :err :inherit :env env}
                                  nil))))

(defn stats-cli [ctx args]
  (reap/reap-stale-runs ctx)
  (change/record-fates! ctx)
  (let [filtered (remove #{"--detail"} args)
        args (if (some #{"--detail" "--milestones"} args) filtered (cons "--summary" filtered))]
    (exec-inherit ctx (str (fs/path (:bin-dir ctx) "agent-analytics")) args)))

(defn- exec-inherit [ctx path args]
  (:exit (proc/run-process {:cmd (mapv str (cons path args))
                            :dir (spec/resolve-dir ctx (:cwd ctx))
                            :env (into {} (map (fn [[k v]] [(str k) (str v)])) (:env ctx))
                            :inherit true}
                           nil)))

(defn print-disabled [entries]
  (println (if (seq entries) (str "disabled: " (str/join ", " entries)) "nothing disabled")))

(defn- ordered-environ []
  (try
    (let [s (String. ^bytes (fs/read-all-bytes "/proc/self/environ") StandardCharsets/UTF_8)
          parts (str/split s #"\u0000" -1)]
      (reduce (fn [m entry]
                (let [i (.indexOf ^String entry "=")]
                  (if (neg? i)
                    m
                    (assoc m (subs entry 0 i) (subs entry (inc i))))))
              (ordered/ordered-map)
              parts))
    (catch Exception _
      (into (ordered/ordered-map) (System/getenv)))))

(defn system-env []
  (let [sys (into {} (System/getenv))
        ord (ordered-environ)]
    (if (= (set (keys sys)) (set (keys ord)))
      (reduce-kv (fn [m k _] (assoc m k (get sys k))) ord sys)
      (into (ordered/ordered-map) sys))))

(defn mono-seconds []
  (/ (double (System/nanoTime)) 1e9))

(defn random-hex [n]
  (let [bs (byte-array n)
        rnd (SecureRandom.)]
    (.nextBytes rnd bs)
    (.formatHex hex bs)))

(defn linux-platform? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "linux"))
