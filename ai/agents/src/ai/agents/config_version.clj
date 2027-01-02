(ns ai.agents.config-version
  "Which AI config a child ran with, saved on its start event so results can be compared
  before and after a change: the dotfiles commit plus one short hash per part.

  prompt   the shared rules and the role's own rules
  routing  the role's roles.json entry, without its rules
  harness  the agent's own settings and plugins, and mcp.json
  gate     the permission gate and sandbox code"
  (:require [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(declare git-state role-config files-text short-hash)

(def ^:private gate-paths
  ["bin/agent-gate" "bin/agent-sandbox" "lib/agent-cli.ts" "src/ai/agents/gate" "src/ai/agents/gate.clj"
   "src/ai/agents/gate_io.clj" "src/ai/agents/sandbox.clj" "src/ai/agents/scope.clj"])

(defn snapshot
  "Config versions for a run of `role` on `agent`; nil when they cannot be read, since
  telemetry must never stop a launch."
  [ctx role agent]
  (try
    (let [root (fs/parent (fs/absolutize (:bin-dir ctx)))
          role-cfg (role-config ctx role)
          rules (when-not (false? (get role-cfg "context")) (files-text root ["config/AGENTS.md"]))]
      (merge (git-state ctx root)
             (state/omap "prompt" (short-hash (str rules "\u0000" (get role-cfg "rules"))))
             (when role-cfg
               {"routing" (short-hash (state/json-string (into (sorted-map) (dissoc role-cfg "rules"))))})
             {"harness" (short-hash (files-text root [agent "mcp.json"]))
              "gate" (short-hash (str (files-text root gate-paths) "\u0000"
                                      (files-text (fs/parent (fs/parent root)) ["lib/launch.clj"])))}))
    (catch Exception _ nil)))

(defn- git-state
  "Commit of the dotfiles checkout and whether the ai module differs from it."
  [ctx root]
  (let [git (fn [& args]
              (let [{:keys [exit out]} (proc/run-capture {:cmd (into ["git" "-C" (str root)] args) :env (:env ctx)} 5000)]
                (when (zero? exit) (str/trim out))))
        override (fs/path root ".." ".." "overrides" "ai" "agents")]
    (try
      (when-let [commit (git "rev-parse" "--short=12" "HEAD")]
        (state/omap "commit" commit
                    "dirty" (not= "" (apply git "status" "--porcelain" "--" "."
                                            (when (fs/directory? override) [(str (fs/normalize override))])))))
      (catch Exception _ nil))))

(defn- role-config
  "The role's roles.json entry; nil for a run started by agent or model name."
  [ctx role]
  (get (spec/roles-data ctx) role))

(defn- files-text
  "Relative path and content of every file in `paths` (files or folders), in a stable order."
  [root paths]
  (str/join "\u0000"
            (for [path paths
                  file (sort-by str (filter fs/regular-file? (file-seq (fs/file root path))))
                  :when (not (str/ends-with? (str file) ".lock"))]
              (str (fs/relativize root file) "\u0000" (slurp file)))))

(defn- short-hash [text]
  (subs (state/sha1-hex text) 0 12))
