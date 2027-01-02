(ns ai.agents.gate.shell
  "Shell parsing and shell boundary checks for the permission gate."
  (:require [ai.agents.proc :as proc]
            [ai.agents.scope :as scope]
            [ai.agents.state :as state]
            [ai.agents.text :as text]
            [ai.agents.value :as value]
            [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.io IOException]))

(declare mask-data matches unquoted grants-commit? commit-dirs pathlib-text expand-home dirname join-raw other-project strip-safe-quotes
         trusted-call? ast-lit has-cmd-subst? run-timed trusted-ast? safe-internal-command? shfmt-path
         parse-command invocations root-delete? invoked-tags word-text)

(def ^:private heredoc-re #"(?U)<<-?\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?\s*$")
(def ^:private unsafe-shell-re #"[;&|`<>]|\$\(")
(def ^:private first-line-unsafe-re #"[;&|`>]|\$\(|<\(")
(def ^:private sudo-re #"(?U)(^|[;&|(`\s])([^\s;&|]*/)?sudo(\s|$)")
(def ^:private rm-root-re #"(?U)rm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+(/|/\*|~|\$HOME)(\s|$)")
(def ^:private hc-control-re
  (re-pattern (str "(?dU)(^|[;&|(`{\\s])([^\\s;&|]*/)?hc\\s+("
                   "(send|keys|interrupt|kill|rm|label)(\\s|$)"
                   "|run\\s.*--(outlive-parent|no-parent))")))
(def ^:private git-hook-bypass-re #"(?U)(^|[;&|(`{\s])git\s[^;&|]*((commit|push)[^;&|]*--no-verify|core\.hooksPath)")
(def ^:private shell-word "(?:\"[^\"]*\"|'[^']*'|[^\\s;&|)]+)")
(def ^:private command-start "(?:^|[;&|(`{\\n]|(?<=\\s)(?:then|do|else)(?=\\s))\\s*")
(def ^:private git-call
  "A git command in command position, up to its subcommand."
  (str command-start
       "(?:(?:env|command|exec|nohup|time|xargs|if|!|timeout\\s+\\S+|[A-Za-z_]\\w*=" shell-word "?)\\s+)*"
       "(?:[^\\s;&|]*/)?git"
       "(?:\\s+(?:-[Cc]|--git-dir|--work-tree|--namespace)\\s+" shell-word "|\\s+-[^\\s;&|]+)*\\s+"))
(def ^:private git-commit-re (re-pattern (str git-call "(?:commit(?![-\\w])|merge\\b[^;&|\\n]*--no-ff)")))
(def ^:private git-config-re (re-pattern (str git-call "config(?![-\\w])[^;&|\\n]*")))
(def ^:private config-read-re #"\s(--get(-all|-regexp)?|get|--list|-l)(\s|$)")
(def ^:private config-file-write-re #"(>>?|\btee\b|\bsed\b[^;&|\n]*\s-i)[^;&|\n]*\.git/config")
(def ^:private commit-dir-re
  (re-pattern (str command-start "(?:cd|pushd)(?:\\s+(?:-[LPe]+|--))*\\s+(" shell-word ")")))
(def ^:private git-dir-option-re (re-pattern (str "\\s(?:-C|--git-dir)(?:\\s+|=)(" shell-word ")")))
(def ^:private nested-shell-re
  (re-pattern (str command-start "(?:[^\\s;&|]*/)?(?:(?:ba|z|da)?sh\\s+(?:-\\w+\\s+)*-\\w*c|eval)\\s+(" shell-word ")")))
(def ^:private ext-toggle-re
  (re-pattern (str "(?U)(^|[;&|(`{\\s])([^\\s;&|]*/)?("
                   "agent-ext\\s+(enable|disable)"
                   "|(claude|agy|omp)\\s+(plugin|mcp)\\s+(enable|disable|install|uninstall|add|remove)"
                   ")(\\s|$)")))
(def ^:private worker-forbidden-re
  (re-pattern (str "(?U)(^|[;&|(`{])\\s*"
                   "((env|command|exec|nohup|time|xargs|timeout\\s+\\S+|[A-Za-z_]\\w*=\\S*)\\s+)*"
                   "([^\\s;&|]*/)?"
                   "(ask\\s|hc\\s+(send|keys|run|exec|file|kill|rm|interrupt|label|put|attach|server|machine|connect))")))
(def ^:private cd-gitc-re #"(?U)(?:^|[;&|(])\s*(?:cd|pushd|git\s+-C)\s+([^\s;&|)]+)")
(def ^:private path-token-re #"^(?:/|~/|\$HOME/|\$\{HOME\}/|\.\./)")
(def ^:private git-write-re
  (re-pattern (str "(?U)(^|[;&|(`\\s])git(\\s+-[Cc]\\s+\\S+|\\s+--\\S+)*\\s+("
                   "push|reset\\s+--hard|clean\\s+-[a-zA-Z]*f|branch\\s+-D|checkout\\s+--\\s+\\."
                   ")")))
(def ^:private rm-rec-re #"(?U)(^|[;&|(`\s])rm\s+-[a-zA-Z]*r")
(def ^:private net-cmd-re #"(?U)(^|[;&|(`\s])(curl|wget|ssh|scp|rsync)\s")
(def ^:private net-cmds #{"curl" "wget" "ssh" "scp" "rsync"})
(def ^:private shells #{"sh" "bash" "zsh" "dash"})
(def ^:private wrapper-options
  {"command" #{} "nohup" #{}
   "env" #{"-u" "--unset" "-C" "--chdir" "-a" "--argv0"}
   "exec" #{"-a"}
   "nice" #{"-n" "--adjustment"}
   "time" #{"-o" "--output" "-f" "--format"}
   "timeout" #{"-s" "--signal" "-k" "--kill-after"}
   "stdbuf" #{"-i" "-o" "-e" "--input" "--output" "--error"}
   "xargs" #{"-I" "-L" "-n" "-P" "-s" "-a" "-d" "-E" "--arg-file" "--delimiter" "--max-args"
             "--max-chars" "--max-procs" "--process-slot-var"}})

(def ^:private git-options
  #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--exec-path" "--config-env" "--super-prefix"})

(defn deny [reason] ["deny" reason 0])
(defn allow [reason] ["allow" reason 0])

(defn home [env] (pathlib-text (state/home env)))

(defn basename [s] (subs s (inc (or (str/last-index-of s "/") -1))))

(defn real-path [p] (str (fs/real-path p)))

(defn canon [env raw cwd]
  ;; Resolve the leaf symlink (even dangling) and the longest existing directory.
  ;; Keep missing suffixes verbatim: normalizing them could erase a /../ guard.
  (let [path (expand-home env raw)
        path (if (str/starts-with? path "/") path (join-raw cwd path))
        leaf (loop [p path, hops 0]
               (if (and (< hops 10) (not (str/ends-with? p "/")) (fs/sym-link? p))
                 (let [link (str (fs/read-link p))]
                   (recur (if (str/starts-with? link "/") link (join-raw (dirname p) link)) (inc hops)))
                 p))]
    (loop [p leaf, suffix ()]
      (if (or (empty? p) (= "/" p) (fs/directory? p))
        (let [root (str/replace (try (real-path (if (empty? p) "/" p))
                                     (catch IOException _ "/")) #"/+$" "")]
          (if (seq suffix) (str root "/" (str/join "/" suffix)) (if (empty? root) "/" root)))
        (let [base (basename p)]
          (recur (dirname p) (if (or (empty? base) (= "." base)) suffix (conj suffix base))))))))

(defn other-project-denial [env target resolved workspace]
  (when-let [repo (other-project env resolved workspace)]
    (deny (str "Project boundary: '" target "' belongs to another project (" repo ")."))))

(defn shell-project-boundary [env cmd cwd workspace]
  (or (some (fn [[_ raw]]
              (let [target (str/replace raw #"^[\"']+|[\"']+$" "")]
                (when (and (not= target "-") (not (scope/within (canon env target cwd) workspace)))
                  (deny (str "Project boundary: '" target "' is outside '" workspace "'.")))))
            (re-seq cd-gitc-re cmd))
      (some (fn [target]
              (when (re-find path-token-re target)
                (other-project-denial env target (canon env target cwd) workspace)))
            (str/split cmd #"(?U)[\s\"'=<>;|&()]+"))))

(defn hard-boundary [env cmd parent]
  (let [ast (parse-command env cmd)
        calls (invocations env cmd ast)]
    (if (safe-internal-command? env cmd parent ast)
      (allow "Trusted internal tool.")
      (cond
        ;; The regexes on the whole command are a floor: no wrapper list is complete.
        (or (re-find sudo-re cmd) (some #(= "sudo" (first %)) calls))
        (deny "Never run sudo directly. Declare sudo need at task start and use: privileged-request run \"reason and rollback\"")
        (or (re-find rm-root-re cmd) (root-delete? env calls))
        (deny "Catastrophic recursive delete of root or home is blocked.")
        :else
        (let [stripped (strip-safe-quotes cmd)]
          (cond
            (and (seq (env "HC_TERMINAL_ID")) (re-find hc-control-re stripped))
            (deny "Use ask: --to <child>, --reply, --done <child>. Direct terminal control is blocked.")
            (re-find git-hook-bypass-re stripped) (deny "Agents do not skip or redirect git hooks.")
            (grants-commit? cmd) (deny "Only the person grants commit permission.")
            (re-find ext-toggle-re stripped)
            (deny "Only the person toggles skills, plugins and MCP servers (Herdr: Extensions).")))))))

(defn- git-local [env dir & args]
  (try (proc/run-capture {:env env :err :discard :cmd (into ["git" "-C" dir] args)} 5000)
       (catch Exception _ {:exit 1 :out ""})))

(defn commit-boundary
  "Agents commit in a repository only with the person's grant in its local git config:
  agent.commits=always, or once (kept until HEAD moves, so a failed commit can retry).
  A guard against habit, not a sandbox: scripts and aliases are not followed."
  [env cmd cwd]
  (some (fn [[dir n]]
          (let [read (fn [& args] (str/trim (str (:out (apply git-local env dir args)))))
                grant (read "config" "--local" "--get" "agent.commits")
                head (str "once:" (or (not-empty (read "rev-parse" "--verify" "-q" "HEAD")) "unborn"))
                target (if (re-find #"\s" dir) (str "'" dir "'") dir)]
            (cond
              (= "always" grant) nil
              (and (#{"once" head} grant) (< 1 n)) (deny (str "The one-time grant in '" dir "' covers one commit."))
              (= head grant) nil
              (= "once" grant) (when-not (zero? (:exit (git-local env dir "config" "--local" "agent.commits" head)))
                                 (deny (str "Could not record the one-time commit grant in '" dir "'.")))
              :else (deny (str "No permission to commit in '" dir "'. Ask the user: only this commit, or always in this "
                               "repository? They type `! git -C " target " config agent.commits once` (or `always`); "
                               "never set it yourself. Delegated workers: report this and do not commit.")))))
        (frequencies (commit-dirs env cmd cwd))))

(defn worker-boundary [env cmd]
  (cond
    (re-find worker-forbidden-re (strip-safe-quotes cmd))
    (deny (str "Delegated workers cannot approve requests, start agents or drive other terminals. "
               "Only: ask --reply '<report>' and ask --progress '<note>'."))
    (or (str/includes? cmd "state/agent-gate")
        (str/includes? cmd (pathlib-text (or (value/present (env "AGENT_GATE_DIR"))
                                             (join-raw (state/state-home env) "agent-gate")))))
    (deny "Delegated workers cannot touch the permission gate state.")))

(defn shell-review-tag
  "Kind of review that cmd needs, or nil. `own-cleanup?` tells whether its recursive
  deletes are harmless; it is asked only when there are any."
  [cmd own-cleanup?]
  (let [env {"PATH" (System/getenv "PATH")}
        tags (into #{} (mapcat invoked-tags) (invocations env cmd (parse-command env cmd)))]
    (cond (or (re-find git-write-re cmd) (tags "git-write")) "git-write"
          (and (or (re-find rm-rec-re cmd) (tags "recursive-rm")) (not (own-cleanup?))) "recursive-rm"
          (or (re-find net-cmd-re cmd) (tags "network-cmd")) "network-cmd")))

(defn parse-command
  "The shfmt syntax tree of cmd; nil when it does not parse or shfmt is missing."
  [env cmd]
  (when-let [shfmt (shfmt-path env)]
    (some-> (run-timed env (str cmd "\n") [shfmt "--tojson"]) (state/parse-json nil))))

(defn- dirname [s]
  (let [dir (subs s 0 (inc (or (str/last-index-of s "/") -1)))]
    (if (re-matches #"/+" dir) dir (str/replace dir #"/+$" ""))))

(defn- join-raw [dir rel] (str dir (when-not (or (empty? dir) (str/ends-with? dir "/")) "/") rel))

(defn- pathlib-text [path]
  (let [root (cond (re-find #"^//(?:[^/]|$)" path) "//" (str/starts-with? path "/") "/" :else "")
        parts (remove #{"" "."} (str/split path #"/+"))]
    (or (not-empty (str root (str/join "/" parts))) ".")))

(defn- expand-home [env raw]
  (or (some (fn [prefix]
              (when (or (= raw prefix) (str/starts-with? raw (str prefix "/")))
                (str (home env) (subs raw (count prefix)))))
            ["~" "$HOME" "${HOME}"])
      raw))

(defn- strip-safe-quotes [^String raw]
  ;; Quoted data is ignored, but substitutions in double quotes remain visible.
  (let [out (StringBuilder.)
        n (count raw)]
    (loop [i 0, quote nil, escaped? false]
      (if (= i n)
        (str out)
        (let [c (.charAt raw i)]
          (cond
            (= quote \') (recur (inc i) (when-not (= c \') quote) false)
            escaped? (recur (inc i) quote false)
            (= c \\) (recur (inc i) quote true)
            (= quote \") (cond
                           (= c \") (recur (inc i) nil false)
                           (= c \`) (do (.append out c) (recur (inc i) quote false))
                           (and (= c \$) (< (inc i) n) (= \( (.charAt raw (inc i))))
                           (do (.append out "$(") (recur (+ i 2) quote false))
                           :else (recur (inc i) quote false))
            (or (= c \') (= c \")) (recur (inc i) c false)
            :else (do (.append out c) (recur (inc i) nil false))))))))

(defn- trusted-call? [env binary sub parent]
  (let [binary (cond
                 (or (str/starts-with? binary (join-raw (home env) ".local/bin/"))
                     (str/starts-with? binary (str (state/tool-bin-dir) "/"))) (basename binary)
                 (not (str/includes? binary "/")) binary)]
    (case binary
      ("agent-quota" "agents-index" "privileged-request") true
      "ask" (case sub
              ("--pending" "--ls") true
              ("--reply" "--progress") (seq parent)
              "--verify" false
              (not (seq parent)))
      "hc" (case sub
             ("ls" "get") true
             ("read" "wait" "events" "templates") (not (seq parent))
             false)
      false)))

(defn- ast-lit [node]
  (case (get node "Type")
    ("Lit" "SglQuoted") (or (get node "Value") "")
    "DblQuoted" (apply str (map ast-lit (get node "Parts")))
    "?"))

(defn- has-cmd-subst? [ast]
  (some #(and (map? %) (#{"CmdSubst" "ProcSubst"} (get % "Type")))
        (tree-seq #(or (map? %) (sequential? %)) #(if (map? %) (vals %) %) ast)))

(defn- run-timed [env in argv]
  (try
    (let [result (proc/run-capture {:env env :in in :err :discard :cmd argv} 5000)]
      (when (zero? (:exit result)) (:out result)))
    (catch Exception _ nil)))

(defn- trusted-ast? [env ast parent]
  (let [[stmt & more] (get ast "Stmts")
        cmd (get stmt "Cmd")]
    (when (and stmt (not (seq more)) (= "CallExpr" (get cmd "Type"))
               (not (true? (get stmt "Background"))) (not (seq (get cmd "Assigns")))
               (not (has-cmd-subst? ast)))
      (let [[binary sub] (map #(apply str (map ast-lit (get % "Parts"))) (get cmd "Args"))
            binary (or binary "")
            redirs (get stmt "Redirs")]
        (if (empty? redirs)
          (trusted-call? env binary (or sub "") parent)
          (and (trusted-call? env binary "" parent) (= "privileged-request" (basename binary))
               (= 1 (count redirs)) (some? (get (first redirs) "Hdoc"))))))))

(defn- shfmt-path [env]
  (some-> (fs/which "shfmt" {:paths (str/split (get env "PATH" "") #":")}) str))

(defn- safe-internal-command? [env cmd parent ast]
  (if (or ast (shfmt-path env))
    (trusted-ast? env ast parent)
    (let [stripped (strip-safe-quotes cmd)]
      (if-let [nl (str/index-of stripped "\n")]
        (let [line (subs stripped 0 nl)]
          (when (and (not (re-find first-line-unsafe-re line))
                     (= "privileged-request" (some-> (first (text/split-whitespace line)) basename)))
            (when-let [[_ delimiter] (re-find heredoc-re (first (str/split cmd #"\n" 2)))]
              (let [body (rest (text/split-lines-or-empty cmd))
                    tail (drop-while #(not= delimiter %) body)]
                (and (seq tail) (every? #(not (seq (text/split-whitespace %))) (rest tail)))))))
        (when-not (re-find unsafe-shell-re stripped)
          (let [[binary sub] (text/split-whitespace stripped)]
            (trusted-call? env (or binary "") (or sub "") parent)))))))

(defn- other-project [env path workspace]
  (let [home (canon env (home env) (str (fs/cwd)))]
    (when (and (scope/within path home) (not (scope/within path workspace))
               (not (str/starts-with? (subs path (min (count path) (inc (count home)))) ".")))
      (proc/git-root env (loop [p path]
                           (if (or (empty? p) (= "/" p) (fs/directory? p)) p (recur (dirname p))))))))

(defn- commit-dirs
  "The directory of every commit `cmd` would make, `sh -c` and `eval` strings included."
  [env cmd cwd]
  (let [masked (mask-data cmd)
        resolve-dir (fn [dir word] (canon env (unquoted word) dir))
        cds (matches commit-dir-re masked)
        dir-at (fn [at]
                 (reduce (fn [dir {:keys [from to]}] (resolve-dir dir (subs cmd from to)))
                         cwd
                         (filter #(< (:start %) at) cds)))]
    (concat
     (for [{:keys [start end]} (matches git-commit-re masked)]
       (reduce (fn [dir [_ word]] (resolve-dir dir word))
               (dir-at start)
               (re-seq git-dir-option-re (subs cmd start end))))
     (mapcat (fn [{:keys [start from to]}]
               (commit-dirs env (unquoted (subs cmd from to)) (dir-at start)))
             (matches nested-shell-re masked)))))

(defn- grants-commit?
  "True when `cmd` writes the agent.commits grant."
  [cmd]
  (let [masked (mask-data cmd)]
    (or (some (fn [{:keys [start end]}]
                (let [call (str/replace (subs cmd start end) #"[\"']" "")]
                  (and (str/includes? call "agent.commits") (not (re-find config-read-re call)))))
              (matches git-config-re masked))
        (and (re-find config-file-write-re masked) (str/includes? cmd "commits"))
        (some (fn [{:keys [from to]}] (grants-commit? (unquoted (subs cmd from to))))
              (matches nested-shell-re masked)))))

(defn- matches
  "Every match of `re` in `s`: its bounds, and those of group 1 as :from and :to."
  [re s]
  (let [m (re-matcher re s)]
    (loop [out []]
      (if (.find m)
        (recur (conj out (cond-> {:start (.start m) :end (.end m)}
                           (pos? (.groupCount m)) (assoc :from (.start m 1) :to (.end m 1)))))
        out))))

(defn- unquoted [word] (str/replace word #"^[\"']|[\"']$" ""))

(defn- mask-data
  "`cmd` at the same length with quoted text and heredoc bodies blanked, so matches
  found in it are commands and their positions hold in `cmd`."
  [^String cmd]
  (let [out (StringBuilder. cmd)
        blank! (fn [i] (when-not (= \newline (.charAt cmd i)) (.setCharAt out i \_)))]
    (loop [lines (str/split cmd #"\n" -1), at 0, end-word nil]
      (when-let [[line & more] (seq lines)]
        (let [close? (= end-word (str/trim line))]
          (when (and end-word (not close?))
            (doseq [i (range at (+ at (count line)))] (blank! i)))
          (recur more
                 (+ at (count line) 1)
                 (cond
                   close? nil
                   end-word end-word
                   ;; A heredoc fed to a shell is code, not data.
                   (not (re-find #"\b(ba|z|da)?sh\b" line)) (second (re-find heredoc-re line)))))))
    (let [text (str out)]
      (loop [i 0, quote nil]
        (when (< i (count text))
          (let [c (.charAt text i)]
            (cond
              (and (= c \\) (not= quote \')) (do (when (and quote (< (inc i) (count text))) (blank! i)) (recur (+ i 2) quote))
              (= c quote) (recur (inc i) nil)
              ;; Substitutions inside double quotes still run.
              (and (= quote \") (or (= c \`) (= c \$) (= c \())) (recur (inc i) quote)
              quote (do (blank! i) (recur (inc i) quote))
              (or (= c \') (= c \")) (recur (inc i) c)
              :else (recur (inc i) quote))))))
    (str out)))

(defn- recursive-rm?
  "Whether the words after `rm` ask for a recursive delete."
  [args]
  (some #(or (re-matches #"-[a-zA-Z]*[rR][a-zA-Z]*" %)
             (and (< 2 (count %)) (str/starts-with? "--recursive" %)))
        (take-while #(not= "--" %) args)))

(defn- absolute-target [env cwd raw]
  (let [path (expand-home env raw)]
    (when-let [absolute (cond (str/starts-with? path "/") path
                              cwd (join-raw cwd path))]
      (str (fs/normalize absolute)))))

(defn- root-or-home? [env cwd target]
  (when-let [path (absolute-target env cwd target)]
    (let [base (str/replace path #"(?:/\.?\*)+$" "")]
      (or (empty? base) (= "/" base) (= (home env) base)))))

(defn- root-delete? [env calls]
  (loop [[[binary & args] & more] calls, cwd nil]
    (case binary
      nil false
      ("cd" "pushd") (recur more (absolute-target env cwd (or (last (remove #(str/starts-with? % "-") args)) "~")))
      "rm" (or (and (recursive-rm? args)
                    (some #(root-or-home? env cwd %) (remove #(str/starts-with? % "-") args)))
               (recur more cwd))
      (recur more cwd))))

(defn- skip-options [value-flags args]
  (loop [[flag & tail :as all] args]
    (cond
      (= "--" flag) tail
      (value-flags flag) (recur (rest tail))
      (some-> flag (str/starts-with? "-")) (recur tail)
      :else all)))

(defn- git-write? [args]
  (let [[sub & more] (skip-options git-options args)
        flag? (fn [letter long-name]
                (some #(or (= long-name %) (and (re-matches #"-[a-zA-Z]+" %) (str/includes? % letter))) more))]
    (case sub
      "push" true
      "reset" (some #{"--hard"} more)
      "clean" (flag? "f" "--force")
      "branch" (or (some #(re-matches #"-[a-zA-Z]*D[a-zA-Z]*" %) more)
                   (and (flag? "d" "--delete") (flag? "f" "--force")))
      "checkout" (some #{"."} more)
      false)))

(defn- invoked-tags [[binary & args]]
  (cond
    (and (= "git" binary) (git-write? args)) ["git-write"]
    (and (= "rm" binary) (recursive-rm? args)) ["recursive-rm"]
    (net-cmds binary) ["network-cmd"]))

(defn- unwrapped [words]
  (loop [[program & args :as all] words]
    (when program
      (let [binary (basename program)]
        (cond
          (re-find #"^[A-Za-z_]\w*\+?=" program) (recur args)
          (wrapper-options binary)
          (let [tail (skip-options (wrapper-options binary) args)]
            (recur (if (= "timeout" binary) (rest tail) tail)))
          :else all)))))

(defn- shell-script [args]
  (loop [[flag & tail] args]
    (cond
      (#{"-o" "-O" "--rcfile" "--init-file"} flag) (recur (rest tail))
      (or (nil? flag) (= "--" flag) (not (str/starts-with? flag "-"))) nil
      (re-matches #"-[a-zA-Z]*c[a-zA-Z]*" flag) (first (drop-while #{"--"} tail))
      :else (recur tail))))

(defn- script-calls [env script]
  (invocations env script (parse-command env script)))

(defn- expand-call [env words]
  (when-let [[program & args] (unwrapped words)]
    (let [binary (basename program)
          script (cond
                   (= "eval" binary) (str/join " " args)
                   (shells binary) (shell-script args))]
      (concat [(cons binary args)]
              (when (= "sudo" binary) (expand-call env (skip-options #{"-u" "-g" "--user" "--group"} args)))
              (when (seq script) (script-calls env script))
              (when (= "find" binary)
                (mapcat (fn [[flag & tail]]
                          (when (#{"-exec" "-execdir"} flag)
                            (expand-call env (take-while #(not (#{";" "+"} %)) tail))))
                        (take-while seq (iterate rest args))))))))

(defn- nodes [tree]
  (filter map? (tree-seq #(or (map? %) (sequential? %)) #(if (map? %) (vals %) %) tree)))

(defn- ansi-text [s]
  (str/replace s #"\\(x[\da-fA-F]{1,2}|[0-7]{1,3}|u[\da-fA-F]{1,4}|U[\da-fA-F]{1,8}|.)"
               (fn [[raw code]]
                 (case (first code)
                   (\x \u \U) (String. (Character/toChars (Integer/parseInt (subs code 1) 16)))
                   (if (re-matches #"[0-7]+" code)
                     (str (char (Integer/parseInt code 8)))
                     (get {"n" "\n" "t" "\t" "r" "\r" "\\" "\\" "'" "'" "\"" "\""} code raw))))))

(defn- input-text [redir]
  (if-let [body (get redir "Hdoc")]
    (apply str (map #(or (get % "Value") (word-text {"Parts" [%]})) (get body "Parts")))
    (when (= "<<<" (get redir "Op")) (word-text (get redir "Word")))))

(defn- word-text [word]
  (letfn [(part [node quoted?]
            (let [s (get node "Value" "")]
              (case (get node "Type")
                "Lit" (str/replace s (if quoted? #"\\([\\\"$`])" #"\\(.)") "$1")
                "SglQuoted" (if (get node "Dollar") (ansi-text s) s)
                "DblQuoted" (apply str (map #(part % true) (get node "Parts")))
                "ParamExp" (str "$" (get-in node ["Param" "Value"]))
                ;; eval and sh -c can consume the output of $(cat <<EOF ...).
                "CmdSubst" (or (some input-text (nodes node)) "$?")
                "$?")))]
    (apply str (map #(part % false) (get word "Parts")))))

(defn- call-words [stmt]
  (map word-text (get-in stmt ["Cmd" "Args"])))

(defn- reads-script? [words]
  (when-let [[program & args] (unwrapped words)]
    (and (shells (basename program)) (not (shell-script args)))))

(defn- ast-calls [env ast]
  ;; Walk substitutions even in quoted arguments and expandable heredocs. Literal
  ;; heredoc text is code only when it feeds an interpreter, directly or by pipe.
  (mapcat
   (fn [stmt]
     (let [cmd (get stmt "Cmd")]
       (case (get cmd "Type")
         "CallExpr"
         (let [words (call-words stmt)]
           (concat (expand-call env words)
                   (when (and (seq (get stmt "Redirs")) (reads-script? words))
                     (mapcat #(script-calls env %) (keep input-text (get stmt "Redirs"))))))
         "BinaryCmd"
         (when (and (#{"|" "|&"} (get cmd "Op")) (reads-script? (call-words (get cmd "Y"))))
           (mapcat #(script-calls env %) (keep input-text (nodes (get cmd "X")))))
         nil)))
   (nodes ast)))

(defn- invocations [env cmd ast]
  (if ast
    (ast-calls env ast)
    ;; Without a tree, never mask potential code: inspect obvious calls even when
    ;; the quotes or redirects are malformed.
    (for [[_ binary tail] (re-seq #"(?:^|[\s/;|&(`])(?:\$?['\"])?(rm|git|curl|wget|ssh|scp|rsync|cd)\b([^;|&)\n]*)" cmd)]
      (cons binary (text/split-whitespace (str/replace tail #"\$?'|\"" ""))))))
