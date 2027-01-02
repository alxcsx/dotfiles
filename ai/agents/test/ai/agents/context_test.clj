(ns ai.agents.context-test
  "Hook state is session-local; handoff saves, marks and cleanup must not lose notes."
  (:require [ai.agents.context :as context]
            [ai.agents.handoff :as handoff]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file FileAlreadyExistsException Files]
           [java.nio.file.attribute PosixFilePermissions]))

(declare start-context git-root! state-env prompt! add-note! permissions
         refused! index-line interactive-cleanup)

(deftest stop-warnings-use-real-transcripts-and-persist-per-session
  (fs/with-temp-dir [root {}]
    (let [env (assoc (state-env root) "AGENT_CONTEXT_WARN" " 100_000 " "AGENT_CONTEXT_URGENT" "bad")
          transcript (fs/path root "transcript.jsonl")
          stop! (fn [session tokens]
                  (get (context/answer env {"hook_event_name" "Stop" "session_id" session
                                            "tokens" tokens "transcript_path" (str transcript)}) "systemMessage"))]
      (spit (str transcript)
            (str "{\"message\":{\"usage\":{\"input_tokens\":120000}}}\n"
                 "{\"message\":{\"usage\":{\"input_tokens\":10000,\"cache_read_input_tokens\":80000,"
                 "\"cache_creation_input_tokens\":7000,\"output_tokens\":3000}}}\n"
                 "{\"message\":{\"usage\":{\"input_tokens\":499000}},\"isSidechain\":true}\n"
                 "not json\n"))
      (doseq [[session tokens] [["bool" true] ["text" "150000"] ["zero" 0]]]
        (is (re-find #"~100k tokens.*after this task" (or (stop! session tokens) "")))
        (is (nil? (stop! session tokens))))
      (is (nil? (stop! "zero" 99999)))
      (is (some? (stop! "zero" 100000)) "a drop below warn rearms the warning")
      (dotimes [_ 2]
        (is (re-find #"~150k tokens.*now" (or (stop! "zero" 150000) "")))))))

(deftest linked-session-state-is-updated-without-replacing-the-link
  (fs/with-temp-dir [root {}]
    (is (= "No handoffs in this project.\n" (with-out-str (handoff/review root root false))))
    (is (= "Nothing eligible for deletion.\n" (with-out-str (handoff/review root root true))))
    (let [env (state-env root)
          dir (fs/create-dirs (state/context-dir env))
          target (fs/path root "shared.json")
          link (fs/path dir "wrapped.json")]
      (spit (str target) "{\"asked\":2}")
      (fs/create-sym-link link target)
      (context/answer env {"hook_event_name" "Stop" "session_id" "../wrapped" "tokens" 100000})
      (is (fs/sym-link? link))
      (is (= {"asked" 2 "told" 1} (state/read-json (str target)))))))

(deftest hook-command-json-and-parent-refusal
  (fs/with-temp-dir [root {}]
    (let [approved {"hook_event_name" "PostToolUse" "tool_name" "ExitPlanMode"}
          {:keys [exit out]} @(start-context root root [] (json/generate-string approved) {"HC_TERMINAL_ID" "t"})]
      (is (zero? exit))
      (let [result (get (json/parse-string out) "hookSpecificOutput")]
        (is (= "PostToolUse" (get result "hookEventName")))
        (is (str/includes? (get result "additionalContext" "") "ask auto --spec <file>")))
      (doseq [[env event] [[{} approved]
                           [{"HC_TERMINAL_ID" "t"} (assoc approved "tool_name" "Read")]
                           [{} {"hook_event_name" "PreToolUse"}]]]
        (is (= {} (context/answer (merge (state-env root) env) event))))
      (let [bad @(start-context root root [] "{bad json" {})
            ignored @(start-context root root ["bogus"] "not json" {"ASK_PARENT" "1"})]
        (is (= [1 ""] ((juxt :exit :out) bad)))
        (is (= [0 "" ""] ((juxt :exit :out :err) ignored))))
      (is (str/includes? (:err @(start-context root root ["bogus"] "" {})) "Session habits")))))

(deftest same-topic-saves-and-project-scoped-discovery
  (fs/with-temp-dir [base {}]
    (let [root (git-root! (fs/real-path base))
          frontend (fs/create-dirs (fs/path root "frontend"))
          src (fs/create-dirs (fs/path frontend "src"))
          backend (fs/create-dirs (fs/path root "backend"))
          env (state-env root)
          _ (add-note! root "implement" "# Report from implement-1234\nsummary\n")
          _ (add-note! root "empty" " \n")]
      (is (nil? (prompt! env root "empty" 1)))
      (let [ui (start-context root frontend ["save" "login"] "# Login screen\nFix focus trap" {})
            api (start-context root backend ["save" "login"] "# Login API\nRefresh cookie" {})
            [saved-ui saved-api] [@ui @api]
            ui-path (fs/path frontend (str/trim (:out saved-ui)))
            api-path (fs/path backend (str/trim (:out saved-api)))
            both (prompt! env root "tie" 1)
            near (prompt! env src "near" 1)
            search @(start-context root frontend ["handoff" "LOGIN" "cookie"] "" {})]
        (is (= [0 0 0] (mapv :exit [saved-ui saved-api search])))
        (is (= "# Login screen\nFix focus trap\n\nFolder: frontend\n" (slurp (str ui-path))))
        (is (= "# Login API\nRefresh cookie\n\nFolder: backend\n" (slurp (str api-path))))
        (is (= "rw-------" (permissions ui-path)))
        (is (some? (index-line root ui-path)))
        (is (re-find #"(?s)Pending handoffs: 2.*ask which task" (or both "")))
        (is (not (re-find #"Default for|Refresh cookie|Fix focus trap" (or both ""))))
        (is (str/includes? (or near "")
                           (str "Default for an unspecified continuation: ../../.agents/handoff/"
                                (fs/file-name ui-path) " — Login screen [frontend]")))
        (is (str/includes? (or near "") "Login API"))
        (is (not (str/includes? (or near "") "ask which task")))
        (is (nil? (prompt! env src "near" 1)))
        (is (= ["Login API"] (re-seq #"Login API|Login screen" (:out search))))
        (is (nil? (prompt! env (git-root! (fs/create-dirs (fs/path frontend "nested"))) "nested" 1)))
        (add-note! root "profile" "# Edit profile\n\nFolder: frontend\n")
        (is (re-find #"ask which task" (or (prompt! env frontend "same-scope" 1) "")))
        (dotimes [_ 2]
          (is (str/includes? (or (prompt! env backend "urgent" 160000) "") "agent-context save <task-slug>")))
        (dotimes [i 2] (add-note! root (str "extra" (inc i)) (str "# Extra " (inc i) "\n")))
        (let [five (or (prompt! env root "five" 1) "")]
          (is (str/includes? five "Pending handoffs: 5"))
          (is (every? #(str/includes? five %) ["Extra 1" "Extra 2" "Edit profile" "Login screen" "Login API"]))
          (is (not (str/includes? five "Run `agent-context handoff`")))
          (is (= 5 (count (re-seq #"(?m)^- " (or (:out @(start-context root root ["handoff"] "" {})) ""))))))))))

(deftest save-refuses-collisions-invalid-input-and-links-outside-the-project
  (fs/with-temp-dir [base {}]
    (let [root (str (fs/create-dirs (fs/path base "project")))
          outside (fs/create-dirs (fs/path base "project-neighbor"))
          original "# First draft\nDon't replace me.\n"
          note (add-note! root "login-aaaaaaaaaaaa" original)
          dir (fs/parent note)]
      (testing "a forced filename collision keeps the existing content and leaves no temp files"
        (with-redefs-fn {#'handoff/random-hex (constantly "aaaaaaaaaaaa")}
          #(binding [*in* (java.io.StringReader. "# Second draft")]
             (is (thrown? FileAlreadyExistsException (handoff/save-handoff root "login")))))
        (is (= original (slurp (str note))))
        (is (= [note] (vec (fs/list-dir dir)))))
      (doseq [[slug body] [["../outside" "# Traversal"] ["empty" " \n"]]]
        (binding [*in* (java.io.StringReader. body)]
          (is (refused! #(handoff/save-handoff root slug)))))
      (testing "neither linked files nor a linked handoff directory are discoverable or writable"
        (let [external-note (fs/path outside "private.md")]
          (spit (str external-note) "# Private note\n")
          (fs/create-sym-link (fs/path dir "linked.md") external-note)
          (is (= [(str note)] (mapv :path (handoff/notes root root))))
          (let [other (str (fs/create-dirs (fs/path base "separate")))
                agents (fs/create-dirs (fs/path other ".agents"))]
            (fs/create-sym-link (fs/path agents "handoff") outside)
            (is (empty? (handoff/notes other other)))
            (binding [*in* (java.io.StringReader. "# Should stay inside")]
              (is (refused! #(handoff/save-handoff other "escape"))))
            (is (= [external-note] (vec (fs/list-dir outside))))))))))

(deftest a-project-reached-through-a-symlink-saves-and-lists-its-notes
  (fs/with-temp-dir [base {}]
    (let [real (fs/create-dirs (fs/path base "real"))
          root (str (fs/create-sym-link (fs/path base "link") real))]
      (binding [*in* (java.io.StringReader. "# Linked project")]
        (is (not (refused! #(with-out-str (handoff/save-handoff root "linked"))))))
      (is (= 1 (count (handoff/notes root root)))))))

(deftest mark-refuses-ambiguous-or-invalid-updates-and-restores-exact-bytes
  (fs/with-temp-dir [base {}]
    (let [root (git-root! (fs/real-path base))
          nested (str (fs/create-dirs (fs/path root "work")))
          id "ad0123456789"
          name (str "ui-" id)
          body "# Login écran\r\nFix focus trap.\r\n"
          path (add-note! root name body)
          duplicate (add-note! nested name "# Unrelated note\n")
          report (add-note! root "implement" "# Report from implement\n")]
      (doseq [[key status reason] [[id "done" ""] [name "stale" ""] [(str path) "invalid" ""]
                                   [(str path) "unknown" ""] [(str path) "pending" "why"]
                                   ["implement" "done" ""]]]
        (is (refused! #(handoff/mark-note nested root key status reason)) (pr-str [key status reason])))
      (is (= [body "# Unrelated note\n" "# Report from implement\n"]
             (mapv #(slurp (str %)) [path duplicate report])))
      (let [marked @(start-context root root ["mark" id "stale" "API" "  changé"] "" {})
            review (with-out-str (handoff/review root root false))]
        (is (= 0 (:exit marked)))
        (is (str/starts-with? (slurp (str path)) body))
        (is (= "rw-------" (permissions path)))
        (is (str/includes? (or (index-line root path) "") ", stale)"))
        (is (re-find #"\[stale [0-9]{4}-[0-9]{2}-[0-9]{2}\].*Login écran — API changé" review))
        (is (not (str/includes? review "Report from")))
        (is (empty? (handoff/handoffs root ["login"]))))
      (with-out-str (handoff/mark-note root root (str path) "pending" ""))
      (is (= body (slurp (str path))))
      (is (= 1 (count (handoff/handoffs root ["focus"])))))))

(deftest cleanup-deletes-only-unchanged-eligible-notes-after-terminal-confirmation
  (fs/with-temp-dir [base {}]
    (let [root (str (fs/real-path base))
          old-body "# Retired feature\n\nHandoff status: done 1600000000\n"
          old (add-note! root "retired" old-body)
          amended (add-note! root "amended" "# Draft\n\nHandoff status: invalid 1600000000 Duplicate\n")
          restored (add-note! root "restored" "# Keep this\n\nHandoff status: invalid 1600000000 Duplicate\n")
          stale (add-note! root "stale" "# Recheck\n\nHandoff status: stale 1600000000 Needs review\n")
          fresh (add-note! root "fresh" "# Recent work\n")
          pending (add-note! root "pending" "# Active work\n")
          amended-body "# Corrected draft\n\nHandoff status: invalid 1600000000 Duplicate\n"]
      (with-out-str
        (handoff/mark-note root root (str old) "done" "")
        (handoff/mark-note root root (str fresh) "done" ""))
      (is (= old-body (slurp (str old))) "re-marking done must not postpone cleanup")
      (let [{:keys [exit out]} @(start-context root root ["cleanup"] "DELETE\n" {})]
        (is (zero? exit))
        (is (= ["Draft" "Keep this" "Retired feature"] (re-seq #"Draft|Keep this|Retired feature|Recheck|Recent work|Active work" out)))
        (is (every? fs/exists? [old amended restored]) "piped DELETE cannot confirm cleanup"))
      (interactive-cleanup root (constantly "DELETE") #(= % 0))
      (is (every? fs/exists? [old amended restored]) "stdout must also be a terminal")
      (interactive-cleanup root (constantly "delete"))
      (is (every? fs/exists? [old amended restored]) "confirmation must be exact")
      (interactive-cleanup root (fn []
                                  (spit (str amended) amended-body)
                                  (with-out-str (handoff/mark-note root root (str restored) "pending" ""))
                                  (add-note! root "new" "# New note\n\nHandoff status: invalid 1600000000 Duplicate\n")
                                  "DELETE"))
      (is (not (fs/exists? old)))
      (is (every? fs/exists? [fresh pending amended restored stale (fs/path (fs/parent old) "new.md")]))
      (is (= [amended-body "# Keep this"] (mapv #(slurp (str %)) [amended restored]))))))

(defn- state-env [root]
  {"HOME" (str root) "XDG_STATE_HOME" (str (fs/path root "state"))})

(defn- start-context [root cwd args input env]
  (let [inherited (into {} (remove (fn [[k _]] (re-find #"^(ASK_|AGENT_|HC_|OMP_|CLAUDE_|XDG_|GIT_)" k)))
                        (System/getenv))]
    (proc/process {:cmd (into [(str (fs/absolutize "ai/agents/bin/agent-context"))] args)
                   :dir (str cwd)
                   :env (merge inherited (state-env root) env)
                   :in input :out :string :err :string})))

(defn- git-root! [dir]
  (proc/shell {:dir (str dir) :out :string :err :string} "git" "init" "-q")
  (str dir))

(defn- prompt! [env dir session tokens]
  (get-in (context/answer env {"hook_event_name" "UserPromptSubmit" "session_id" session
                               "tokens" tokens "cwd" (str dir)}) ["hookSpecificOutput" "additionalContext"]))

(defn- add-note! [root name contents]
  (let [dir (fs/create-dirs (fs/path root ".agents" "handoff"))
        path (fs/path dir (str name ".md"))]
    (spit (str path) contents)
    path))

(defn- permissions [path]
  (PosixFilePermissions/toString (Files/getPosixFilePermissions path (make-array java.nio.file.LinkOption 0))))

(defn- refused! [f]
  (with-redefs [handoff/die (fn [msg] (throw (ex-info msg {::refused true})))]
    (try (f) false
         (catch clojure.lang.ExceptionInfo e
           (if (::refused (ex-data e)) true (throw e))))))

(defn- index-line [root path]
  (some #(when (str/includes? % (str "(handoff/" (fs/file-name path) ")")) %)
        (str/split-lines (slurp (str (fs/path root ".agents" "INDEX.md"))))))

(defn- interactive-cleanup
  ([root read-answer] (interactive-cleanup root read-answer (constantly true)))
  ([root read-answer tty?]
   (with-out-str
     (with-redefs-fn {#'handoff/tty? tty? #'clojure.core/read-line read-answer}
       #(handoff/review root root true)))))
