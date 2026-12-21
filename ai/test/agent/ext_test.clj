(ns agent.ext-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(declare new-root write-exec! ext-run list-json enabled-value)

(def ^:private repo (str (fs/canonicalize ".")))
(def ^:private launcher (str (fs/path repo "ai/bin/agent-ext")))
(def ^:private filtered-key #"^(ASK_|AGENT_|HC_|OMP_|CLAUDE_|XDG_|GIT_)")
(def ^:private dropped-keys #{"OSTYPE" "SSH_TTY" "SSH_CONNECTION" "DISPLAY"
                              "WAYLAND_DISPLAY" "TMPDIR" "PWD"})

(deftest behavioral-toggle-and-overlay
  (fs/with-temp-dir [base {}]
    (let [root (new-root base)
          repo-dir (fs/path root "repo")
          omp-dir (fs/path root "omp")
          claude-home (fs/path root "claude-home")]
      (fs/create-dirs (fs/path repo-dir "omp"))
      (fs/create-dirs (fs/path repo-dir "claude"))
      (fs/create-dirs (fs/path omp-dir "extensions"))
      (fs/create-dirs claude-home)
      (spit (str (fs/path repo-dir "omp" "config.yml"))
            "a: 1\ndisabledExtensions:\n  - context-file:user:X.md\n# keep\nb: 2\n")
      (spit (str (fs/path repo-dir "mcp.json"))
            "{\"mcpServers\":{\"web\":{\"command\":\"x\"}}}\n")
      (spit (str (fs/path repo-dir "claude" "settings.json")) "{}\n")
      (spit (str (fs/path omp-dir "extensions" "agent-gate.ts")) "")
      (write-exec! (fs/path root "bin" "claude")
                   (str "#!/bin/sh\n[ \"$2\" = list ] && echo "
                        "'[{\"id\":\"p@m\",\"enabled\":true},{\"id\":\"bad@m\",\"enabled\":\"false\"}]'\nexit 0\n"))
      (write-exec! (fs/path root "bin" "agy") "#!/bin/sh\nexit 1\n")
      (write-exec! (fs/path root "bin" "omp") "#!/bin/sh\nexit 1\n")
      (let [disable (ext-run root root ["disable" "omp:mcp:web"] "")]
        (is (zero? (:exit disable)))
        (is (= "disabled omp:mcp:web; applies to new sessions\n" (:out disable)))
        (let [items (list-json root root)]
          (is (false? (enabled-value items "omp:mcp:web")))
          (is (false? (enabled-value items "claude:plugin:bad@m")))))
      (let [enable (ext-run root root ["enable" "omp:mcp:web"] "")]
        (is (zero? (:exit enable)))
        (is (= "enabled omp:mcp:web; applies to new sessions\n" (:out enable)))
        (is (true? (enabled-value (list-json root root) "omp:mcp:web"))))
      (is (str/includes? (:out (ext-run root root ["list"] "")) "omp:mcp:web"))
      (let [disable (ext-run root root ["disable" "claude:plugin:p@m"] "")]
        (is (zero? (:exit disable)))
        (let [settings (json/parse-string (slurp (str (fs/path repo-dir "claude" "settings.json"))))]
          (is (false? (get-in settings ["enabledPlugins" "p@m"])))))
      (let [locked (ext-run root root ["disable" "omp:extension-module:agent-gate"] "")]
        (is (= 1 (:exit locked)))
        (is (str/includes? (:err locked) "'omp:extension-module:agent-gate' is locked")))
      (let [overlay-locked (ext-run root root ["overlay" "extension-module:agent-gate"] "")]
        (is (= 1 (:exit overlay-locked)))
        (is (str/includes? (:err overlay-locked) "a locked item cannot be switched off")))
      (let [overlay (ext-run root root ["overlay" "mcp:web"] "")
            path (str/trim (:out overlay))]
        (is (zero? (:exit overlay)))
        (is (fs/exists? (fs/path path)))
        (is (str/includes? (slurp path) "disabledExtensions:"))
        (is (str/includes? (slurp path) "\"mcp:web\"")))
      (spit (str (fs/path repo-dir "omp" "config.yml")) "a: 1\n")
      (is (zero? (:exit (ext-run root root ["disable" "omp:mcp:web"] ""))))
      (is (false? (enabled-value (list-json root root) "omp:mcp:web")))
      (is (zero? (:exit (ext-run root root ["enable" "omp:mcp:web"] ""))))
      (is (true? (enabled-value (list-json root root) "omp:mcp:web"))))))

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

(defn- write-exec! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content)
  (fs/set-posix-file-permissions path "rwxr-xr-x"))

(defn- ext-env [root]
  (merge (base-env root)
         {"AGENT_EXT_REPO" (str (fs/path root "repo"))
          "OMP_AGENT_DIR" (str (fs/path root "omp"))
          "CLAUDE_CONFIG_DIR" (str (fs/path root "claude-home"))}))

(defn- ext-run [root dir args stdin]
  (run-proc (into [launcher] args)
            {:dir dir
             :env (ext-env root)
             :stdin stdin}))

(defn- list-json [root dir]
  (let [res (ext-run root dir ["list" "--json"] "")]
    (is (zero? (:exit res)))
    (json/parse-string (:out res))))

(defn- enabled-value [items ident]
  (let [item (first (filter #(= ident (get % "id")) items))]
    (when item (get item "enabled"))))
