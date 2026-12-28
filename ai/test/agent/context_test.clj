(ns agent.context-test
  (:require [agent.context :as context]
            [agent.handoff :as handoff]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private repo (str (fs/canonicalize ".")))
(def ^:private launcher (str (fs/path repo "ai/bin/agent-context")))
(def ^:private filtered-key #"^(ASK_|AGENT_|HC_|OMP_|CLAUDE_|XDG_|GIT_)")
(def ^:private dropped-keys #{"OSTYPE" "SSH_TTY" "SSH_CONNECTION" "DISPLAY"
                              "WAYLAND_DISPLAY" "TMPDIR" "PWD"})

(declare new-root run-context system-message read-state parse-out additional-context
         base-env init-git! prompt await-process content-line handoff-id confirm-cleanup)

(deftest stop-thresholds-and-transcript
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)
          transcript (fs/path root "t.jsonl")
          transcript2 (fs/path root "t2.jsonl")]
      (spit (str transcript)
            "{\"message\":{\"usage\":{\"input_tokens\":5,\"cache_read_input_tokens\":120000}}}\n")
      (spit (str transcript2)
            (str "{\"message\":{\"usage\":{\"input_tokens\":5,\"cache_read_input_tokens\":120000}}}\n"
                 "{\"message\":{\"usage\":{\"input_tokens\":140000,\"output_tokens\":true,\"cache_read_input_tokens\":\"50000\"}}}\n"
                 "{\"message\":{\"usage\":{\"input_tokens\":499000}},\"isSidechain\":true}\n"
                 "not json\n"))
      (let [event (json/generate-string {"hook_event_name" "Stop"
                                         "session_id" "s"
                                         "transcript_path" (str transcript)})
            r1 (run-context root root [] event {})
            r2 (run-context root root [] event {})]
        (is (zero? (:exit r1)))
        (is (str/includes? (system-message r1) "Context is ~120k tokens"))
        (is (str/includes? (system-message r1) "Start a new session after this task"))
        (is (= "" (:out r2)))
        (is (= {"told" 1} (read-state root "s"))))
      (doseq [[session tokens] [["ts2-bool" true] ["ts2-text" "150000"] ["ts2-zero" 0]]]
        (let [event (json/generate-string {"hook_event_name" "Stop"
                                           "session_id" session
                                           "tokens" tokens
                                           "transcript_path" (str transcript2)})
              r (run-context root root [] event {})]
          (is (str/includes? (system-message r) "Context is ~140k tokens"))))
      (let [event (json/generate-string {"hook_event_name" "Stop"
                                         "session_id" "u"
                                         "tokens" 160000})
            r1 (run-context root root [] event {})
            r2 (run-context root root [] event {})]
        (is (str/includes? (system-message r1) "Context is ~160k tokens"))
        (is (str/includes? (system-message r1) "Start a new session now"))
        (is (str/includes? (system-message r2) "Start a new session now"))
        (is (= {"told" 2} (read-state root "u"))))
      (let [warn-event (json/generate-string {"hook_event_name" "Stop"
                                              "session_id" "w"
                                              "tokens" 999})
            urgent-event (json/generate-string {"hook_event_name" "Stop"
                                                "session_id" "w2"
                                                "tokens" 1000})
            rw (run-context root root [] warn-event {"AGENT_CONTEXT_WARN" "10" "AGENT_CONTEXT_URGENT" "1000"})
            ru (run-context root root [] urgent-event {"AGENT_CONTEXT_WARN" "10" "AGENT_CONTEXT_URGENT" "1000"})]
        (is (str/includes? (system-message rw) "~1k tokens"))
        (is (str/includes? (system-message rw) "Start a new session after this task"))
        (is (str/includes? (system-message ru) "Start a new session now")))
      (let [r (run-context root root ["bogus"] "not json" {"ASK_PARENT" "1"})]
        (is (zero? (:exit r)))
        (is (= "" (:out r)))
        (is (= "" (:err r))))
      (is (= 42 (context/threshold {"AGENT_CONTEXT_WARN" "42"} "AGENT_CONTEXT_WARN" 100000)))
      (is (= 1000 (context/threshold {"AGENT_CONTEXT_WARN" " 1_000 "} "AGENT_CONTEXT_WARN" 100000)))
      (is (= 100000 (context/threshold {"AGENT_CONTEXT_WARN" "nope"} "AGENT_CONTEXT_WARN" 100000)))
      (is (= 100000 (context/threshold {} "AGENT_CONTEXT_WARN" 100000)))
      (is (= 1 (context/level-of {"AGENT_CONTEXT_WARN" "50" "AGENT_CONTEXT_URGENT" "100"} 75)))
      (is (= 2 (context/level-of {"AGENT_CONTEXT_WARN" "50" "AGENT_CONTEXT_URGENT" "100"} 100)))
      (is (= 0 (context/level-of {} 99999)))
      (is (= 1 (context/level-of {} 100000)))
      (is (= 2 (context/level-of {} 150000)))
      (is (= "" (:out (run-context root root ["bogus"] "" {}))))
      (is (str/includes? (:err (run-context root root ["bogus"] "" {})) "Session habits")))))

(deftest posttool-delegate-and-ignore
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)
          event (json/generate-string {"hook_event_name" "PostToolUse" "tool_name" "ExitPlanMode"})]
      (let [r (run-context root root [] event {"HC_TERMINAL_ID" "t"})]
        (is (zero? (:exit r)))
        (is (= "PostToolUse" (get-in (parse-out r) ["hookSpecificOutput" "hookEventName"])))
        (is (str/includes? (additional-context r) "ask auto --spec <file>")))
      (is (= "" (:out (run-context root root [] event {}))))
      (let [other (json/generate-string {"hook_event_name" "PostToolUse" "tool_name" "Read"})]
        (is (= "" (:out (run-context root root [] other {"HC_TERMINAL_ID" "t"})))))
      (let [pre (json/generate-string {"hook_event_name" "PreToolUse"})]
        (is (= "" (:out (run-context root root [] pre {})))))
      (let [bad (run-context root root [] "{bad json" {})]
        (is (= 1 (:exit bad)))
        (is (str/starts-with? (:err bad) "agent-context: "))))))

(deftest handoff-project-discovery
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)
          env (base-env root)
          frontend (fs/path root "frontend")
          backend (fs/path root "backend")
          handoff-dir (fs/path root ".agents" "handoff")]
      (init-git! env root)
      (fs/create-dirs (fs/path frontend "src"))
      (fs/create-dirs backend)
      (fs/create-dirs handoff-dir)
      (spit (str (fs/path handoff-dir "implement-1234.md")) "# Report from implement-1234\n")
      (is (= "" (:out (prompt root root "empty" 1))))
      (is (str/starts-with? (:out (run-context root root ["handoff"] "" {}))
                            "No matching pending handoffs in this project."))
      (let [r1 (prompt root root "urgent" 160000)
            r2 (prompt root root "urgent" 160000)]
        (is (str/includes? (additional-context r1) "agent-context save <task-slug>"))
        (is (str/includes? (additional-context r2) "agent-context save <task-slug>")))
      (let [old (fs/path handoff-dir "session.md")]
        (spit (str old) "# Migrate billing\n")
        (fs/set-last-modified-time old 1577836800000)
        (let [r1 (prompt root frontend "one" 1)
              r2 (prompt root frontend "one" 1)]
          (is (str/includes? (additional-context r1)
                             "Default for an unspecified continuation: ../.agents/handoff/session.md"))
          (is (str/includes? (additional-context r1) "Migrate billing"))
          (is (= "" (:out r2))))
        (fs/delete old))
      (let [p1 (proc/process {:cmd [launcher "save" "login"]
                              :dir (str frontend)
                              :env (base-env root)
                              :in "# Login screen\nFix focus trap"
                              :out :string
                              :err :string})
            p2 (proc/process {:cmd [launcher "save" "login"]
                              :dir (str backend)
                              :env (base-env root)
                              :in "# Login API\nRefresh cookie"
                              :out :string
                              :err :string})
            ui (await-process p1)
            api (await-process p2)
            ui-rel (content-line ui)
            api-rel (content-line api)
            ui-path (fs/real-path (fs/path frontend ui-rel))
            api-path (fs/real-path (fs/path backend api-rel))]
        (is (zero? (:exit ui)))
        (is (zero? (:exit api)))
        (is (not= ui-rel api-rel))
        (is (= "# Login screen\nFix focus trap\n\nFolder: frontend\n" (slurp (str ui-path))))
        (is (= "# Login API\nRefresh cookie\n\nFolder: backend\n" (slurp (str api-path))))
        (testing "a save refreshes the index"
          (is (str/includes? (slurp (str (fs/path root ".agents" "INDEX.md"))) "— Login ")))
        (let [both (prompt root root "both" 1)
              near (prompt root (fs/path frontend "src") "near" 1)
              search (run-context root frontend ["handoff" "LOGIN" "cookie"] "" {})
              focus (run-context root root ["handoff" "FoCuS trap"] "" {})
              absent (run-context root root ["handoff" "absent"] "" {})]
          (is (str/includes? (additional-context both) "Pending handoffs: 2"))
          (is (str/includes? (additional-context both) "Login screen"))
          (is (str/includes? (additional-context both) "Login API"))
          (is (not (str/includes? (additional-context both) "Default for an unspecified")))
          (is (not (str/includes? (additional-context both) "Refresh cookie")))
          (is (str/includes? (additional-context near)
                             (str "Default for an unspecified continuation: ../../.agents/handoff/"
                                  (fs/file-name ui-path) " — Login screen [frontend]")))
          (is (str/includes? (additional-context near) "Login API"))
          (is (str/includes? (:out search) "Login API"))
          (is (not (str/includes? (:out search) "Login screen")))
          (is (str/includes? (:out focus) "Login screen"))
          (is (str/includes? (:out absent) "No matching pending handoffs")))
        (let [nested (fs/path frontend "nested")]
          (fs/create-dirs nested)
          (init-git! env nested)
          (is (= "" (:out (prompt root nested "nested" 1)))))
        (let [bad (run-context root root ["save" "../outside"] "bad" {})]
          (is (not (zero? (:exit bad))))
          (is (str/includes? (:err bad) "Use a lowercase task slug")))
        (fs/delete api-path)
        (let [remaining (prompt root root "remaining" 1)]
          (is (str/includes? (additional-context remaining)
                             (str "Default for an unspecified continuation: .agents/handoff/"
                                  (fs/file-name ui-path))))
          (is (str/includes? (additional-context remaining) "Login screen")))
        (let [profile (run-context root frontend ["save" "profile"] "# Edit profile" {})]
          (is (zero? (:exit profile)))
          (let [ambiguous (prompt root frontend "ambiguous" 1)]
            (is (str/includes? (additional-context ambiguous) "ask which task"))
            (is (not (str/includes? (additional-context ambiguous)
                                    "Default for an unspecified continuation")))))))))

(deftest mark-review-cleanup
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)
          env (base-env root)
          frontend (fs/path root "frontend")
          handoff-dir (fs/path root ".agents" "handoff")]
      (init-git! env root)
      (fs/create-dirs frontend)
      (fs/create-dirs handoff-dir)
      (spit (str (fs/path handoff-dir "implement-1234.md")) "# Report from implement-1234\nsummary\n")
      (let [ui-save (run-context root frontend ["save" "ui"] "# Login screen\nFix focus trap" {})
            profile-save (run-context root frontend ["save" "profile"] "# Edit profile" {})
            ui-rel (content-line ui-save)
            ui-path (fs/real-path (fs/path frontend ui-rel))
            original-bytes (fs/read-all-bytes ui-path)
            id (handoff-id ui-path)
            profile-path (fs/real-path (fs/path frontend (content-line profile-save)))]
        (is (zero? (:exit ui-save)))
        (is (zero? (:exit profile-save)))
        (is (re-matches #"\.\./\.agents/handoff/ui-[0-9a-f]{12}\.md" ui-rel))
        (is (re-matches #"[0-9a-f]{12}" id))
        (is (str/includes? (:err (run-context root root ["mark" id "stale"] "" {})) "A reason is required for stale"))
        (is (str/includes? (:err (run-context root root ["mark" id "invalid"] "" {})) "A reason is required for invalid"))
        (is (str/includes? (:err (run-context root root ["mark" id "unknown"] "" {})) "Expected pending, done, stale or invalid"))
        (is (= 1 (:exit (run-context root root ["mark" "implement-1234" "done"] "" {}))))
        (let [marked (run-context root root ["mark" id "stale" "API changed"] "" {})]
          (is (zero? (:exit marked)))
          (is (= (str "stale: .agents/handoff/" (fs/file-name ui-path)) (content-line marked)))
          (let [after (slurp (str ui-path))]
            (is (str/starts-with? after (String. ^bytes original-bytes "UTF-8")))
            (is (re-find #"\n\nHandoff status: stale [0-9]{10} API changed\n$" after))))
        (let [flagged (prompt root root "flagged" 1)]
          (is (str/includes? (additional-context flagged)
                             (str "Default for an unspecified continuation: .agents/handoff/"
                                  (fs/file-name profile-path))))
          (is (str/includes? (additional-context flagged) "Edit profile"))
          (is (not (str/includes? (additional-context flagged) "Login screen"))))
        (is (str/starts-with? (:out (run-context root root ["handoff" "login"] "" {}))
                              "No matching pending handoffs"))
        (let [review (:out (run-context root root ["review"] "" {}))]
          (is (re-find #"\[stale [0-9]{4}-[0-9]{2}-[0-9]{2}\] \.agents/handoff/ui-[0-9a-f]{12}\.md — Login screen — API changed" review))
          (is (str/includes? review (str "[pending] .agents/handoff/" (fs/file-name profile-path) " — Edit profile")))
          (is (not (str/includes? review "Report from"))))
        (is (= "Nothing eligible for deletion.\n"
               (:out (run-context root root ["cleanup"] "" {}))))
        (let [restored (run-context root root ["mark" (str ui-path) "pending"] "" {})]
          (is (zero? (:exit restored)))
          (is (= (str "pending: .agents/handoff/" (fs/file-name ui-path)) (content-line restored)))
          (is (= (seq original-bytes) (seq (fs/read-all-bytes ui-path)))))
        (is (str/includes? (:out (run-context root root ["handoff" "login"] "" {})) "Login screen"))
        (fs/set-last-modified-time ui-path 1577836800000)
        (is (zero? (:exit (run-context root root ["mark" id "done"] "" {}))))
        (fs/set-last-modified-time ui-path 1577836800000)
        (is (= "Nothing eligible for deletion.\n"
               (:out (run-context root root ["cleanup"] "" {}))))
        (let [old-save (run-context root root ["save" "old"] "# Retired feature" {})
              old-path (fs/real-path (fs/path root (content-line old-save)))]
          (is (zero? (:exit (run-context root root ["mark" (str old-path) "done"] "" {}))))
          (let [content (str/replace (slurp (str old-path))
                                     #"(?m)^Handoff status: done .*$"
                                     "Handoff status: done 1600000000")]
            (spit (str old-path) content))
          (is (zero? (:exit (run-context root root ["mark" (str old-path) "done"] "" {}))))
          (is (str/includes? (slurp (str old-path)) "Handoff status: done 1600000000"))
          (let [dup-save (run-context root root ["save" "duplicate"] "# Duplicate task" {})
                dup-path (fs/real-path (fs/path root (content-line dup-save)))
                stale-save (run-context root root ["save" "investigate"] "# Recheck" {})]
            (is (zero? (:exit (run-context root root ["mark" (str dup-path) "invalid" "Already covered"] "" {}))))
            (is (zero? (:exit (run-context root root ["mark"
                                                      (str (fs/real-path (fs/path root (content-line stale-save))))
                                                      "stale" "Needs review"] "" {}))))
            (let [preview (:out (run-context root root ["cleanup"] "DELETE\n" {}))]
              (is (str/includes? preview "Retired feature"))
              (is (str/includes? preview "Already covered"))
              (is (str/includes? preview "Preview only. Run `agent-context cleanup` in a terminal to confirm deletion."))
              (is (not (str/includes? preview "Login screen")))
              (is (not (str/includes? preview "Recheck")))
              (is (not (str/includes? preview "Edit profile"))))
            (is (fs/exists? old-path))
            (is (fs/exists? dup-path))
            (is (str/includes? (confirm-cleanup root (constantly "no")) "Cancelled."))
            (is (fs/exists? old-path))
            (let [confirmed (confirm-cleanup root (fn []
                                                    (with-out-str (handoff/mark-note root root (str dup-path) "pending" ""))
                                                    "DELETE"))]
              (is (str/includes? confirmed "Skipped 1 changed or missing handoff(s).")))
            (is (not (fs/exists? old-path)))
            (is (fs/exists? ui-path))
            (is (fs/exists? dup-path))
            (is (str/includes? (slurp (str dup-path)) "# Duplicate task"))
            (is (str/includes? (:out (run-context root root ["handoff"] "" {})) "Duplicate task"))
            (is (= "Nothing eligible for deletion.\n"
                   (:out (run-context root root ["cleanup"] "" {}))))))))))

(deftest empty-project-commands
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)]
      (is (= "No handoffs in this project.\n" (:out (run-context root root ["review"] "" {}))))
      (is (= "Nothing eligible for deletion.\n" (:out (run-context root root ["cleanup"] "" {})))))))

(defn- await-process [p]
  (let [r (deref p 20000 ::timeout)]
    (if (= r ::timeout)
      (do
        (proc/destroy-tree p {:force true})
        (throw (ex-info "command timed out" {})))
      (select-keys r [:exit :out :err]))))

(defn- run-proc [cmd {:keys [dir env stdin]}]
  (await-process
   (proc/process {:cmd (vec cmd)
                  :dir (str dir)
                  :env env
                  :in (or stdin "")
                  :out :string
                  :err :string})))

(defn- base-env [root]
  (let [inherited (into {} (remove (fn [[k _]]
                                     (or (re-find filtered-key k)
                                         (contains? dropped-keys k)))
                                   (System/getenv)))]
    (merge inherited
           {"HOME" root
            "TMPDIR" (str (fs/path root "tmp"))
            "XDG_STATE_HOME" (str (fs/path root "state"))
            "XDG_CONFIG_HOME" (str (fs/path root "config"))
            "PATH" (str (fs/path root "bin") ":" (get inherited "PATH" ""))})))

(defn- new-root [base]
  (let [root (str (fs/real-path base))]
    (fs/create-dirs (fs/path root "tmp"))
    (fs/create-dirs (fs/path root "bin"))
    root))

(defn- run-context
  ([root dir args stdin] (run-context root dir args stdin {}))
  ([root dir args stdin env]
   (run-proc (into [launcher] args)
             {:dir dir
              :env (merge (base-env root) env)
              :stdin stdin})))

(defn- parse-out [res]
  (when-not (str/blank? (:out res))
    (json/parse-string (:out res))))

(defn- additional-context [res]
  (or (get-in (parse-out res) ["hookSpecificOutput" "additionalContext"]) ""))

(defn- system-message [res]
  (or (get (parse-out res) "systemMessage") ""))

(defn- prompt-event [dir session tokens]
  (json/generate-string {"hook_event_name" "UserPromptSubmit"
                         "session_id" session
                         "tokens" tokens
                         "cwd" (str dir)
                         "prompt" "continue with the handoff"}))

(defn- prompt [root dir session tokens]
  (run-context root dir [] (prompt-event dir session tokens) {"HC_TERMINAL_ID" "t"}))

(defn- content-line [res]
  (str/trim (:out res)))

(defn- state-file [root session]
  (fs/path root "state" "agents" "context" (str session ".json")))

(defn- read-state [root session]
  (json/parse-string (slurp (str (state-file root session)))))

(defn- handoff-id [path]
  (let [stem (str/replace (str (fs/file-name path)) #"\.md$" "")]
    (subs stem (- (count stem) 12))))

(defn- init-git! [env dir]
  (let [{:keys [exit err]} (run-proc ["git" "init" "-q"] {:dir dir :env env :stdin ""})]
    (when-not (zero? exit)
      (throw (ex-info "git init failed" {:dir dir :err err})))))

(defn- confirm-cleanup [root read-answer]
  (with-out-str
    (with-redefs-fn {#'handoff/tty? (constantly true) #'clojure.core/read-line read-answer}
      #(handoff/review root root true))))
