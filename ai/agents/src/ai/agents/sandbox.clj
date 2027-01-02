(ns ai.agents.sandbox
  "Run a delegated agent under bubblewrap (Linux), brokering its messages."
  (:require [ai.agents.acceptance :as acceptance]
            [ai.agents.gate-io :as gate-io]
            [ai.agents.private :as private]
            [ai.agents.proc :as proc]
            [ai.agents.state :as state]
            [ai.agents.usage :as usage]
            [babashka.fs :as fs]
            [babashka.process :as bp]
            [clojure.string :as str])
  (:import [java.io IOException]
           [java.lang Process]
           [java.nio.charset StandardCharsets]))

(declare start-model-bridge! eprintln try-parse-json pjoin current-cwd decode-utf8 now-seconds
         filtered-ask-env outbox-json-paths unlink-ignore home-refusal? supervise!
         normalize-kit-ids secure-held-reports!)

(def usage
  (str "Run a delegated agent under bubblewrap (Linux), brokering its messages.\n\n"
       "  agent-sandbox --workspace <dir> [--readonly] [--offline] -- <command...>\n\n"
       "Inside: the filesystem is read-only except the project, the harness state and\n"
       "caches; /tmp is private; credentials and the whole runtime directory (D-Bus,\n"
       "systemd, ssh/gpg agents, Herdr) are hidden. The network stays open,\n"
       "unless --offline: then only llama.cpp on this machine can be reached.\n"
       "With no Herdr socket, the child drops reports and permission requests into an\n"
       "outbox, and this process, outside the sandbox, forwards them."))

(def secret-names
  [".ssh" ".gnupg" ".aws" ".kube" ".docker" ".netrc" ".git-credentials" ".password-store"
   ".mozilla" ".codex" ".config/gh" ".config/gcloud" ".config/chromium" ".config/google-chrome"
   ".local/share/keyrings" ".config/llamacpp/api-keys"])

;; ---------------------------------------------------------------------------
;; JSON values are plain Clojure data (cheshire via ai.agents.state)

(def parse-json state/parse-json!)
(def encode-json state/json-string)
(def encode-compact-json state/json-string)

(def normalize-acceptance acceptance/normalize)

(def checks-pattern
  (re-pattern "(?U)^CHECKS (\\d{1,4})/(\\d{1,4})(?!\\d)"))

(def value-text state/value-text)

;; ---------------------------------------------------------------------------
;; Path/config helpers

(defn secret-paths [env]
  (map #(pjoin (state/home env) %) secret-names))

(defn writable-paths [env]
  [(pjoin (state/home env) ".omp")
   (pjoin (state/data-home env) "omp")
   (pjoin (state/data-home env) "opencode")
   (pjoin (state/state-home env) "opencode")
   (state/claude-config-dir env)
   (pjoin (state/home env) ".claude")
   (pjoin (state/home env) ".gemini")
   (pjoin (state/home env) ".cache")
   (pjoin (state/data-home env) "agent-designs")])

(defn protected-paths [env bin]
  [(pjoin (state/home env) ".omp/agent/extensions")
   (pjoin (state/data-home env) "omp/bin")
   (pjoin (state/claude-config-dir env) "settings.json")
   (pjoin (state/claude-config-dir env) "hooks")
   (pjoin (state/home env) ".gemini/config/hooks.json")
   (pjoin (state/home env) ".gemini/config/hooks")
   (str bin)
   (pjoin (str (fs/parent bin)) "src")
   (pjoin (str (fs/parent bin)) "omp")
   (pjoin (str (fs/parent (fs/parent (fs/parent bin)))) "lib")])

(defn path-exists? [path]
  (fs/exists? (str path)))

(defn path-dir? [path]
  (fs/directory? (str path)))

(defn git
  "Run git -C directory args; return trimmed stdout or empty on failure."
  [directory & args]
  (let [{:keys [exit out]}
        (proc/run-capture {:cmd (into ["git" "-C" (str directory)] (map str args))} nil)]
    (if (zero? exit) (str/trim out) "")))

(defn which-bwrap [env]
  (proc/which-in env "bwrap"))

(defn resolve-path
  "Canonicalize an existing/nonexistent path like pathlib.Path.resolve(strict=False)."
  [s]
  (let [p (str s)]
    (try
      (str (fs/canonicalize p))
      (catch Exception _
        (str (fs/normalize (fs/absolutize p)))))))

(defn- model-address
  "[host port] of llama.cpp."
  [env]
  (let [uri (java.net.URI. (state/llama-url env))
        port (.getPort uri)]
    [(.getHost uri) (cond (pos? port) port (= "https" (.getScheme uri)) 443 :else 80)]))

(defn- model-socket [outbox] (pjoin (str outbox) "llama.sock"))

(defn- behind-bridge
  "`command`, with llama.cpp's usual address served from the outbox socket: a
  sandbox without network has a loopback of its own."
  [env outbox command]
  (into ["sh" "-c" "socat \"$1\" \"$2\" 2>/dev/null & shift 2; exec \"$@\"" "sh"
         (str "TCP-LISTEN:" (second (model-address env)) ",bind=127.0.0.1,fork,reuseaddr")
         (str "UNIX-CONNECT:" (model-socket outbox))]
        command))

(defn bwrap-argv [ctx workspace readonly offline outbox command]
  (let [env (:env ctx)
        runtime (get env "XDG_RUNTIME_DIR")
        mode (if readonly "--ro-bind" "--bind")
        ws (str workspace)
        common (git ws "rev-parse" "--path-format=absolute" "--git-common-dir")
        protected (protected-paths env (:bin ctx))
        protected (if (seq common)
                    (conj protected (pjoin common "config") (pjoin common "hooks"))
                    protected)
        ob (str outbox)
        held (state/resolve-path* (private/dir env))]
    (into [] (comp cat (map str))
          (concat
           [["bwrap" "--die-with-parent" "--unshare-pid" "--ro-bind" "/" "/"
             "--dev" "/dev" "--proc" "/proc" "--tmpfs" "/tmp"]
            ;; Sockets in /run (D-Bus, tailscaled, resolved) would reach the network for the child.
            (when offline ["--unshare-net" "--tmpfs" "/run"])
            (when (and runtime (not= "" runtime)) ["--tmpfs" runtime])]
           (keep (fn [path]
                   (cond
                     (path-dir? path) ["--tmpfs" path]
                     (path-exists? path) ["--ro-bind" "/dev/null" path]))
                 (concat (secret-paths env) ["/run/docker.sock"]))
           (keep #(when (path-exists? %) ["--bind" % %]) (writable-paths env))
           [[mode ws ws] (when (seq common) [mode common common])]
           (keep #(when (path-exists? %) ["--ro-bind" % %]) protected)
           ;; After the workspace bind, which could bring it back.
           [(when (path-dir? held) ["--tmpfs" held])]
           [["--bind" ob ob "--setenv" "ASK_OUTBOX" ob]
            ["--unsetenv" "DISPLAY"]
            ["--unsetenv" "WAYLAND_DISPLAY"]
            ["--unsetenv" "SSH_AUTH_SOCK"]
            ["--unsetenv" "DBUS_SESSION_BUS_ADDRESS"]
            ["--chdir" (or (:cwd ctx) (current-cwd)) "--"]
            (if offline (behind-bridge env outbox command) command)]))))

;; ---------------------------------------------------------------------------
;; JSON normalization

(defn normalize-accept-s [value]
  (when (and (number? value) (not (instance? Boolean value))
             (<= 0 value) (<= value 86400))
    value))

(def ^:private max-count 1000000000000)
(def ^:private max-kit-items 500)
(def ^:private max-kit-text 200)

(defn normalize-kit-checks [value]
  (when (and (sequential? value) (= 2 (count value))
             (every? #(and (integer? %) (<= 0 % max-count)) value))
    [(first value) (second value)]))

(defn normalize-kit-bounces [value]
  (when (and (integer? value) (not (neg? value)) (<= value 100))
    value))

(defn normalize-kit-ids [value]
  (vec (for [item (take max-kit-items value)
             :when (string? item)]
         (if (> (count item) max-kit-text)
           (subs item 0 max-kit-text)
           item))))

(defn normalize-kit-result [value]
  (when (map? value)
    (let [first-pair (normalize-kit-checks (get value "first"))
          first-tokens (usage/normalize (get value "first_tokens"))
          result (into (array-map)
                       (concat
                        (when (some? first-pair) [["first" first-pair]])
                        (when first-tokens [["first_tokens" first-tokens]])
                        (for [k ["bounced" "waived" "open" "not_run"]
                              :when (sequential? (get value k))]
                          [k (normalize-kit-ids (get value k))])))]
      (when (seq result) result))))

(defn normalize-work [value]
  (usage/normalize-work value))

;; ---------------------------------------------------------------------------
;; Outbox handling

(defn read-message
  "Read a bounded, regular, non-symlink outbox packet without changing it."
  [path]
  (try
    ;; NIO does not expose O_NONBLOCK. Check the opened descriptor, not the path.
    (let [{:keys [exit out]}
          (proc/run-process {:cmd ["perl" "-MFcntl=O_RDONLY,O_NOFOLLOW,O_NONBLOCK" "-e"
                                   "sysopen(my $fh, $ARGV[0], O_RDONLY | O_NOFOLLOW | O_NONBLOCK) or exit 1;
                                 -f $fh or exit 1;
                                 binmode($fh, ':raw') and binmode(STDOUT, ':raw') or exit 1;
                                 my $n = read($fh, my $packet, 100001);
                                 exit 1 unless defined($n) && $n <= 100000;
                                 print $packet or exit 1;"
                                   "--" (str path)]
                             :in :closed :out :bytes :err :discard}
                            nil)]
      (when (zero? exit) out))
    (catch IOException _ nil)))

(defn log-exit!
  "Record an unreported child exit into the state journal (best effort)."
  [ctx code]
  (let [env (:env ctx)
        at (long (now-seconds ctx))
        run-id (get env "ASK_RUN_ID" "")
        entry (cond-> (array-map "at" at
                                 "event" "exit"
                                 "name" (or (get env "ASK_NAME") "")
                                 "text" (str "exit " code " without report")
                                 "code" code)
                (state/valid-run-id? run-id) (assoc "run_id" run-id))]
    (state/append-jsonl! (state/history-path env) entry)
    entry))

(defn forward-report
  "Run ask --report with text; true on 0, false on 3, nil on failure."
  ([ctx text accept-s acceptance tokens]
   (forward-report ctx text accept-s acceptance tokens nil nil nil nil))
  ([ctx text accept-s acceptance tokens kit-checks kit-bounces]
   (forward-report ctx text accept-s acceptance tokens kit-checks kit-bounces nil nil))
  ([ctx text accept-s acceptance tokens kit-checks kit-bounces kit-result work]
   (let [ask (pjoin (:bin ctx) "ask")
         env (filtered-ask-env (:env ctx) accept-s acceptance tokens kit-checks kit-bounces kit-result work)]
     (try
       (let [exit (:exit (proc/run-process {:cmd [ask "--report"]
                                            :in text
                                            :out :inherit
                                            :err :inherit
                                            :env env}
                                           nil))]
         (case exit 0 true 3 false nil))
       (catch Exception _ nil)))))

(defn forward-checkin!
  "Hand a child's check-in to ask --checkin outside the sandbox (best effort)."
  [ctx text]
  (try
    (proc/run-process {:cmd [(pjoin (:bin ctx) "ask") "--checkin"] :in text
                       :out :discard :err :discard
                       :env (filtered-ask-env (:env ctx) nil nil nil)}
                      20000)
    (catch Exception _ nil)))

(defn forward-failure!
  "Hand a child's model error to ask --failure outside the sandbox. True when the
  task moved to another child, so this one owes no report."
  [ctx text]
  (try
    (zero? (:exit (proc/run-process {:cmd [(pjoin (:bin ctx) "ask") "--failure"] :in text
                                     :out :discard :err :discard
                                     :env (filtered-ask-env (:env ctx) nil nil nil)}
                                    120000)))
    (catch Exception _ false)))

(defn forward-request!
  "Validate and forward one outbox permission request. Returns its id or nil."
  [ctx workspace text]
  (let [env (:env ctx)
        {:keys [ok value]} (try-parse-json text)]
    (when (and ok (map? value))
      (let [ident (get value "id")]
        (when (and (string? ident) (re-matches #"req-[0-9-]+" ident))
          (let [parent (or (get env "ASK_PARENT") "")
                worker (or (get env "HC_TERMINAL_ID") "")
                request (-> value
                            (assoc "parent" parent)
                            (assoc "worker" worker)
                            (assoc "project" (str workspace)))
                target (pjoin (state/gate-requests-dir env) (str ident ".req.json"))]
            ;; A local-only child's command or path must not reach the parent.
            (when (private/env-on? env)
              (gate-io/write-decision! (state/gate-requests-dir env) ident "deny" "local-only: nothing is asked of the parent"))
            (when (and (not (private/env-on? env)) (pos? (count parent)) (not (path-exists? target)))
              (state/write-json! target request)
              (let [message (gate-io/perm-request-message request)
                    hc (or (get env "AGENT_GATE_HC") "hc")]
                (proc/run-process {:cmd [hc "send" parent message]
                                   :out :string :err :string
                                   :env env}
                                  nil))
              ident)))))))

(defn drop-request! [ctx ident]
  (gate-io/drop-request-files! (state/gate-requests-dir (:env ctx)) ident))

(defn- save-undelivered! [env packet]
  (let [recovery (state/undelivered-dir env)]
    (fs/create-dirs recovery)
    (when-not (fs/directory? recovery)
      (throw (IOException. "not a directory")))
    (let [p (fs/create-temp-file {:dir recovery :prefix "report-" :suffix ".json"})]
      (try
        (fs/set-posix-file-permissions (str p) "rw-------")
        (catch Exception _ nil))
      (fs/write-bytes (str p) packet)
      (str p))))

(defn retain-report!
  "Save the exact packet outside the child's writable outbox, then journal it."
  ([ctx packet original text accept-s acceptance tokens]
   (retain-report! ctx packet original text accept-s acceptance tokens nil nil nil nil))
  ([ctx packet original text accept-s acceptance tokens kit-checks kit-bounces]
   (retain-report! ctx packet original text accept-s acceptance tokens kit-checks kit-bounces nil nil))
  ([ctx packet original text accept-s acceptance tokens kit-checks kit-bounces kit-result work]
   (let [env (:env ctx)
         local? (private/env-on? env)
         saved (try
                 (if local?
                   (private/save! env (or (get env "ASK_NAME") "report") text)
                   (save-undelivered! env packet))
                 (catch Exception _
                   (eprintln (str "agent-sandbox: report forwarding failed; retaining " original))
                   ::failed))]
     (if (= saved ::failed)
       false
       (do
         (eprintln (str "agent-sandbox: report forwarding failed; saved to " saved))
         (let [found (re-find checks-pattern text)
               run-id (get env "ASK_RUN_ID" "")
               entry (cond-> (array-map "at" (long (now-seconds ctx))
                                        "event" "report"
                                        "name" (or (get env "ASK_NAME") "")
                                        "text" (if local? "" text)
                                        "delivered" false
                                        "report_path" saved)
                       found (assoc "checks" [(Long/parseLong (nth found 1))
                                              (Long/parseLong (nth found 2))])
                       (some? acceptance) (assoc "acceptance" (if local? (private/counts acceptance) acceptance))
                       (some? accept-s) (assoc "accept_s" accept-s)
                       tokens (assoc "tokens" tokens)
                       (some? kit-checks) (assoc "kit_checks" kit-checks)
                       (some? kit-bounces) (assoc "kit_bounces" kit-bounces)
                       (and kit-result (not local?)) (assoc "kit_result" kit-result)
                       (some? work) (assoc "work" work)
                       (state/valid-run-id? run-id) (assoc "run_id" run-id))]
           (state/append-jsonl! (state/history-path env) entry)
           true))))))

(defn relay!
  "One pass over outbox packets and expired permission requests."
  [ctx outbox workspace requests reported]
  (doseq [path (outbox-json-paths outbox)]
    (let [name (str (fs/file-name path))
          is-report (str/starts-with? name "report-")
          packet (when-not (and is-report (seq @reported))
                   (read-message path))
          keep-file?
          (if (nil? packet)
            false
            (let [text (decode-utf8 packet)]
              (cond
                is-report
                (let [{:keys [ok value]} (try-parse-json text)]
                  (if (and ok (map? value) (string? (get value "text")))
                    (let [report-text (get value "text")
                          accept-s (normalize-accept-s (get value "accept_s"))
                          acceptance (normalize-acceptance (get value "acceptance"))
                          tokens (usage/normalize (get value "tokens"))
                          kit-checks (normalize-kit-checks (get value "kit_checks"))
                          kit-bounces (normalize-kit-bounces (get value "kit_bounces"))
                          kit-result (normalize-kit-result (get value "kit_result"))
                          work (normalize-work (get value "work"))
                          delivered (forward-report ctx report-text accept-s acceptance tokens kit-checks kit-bounces kit-result work)]
                      (if (nil? delivered)
                        (if (retain-report! ctx packet path report-text accept-s acceptance tokens kit-checks kit-bounces kit-result work)
                          (do (swap! reported conj false) false)
                          true)
                        (do (swap! reported conj delivered) false)))
                    false))

                (str/starts-with? name "checkin-")
                (do (forward-checkin! ctx text) false)

                (str/starts-with? name "failure-")
                (do (when (forward-failure! ctx text) (swap! reported conj true)) false)

                :else
                (do
                  (when-let [ident (forward-request! ctx workspace text)]
                    (swap! requests assoc ident (now-seconds ctx)))
                  false))))]
      (when-not keep-file?
        (unlink-ignore path))))
  (doseq [[ident since] (vec @requests)]
    (when (> (- (now-seconds ctx) since) 150)
      (drop-request! ctx ident)
      (swap! requests dissoc ident))))

;; ---------------------------------------------------------------------------
;; Signals and CLI

(defn parse-args [argv]
  (let [argv (vec argv)]
    (when (and (seq argv)
               (= "--workspace" (first argv))
               (some #(= "--" %) argv))
      (let [split (first (keep-indexed (fn [i a] (when (= "--" a) i)) argv))]
        (when (and split (>= split 2))
          {:workspace (nth argv 1)
           :readonly (boolean (some #(= "--readonly" %) (subvec argv 0 split)))
           :offline (boolean (some #(= "--offline" %) (subvec argv 0 split)))
           :command (subvec argv (inc split))})))))

(defn run-cli!
  "Run the sandbox CLI; returns the process exit code."
  [argv options]
  (let [env (or (:env options) (into {} (System/getenv)))
        ctx (assoc options
                   :env env
                   :bin (or (:bin options) (state/tool-bin-dir))
                   :now-fn (or (:now-fn options) #(/ (System/currentTimeMillis) 1000.0)))]
    (if-let [{:keys [workspace readonly offline command]} (parse-args argv)]
      (let [ws (resolve-path workspace)
            bwrap (which-bwrap env)]
        (cond
          (home-refusal? ws env)
          (do (eprintln "agent-sandbox: refusing to make the home directory writable; start in a project") 1)

          (not bwrap)
          (do (eprintln "agent-sandbox: bwrap is not installed") 1)

          (not (fs/which "perl"))
          (do (eprintln "agent-sandbox: perl is not installed") 1)

          (and offline (not (proc/which-in env "socat")))
          (do (eprintln "agent-sandbox: socat is not installed, needed for --offline") 1)

          :else
          (supervise! ctx bwrap ws readonly offline command)))
      (do (eprintln usage) 1))))

(defn -main [& args]
  (let [code (run-cli! (vec args) {:env (into {} (System/getenv))
                                   :bin (state/tool-bin-dir)})]
    (.flush System/out)
    (.flush System/err)
    (System/exit (int code))))

(defn- eprintln [& xs]
  (binding [*out* *err*]
    (apply println xs)
    (flush)))

(defn- try-parse-json [s]
  (try {:ok true :value (parse-json s)}
       (catch Exception _ {:ok false :value nil})))

(defn- pjoin [& parts]
  (str (apply fs/path parts)))

(defn- current-cwd []
  (try (str (fs/canonicalize (fs/cwd)))
       (catch Exception _ (str (fs/cwd)))))

(defn- decode-utf8 [^bytes packet]
  (String. packet StandardCharsets/UTF_8))

(defn- now-seconds [ctx]
  (let [f (:now-fn ctx)]
    (if f (double (f)) (proc/now-seconds))))

(defn- filtered-ask-env
  ([env accept-s acceptance tokens]
   (filtered-ask-env env accept-s acceptance tokens nil nil nil nil))
  ([env accept-s acceptance tokens kit-checks kit-bounces]
   (filtered-ask-env env accept-s acceptance tokens kit-checks kit-bounces nil nil))
  ([env accept-s acceptance tokens kit-checks kit-bounces kit-result work]
   (let [clean (reduce dissoc env ["ASK_OUTBOX" "ASK_ACCEPT" "ASK_ACCEPT_S" "ASK_ACCEPTANCE" "ASK_TOKENS"
                                   "ASK_KIT" "ASK_KIT_DONE" "ASK_KIT_CHECKS" "ASK_KIT_BOUNCES"
                                   "ASK_KIT_RESULT" "ASK_KIT_SKILLS" "ASK_WORK"])]
     (cond-> (assoc clean "ASK_KIT_DONE" "1")
       (some? accept-s) (assoc "ASK_ACCEPT_S" (str accept-s))
       (some? acceptance) (assoc "ASK_ACCEPTANCE" (encode-compact-json acceptance))
       tokens (assoc "ASK_TOKENS" (encode-compact-json tokens))
       (some? kit-checks) (assoc "ASK_KIT_CHECKS" (encode-compact-json kit-checks))
       (some? kit-bounces) (assoc "ASK_KIT_BOUNCES" (str kit-bounces))
       (some? kit-result) (assoc "ASK_KIT_RESULT" (encode-compact-json kit-result))
       (some? work) (assoc "ASK_WORK" (encode-compact-json work))))))

(defn- list-outbox-entries [outbox]
  (try
    (->> (fs/list-dir (str outbox))
         (map str)
         sort
         vec)
    (catch Exception _ [])))

(defn- outbox-json-paths [outbox]
  (->> (list-outbox-entries outbox)
       (filter #(str/ends-with? (str (fs/file-name %)) ".json"))))

(defn- has-report-file? [outbox]
  (boolean
   (some (fn [path]
           (let [name (str (fs/file-name path))]
             (and (str/starts-with? name "report-") (str/ends-with? name ".json"))))
         (list-outbox-entries outbox))))

(defn- unlink-ignore [path]
  (try
    (let [p (fs/path (str path))]
      (when-not (and (fs/directory? p) (not (fs/sym-link? p)))
        (fs/delete-if-exists p)))
    (catch Exception _ nil)))

(defn- home-refusal? [workspace env]
  (let [w (str (fs/path workspace))
        home (fs/path (state/home env))]
    (or (= w (str home))
        (loop [p (.getParent home)]
          (if p
            (or (= w (str p)) (recur (.getParent p)))
            false)))))

(defn- install-signal! [name handler]
  (try
    (sun.misc.Signal/handle
     (sun.misc.Signal. ^String name)
     (reify sun.misc.SignalHandler
       (handle [_ sig]
         (handler sig))))
    (catch Throwable _ nil)))

(defn- delete-tree-ignore [dir]
  (try (fs/delete-tree (str dir)) (catch Exception _ nil)))

(defn- make-temp-dir [parent]
  (str (fs/create-temp-dir {:dir (str parent) :prefix "tmp"})))

(defn- make-cleanup
  "Idempotent teardown: log an unreported exit, drop the outbox and forget pending requests."
  [ctx env outbox child-proc requests reported]
  (let [cleaned (atom false)]
    (fn []
      (when (compare-and-set! cleaned false true)
        (let [p @child-proc]
          (when (and (empty? @reported) (seq (or (get env "ASK_NAME" "") "")))
            (log-exit! ctx (if (and p (not (.isAlive ^Process p))) (.exitValue ^Process p) "killed"))))
        (when (private/env-on? env)
          (secure-held-reports! env outbox))
        (when-not (has-report-file? outbox)
          (delete-tree-ignore outbox))
        (doseq [ident (vec (keys @requests))]
          (drop-request! ctx ident)))
      nil)))

(defn- secure-held-reports!
  "Move a local-only child's unrelayed reports out of the outbox. One that cannot be
  saved is left unreadable rather than lost."
  [env outbox]
  (doseq [path (outbox-json-paths outbox)
          :when (str/starts-with? (str (fs/file-name path)) "report-")]
    (try
      (let [text (get (parse-json (decode-utf8 (read-message path))) "text")
            child (or (get env "ASK_NAME") "report")
            child (if (path-exists? (private/report-path env child)) (str child ".unsent") child)]
        (private/save! env child (str text))
        (fs/delete path))
      (catch Exception _
        (try (fs/set-posix-file-permissions path "---------")
             (catch Exception _ (unlink-ignore path)))))))

(defn- exit-on-signal!
  "Run `cleanup` then exit with 128+signal when the named signal arrives."
  [name cleanup]
  (install-signal! name
                   (fn [sig]
                     (cleanup)
                     (System/exit (+ 128 (.getNumber ^sun.misc.Signal sig))))))

(defn- supervise!
  "Spawn bwrap and relay the child's requests until it exits; returns the child's exit code."
  [{:keys [env] :as ctx} bwrap workspace readonly offline command]
  (let [state-outbox (state/outbox-dir env)
        _ (fs/create-dirs state-outbox)
        ;; Before the mounts: a directory made later would show inside.
        _ (try (private/ensure-dir! env) (catch Exception _ nil))
        outbox (make-temp-dir state-outbox)
        requests (atom {})
        reported (atom [])
        child-proc (atom nil)
        cleanup (make-cleanup ctx env outbox child-proc requests reported)]
    (exit-on-signal! "HUP" cleanup)
    (exit-on-signal! "TERM" cleanup)
    (let [bridge (when offline (start-model-bridge! env outbox))
          argv (bwrap-argv ctx workspace readonly offline outbox command)
          child (:proc (bp/process {:cmd (into [bwrap] (rest argv))
                                    :in :inherit :out :inherit :err :inherit
                                    :env env}))]
      (reset! child-proc child)
      (install-signal! "INT" (fn [_] nil))
      (try
        (while (.isAlive ^Process child)
          (relay! ctx outbox workspace requests reported)
          (Thread/sleep 300))
        (relay! ctx outbox workspace requests reported)
        (.waitFor ^Process child)
        (finally
          (when bridge (bp/destroy-tree bridge))
          (cleanup))))))

(defn- start-model-bridge!
  "Outside the sandbox: hand connections on the outbox socket to llama.cpp, nothing else."
  [env outbox]
  (bp/process {:cmd ["socat" (str "UNIX-LISTEN:" (model-socket outbox) ",fork,mode=600")
                     (str "TCP:" (str/join ":" (model-address env)))]
               :in "" :out :discard :err :discard :env env :shutdown bp/destroy-tree}))
