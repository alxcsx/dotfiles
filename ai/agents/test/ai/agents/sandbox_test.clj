(ns ai.agents.sandbox-test
  "The sandbox hides secrets and private paths while relaying only validated outbox packets."
  (:require [ai.agents.sandbox :as sandbox]
            [ai.agents.state :as state]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest cli-parsing
  (is (= {:workspace "/w/project"
          :readonly false
          :offline false
          :command ["echo" "hi"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--" "echo" "hi"])))
  (is (= {:workspace "/w/project"
          :readonly true
          :offline false
          :command ["true"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--readonly" "--" "true"])))
  (is (= {:workspace "/w/project"
          :readonly false
          :offline false
          :command ["--readonly" "true"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--" "--readonly" "true"])))
  (is (= {:workspace "/w/project"
          :readonly true
          :offline false
          :command []}
         (sandbox/parse-args ["--workspace" "/w/project" "--readonly" "--"])))
  (is (= {:workspace "/w" :readonly true :offline true :command ["true"]}
         (sandbox/parse-args ["--workspace" "/w" "--readonly" "--offline" "--" "true"])))
  (is (nil? (sandbox/parse-args [])))
  (is (nil? (sandbox/parse-args ["--help"])))
  (is (nil? (sandbox/parse-args ["run" "--workspace" "/w" "--" "true"])))
  (is (nil? (sandbox/parse-args ["--workspace" "/w"])))
  (is (nil? (sandbox/parse-args ["--workspace" "--" "true"])))
  (is (nil? (sandbox/parse-args ["--workspace" "/w" "--readonly" "true"]))))

(deftest protects-launcher-and-classpath-in-writable-workspace
  (fs/with-temp-dir [root {}]
    (let [workspace (str (fs/create-dir (fs/path root "workspace")))
          module (fs/path workspace "ai" "agents")
          paths (conj (mapv #(str (fs/create-dirs (fs/path module %))) ["bin" "src" "omp"])
                      (str (fs/create-dirs (fs/path workspace "lib"))))
          ctx {:env {"HOME" (str root)} :bin (first paths) :cwd workspace}
          argv (sandbox/bwrap-argv ctx workspace false false (fs/path root "outbox") ["true"])
          mounts (vec (partition 3 1 argv))
          workspace-bind (.indexOf mounts ["--bind" workspace workspace])]
      (is (not (neg? workspace-bind)))
      (doseq [path paths]
        (is (< workspace-bind (.indexOf mounts ["--ro-bind" path path])) path)))))

(deftest offline-cuts-the-network-and-its-sockets
  (let [argv (fn [offline]
               (sandbox/bwrap-argv {:env {"HOME" "/h"} :bin "/b/bin" :cwd "/w"} "/w" false offline "/o" ["true"]))
        pairs (set (partition 2 1 (argv true)))]
    (is (some #{"--unshare-net"} (argv true)))
    (is (contains? pairs ["--tmpfs" "/run"]))
    (is (some #{"UNIX-CONNECT:/o/llama.sock"} (argv true)))
    (is (not-any? #{"--unshare-net" "/run"} (argv false)))))

(deftest reads-only-bounded-regular-messages
  (fs/with-temp-dir [root {}]
    (let [packet (fs/path root "packet")
          link (fs/path root "link")]
      (spit (str packet) (apply str (repeat 100000 "a")))
      (is (= 100000 (count (sandbox/read-message packet))))
      (fs/create-sym-link link packet)
      (is (nil? (sandbox/read-message link)))
      (spit (str packet) "a" :append true)
      (is (nil? (sandbox/read-message packet))))))

(deftest relays-checkins-without-ending-the-run
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          outbox (fs/create-dirs (fs/path root "outbox"))
          ask (fs/path bin "ask")
          reported (atom [])
          ctx {:bin (str bin) :env {"PATH" (System/getenv "PATH") "HOME" (str root)}}]
      (spit (str ask) (str "#!/bin/sh\nprintf '%s ' \"$1\" > " root "/got\ncat >> " root "/got\n"))
      (fs/set-posix-file-permissions ask "rwx------")
      (spit (str (fs/path outbox "checkin-1.json")) "{\"minutes\":25}")
      (sandbox/relay! ctx (str outbox) (str root) (atom {}) reported)
      (is (= "--checkin {\"minutes\":25}" (slurp (str (fs/path root "got")))))
      (is (empty? @reported))
      (is (empty? (fs/list-dir outbox))))))

(deftest relays-kit-metadata-and-prevents-rechecking-outside
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          outbox (fs/create-dirs (fs/path root "outbox"))
          ask (fs/path bin "ask")
          reported (atom [])
          ctx {:bin (str bin) :env {"PATH" (System/getenv "PATH") "HOME" (str root) "ASK_KIT" "debunk"}}]
      (spit (str ask)
            (str "#!/bin/sh\nprintf 'KIT=%s DONE=%s CHECKS=%s BOUNCES=%s\\n' "
                 "\"$ASK_KIT\" \"$ASK_KIT_DONE\" \"$ASK_KIT_CHECKS\" \"$ASK_KIT_BOUNCES\" > " root "/env\n"
                 "cat > " root "/body\n"))
      (fs/set-posix-file-permissions ask "rwx------")
      (spit (str (fs/path outbox "report-1.json"))
            "{\"text\":\"KIT debunk 3/4\\nDone\",\"kit_checks\":[3,4],\"kit_bounces\":1}")
      (sandbox/relay! ctx (str outbox) (str root) (atom {}) reported)
      (is (= [true] @reported))
      (is (= "KIT= DONE=1 CHECKS=[3,4] BOUNCES=1\n" (slurp (str (fs/path root "env")))))
      (is (= "KIT debunk 3/4\nDone" (slurp (str (fs/path root "body"))))))))

(deftest fifo-message-does-not-block
  (fs/with-temp-dir [root {}]
    (let [fifo (str (fs/path root "fifo"))]
      (proc/shell "mkfifo" fifo)
      (let [p (proc/process {:cmd [(str (fs/which "bb")) "-cp" "ai/agents/src:lib/src" "-e"
                                   "(require '[ai.agents.sandbox :as s]) (prn (apply s/read-message *command-line-args*))" fifo]
                             :out :string :err :string})
            result (deref p 5000 ::timeout)]
        (if (= result ::timeout)
          (do
            (proc/destroy-tree p)
            (is false "Reading an unwritten FIFO timed out"))
          (is (= [0 "nil\n"] ((juxt :exit :out) result)) (:err result)))))))

(deftest relay-validates-kit-result-and-work
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          outbox (fs/create-dirs (fs/path root "outbox"))
          ask (fs/path bin "ask")
          reported (atom [])
          long-string (apply str (repeat 250 "z"))
          ctx {:bin (str bin) :env {"PATH" (System/getenv "PATH") "HOME" (str root)}}
          write-ask! (fn [n]
                       (spit (str ask)
                             (str "#!/bin/sh\n"
                                  "printf '%s' \"$ASK_KIT_RESULT\" > " root "/kit-result-" n "\n"
                                  "printf '%s' \"$ASK_WORK\" > " root "/work-" n "\n"
                                  "cat > " root "/body-" n "\n"))
                       (fs/set-posix-file-permissions ask "rwx------"))]
      (write-ask! 1)
      (spit (str (fs/path outbox "report-1.json"))
            (sandbox/encode-json
             {"text" "Done"
              "kit_result" {"first" [1 9]
                            "bounced" ["refs:a.clj:1" "refs:a.clj:1" long-string 42]
                            "waived" []
                            "open" (vec (repeat 600 "x"))
                            "not_run" ["compile"]
                            "unknown" "drop"}
              "work" {"requests" 4 "calls" 5 "failed" 1 "repeated" 2 "result_chars" 100
                      "permission_waits" 3
                      "models" {"openai-codex/gpt-6.2-sol" 3 "opencode-go/x" 1 "bad" "many"}
                      "unknown" 99}}))
      (sandbox/relay! ctx (str outbox) (str root) (atom {}) reported)
      (is (= [true] @reported))
      (is (empty? (fs/list-dir outbox)))
      (let [kit-result (json/parse-string (slurp (str (fs/path root "kit-result-1"))))
            work (json/parse-string (slurp (str (fs/path root "work-1"))))]
        (is (= [1 9] (get kit-result "first")))
        (is (= ["refs:a.clj:1" "refs:a.clj:1" (apply str (repeat 200 "z"))]
               (get kit-result "bounced")))
        (is (= [] (get kit-result "waived")))
        (is (= 500 (count (get kit-result "open"))))
        (is (= ["compile"] (get kit-result "not_run")))
        (is (not (contains? kit-result "unknown")))
        (is (= {"requests" 4 "calls" 5 "failed" 1 "repeated" 2 "result_chars" 100
                "permission_waits" 3
                "models" {"openai-codex/gpt-6.2-sol" 3 "opencode-go/x" 1}}
               work)))
      (write-ask! 2)
      (spit (str (fs/path outbox "report-2.json"))
            (sandbox/encode-json
             {"text" "Junk"
              "kit_result" {"first" "bad" "open" "nope" "evil" 1}
              "work" {"requests" -1 "calls" 1.5 "evil" 2 "models" {"m" -3}}}))
      (sandbox/relay! ctx (str outbox) (str root) (atom {}) (atom []))
      (is (= "" (slurp (str (fs/path root "kit-result-2")))))
      (is (= "" (slurp (str (fs/path root "work-2"))))))))

(deftest relay-keeps-first-tokens-and-skill-reads-and-drops-junk
  (let [result (fn [first-tokens] (sandbox/normalize-kit-result {"first" [1 2] "first_tokens" first-tokens}))]
    (is (= {"input" 5} (get (result {"input" 5 "evil" 1 "output" -2}) "first_tokens")))
    (doseq [junk ["many" [1] {"input" "5"} {"other" 3} nil]]
      (is (not (contains? (result junk) "first_tokens")))))
  (is (= {"skills" {"own/a" 3}}
         (sandbox/normalize-work {"skills" {"own/a" 3 "own/b" -1 "own/c" "x" (apply str (repeat 501 "s")) 1}})))
  (is (= {"skills" {}} (sandbox/normalize-work {"skills" {}})) "none read stays apart from unknown")
  (is (nil? (sandbox/normalize-work {"skills" ["own/a"]})))
  (is (= 200 (count (get (sandbox/normalize-work {"skills" (into {} (for [i (range 300)] [(str i) 1]))}) "skills")))))

(deftest relayed-first-tokens-reach-the-ask-outside
  (fs/with-temp-dir [root {}]
    (let [bin (fs/create-dirs (fs/path root "bin"))
          outbox (fs/create-dirs (fs/path root "outbox"))
          ask (fs/path bin "ask")
          ctx {:bin (str bin) :env {"PATH" (System/getenv "PATH") "HOME" (str root)}}]
      (spit (str ask) (str "#!/bin/sh\nprintf '%s' \"$ASK_KIT_RESULT\" > " root "/got\ncat > /dev/null\n"))
      (fs/set-posix-file-permissions ask "rwx------")
      (spit (str (fs/path outbox "report-1.json"))
            (sandbox/encode-json {"text" "Done" "kit_result" {"first_tokens" {"input" 7 "output" 3}}}))
      (sandbox/relay! ctx (str outbox) (str root) (atom {}) (atom []))
      (is (= {"first_tokens" {"input" 7 "output" 3}} (json/parse-string (slurp (str (fs/path root "got")))))))))

(deftest relay-rejects-invalid-requests-retains-duplicates-and-expires-old-ones
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          workspace (str (fs/create-dirs (fs/path root "project")))
          outbox (str (fs/create-dirs (fs/path root "outbox")))
          now (atom 1000)
          env {"HOME" root
               "ASK_PARENT" "boss"
               "HC_TERMINAL_ID" "kid"
               "AGENT_GATE_DIR" (str (fs/path root "gate"))
               "AGENT_GATE_HC" "true"
               "PATH" (System/getenv "PATH")}
          ctx {:env env :bin root :now-fn #(double @now)}
          requests (atom {})
          run (fn [ctx packet]
                (spit (str (fs/path outbox "packet.json")) packet)
                (sandbox/relay! ctx outbox workspace requests (atom [])))
          req-file (str (fs/path root "gate" "requests" "req-1.req.json"))
          saved (fn [] (json/parse-string (slurp req-file)))]
      (run ctx (json/generate-string {"id" "req-1" "tag" "shell" "command" "rm -rf src"}))
      (is (= ["req-1"] (keys @requests)))
      (is (empty? (fs/list-dir outbox)))
      (is (= ["boss" "kid" workspace]
             (map #(get (saved) %) ["parent" "worker" "project"])))
      (run ctx (json/generate-string {"id" "req-1" "tag" "shell" "command" "echo replaced"}))
      (is (= "rm -rf src" (get (saved) "command")) "an existing request id cannot be overwritten")
      (doseq [packet [(json/generate-string {"id" "req-bad;rm" "command" "x"}) "not json"]]
        (run ctx packet))
      (is (= ["req-1.req.json"]
             (mapv #(str (fs/file-name %)) (fs/list-dir (fs/parent req-file)))))
      (reset! now 1150)
      (sandbox/relay! ctx outbox workspace requests (atom []))
      (is (fs/exists? req-file) "exactly 150 seconds is not yet expired")
      (reset! now 1151)
      (sandbox/relay! ctx outbox workspace requests (atom []))
      (is (not (fs/exists? req-file)))
      (is (empty? @requests))
      (run (assoc ctx :env (dissoc env "ASK_PARENT"))
           (json/generate-string {"id" "req-9" "command" "x"}))
      (is (not (fs/exists? (str (fs/path root "gate" "requests" "req-9.req.json"))))
          "a request without a parent is dropped"))))

(deftest relay-retains-an-undelivered-report-and-forwards-a-failure
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          bin (fs/create-dirs (fs/path root "bin"))
          outbox (str (fs/create-dirs (fs/path root "outbox")))
          ask (fs/path bin "ask")
          env {"HOME" root "PATH" (System/getenv "PATH") "AGENT_GATE_DIR" (str (fs/path root "gate"))}
          ctx {:env env :bin (str bin) :now-fn (constantly 1000)}
          packet (json/generate-string {"text" "keep me" "accept_s" 7})
          reported (atom [])]
      (spit (str ask) (str "#!/bin/sh\nprintf '%s' \"$1\" > " root "/ask-arg\n"
                           "if [ \"$1\" = \"--report\" ]; then exit 1; fi\nexit 0\n"))
      (fs/set-posix-file-permissions ask "rwx------")
      (doseq [bad ["{}" "{\"text\":42}" "not json"]]
        (spit (str (fs/path outbox "report-bad.json")) bad)
        (sandbox/relay! ctx outbox root (atom {}) reported))
      (is (not (fs/exists? (fs/path root "ask-arg"))))
      (is (empty? @reported))
      (is (empty? (fs/list-dir outbox)))
      (spit (str (fs/path outbox "report-1.json")) packet)
      (sandbox/relay! ctx outbox root (atom {}) reported)
      (is (= [false] @reported))
      (is (empty? (fs/list-dir outbox)))
      (let [saved (first (fs/glob (state/undelivered-dir env) "*.json"))]
        (is (some? saved))
        (is (= packet (slurp (str saved))))
        (let [entry (last (state/read-journal (state/history-path env)))]
          (is (= {"event" "report" "text" "keep me" "delivered" false
                  "report_path" (str saved) "accept_s" 7}
                 (select-keys entry ["event" "text" "delivered" "report_path" "accept_s"])))))
      (spit (str (fs/path outbox "failure-1.json")) "{\"name\":\"quota\",\"message\":\"limit\"}")
      (let [reported (atom [])]
        (sandbox/relay! ctx outbox root (atom {}) reported)
        (is (= [true] @reported))
        (is (= "--failure" (slurp (str (fs/path root "ask-arg")))))))))

(deftest normalizes-report-limits-at-their-boundaries
  (is (= 0 (sandbox/normalize-accept-s 0)))
  (is (= 86400 (sandbox/normalize-accept-s 86400)))
  (doseq [bad [-1 86401 true "5" nil]]
    (is (nil? (sandbox/normalize-accept-s bad)) (str bad)))
  (is (= [0 1000000000000] (sandbox/normalize-kit-checks [0 1000000000000])))
  (doseq [bad [[-1 1] [1 1000000000001] [1] [1 2 3] [1 "2"]]]
    (is (nil? (sandbox/normalize-kit-checks bad)) (str bad))))

(deftest relay-keeps-report-in-outbox-when-retention-fails
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          bin (fs/create-dirs (fs/path root "bin"))
          outbox (str (fs/create-dirs (fs/path root "outbox")))
          ask (fs/path bin "ask")
          env {"HOME" root "PATH" (System/getenv "PATH")}
          ctx {:env env :bin (str bin) :now-fn (constantly 1000)}
          reported (atom [])]
      (spit (str ask) "#!/bin/sh\nexit 1\n")
      (fs/set-posix-file-permissions ask "rwx------")
      (fs/create-dirs (fs/parent (state/undelivered-dir env)))
      (spit (state/undelivered-dir env) "occupied")
      (spit (str (fs/path outbox "report-1.json")) "{\"text\":\"keep\"}")
      (sandbox/relay! ctx outbox root (atom {}) reported)
      (is (empty? @reported))
      (is (fs/exists? (fs/path outbox "report-1.json"))
          "the outbox packet survives when the undelivered copy cannot be saved"))))

(deftest sandbox-hides-secrets-and-protects-git-hooks
  (fs/with-temp-dir [root {}]
    (let [root (str (fs/real-path root))
          home (str (fs/create-dirs (fs/path root "home")))
          workspace (str (fs/create-dirs (fs/path root "workspace")))
          bin (str (fs/create-dirs (fs/path root "bin")))
          ssh (str (fs/create-dirs (fs/path home ".ssh")))
          aws (str (fs/path home ".aws"))
          cache (str (fs/create-dirs (fs/path home ".cache")))]
      (spit aws "secret")
      (proc/shell {:dir workspace :out :discard :err :discard} "git" "init" "-q")
      (let [argv (sandbox/bwrap-argv {:env {"HOME" home}
                                      :bin (str (fs/path bin "agent"))
                                      :cwd workspace}
                                     workspace false false (fs/path root "outbox") ["true"])
            pairs (set (map vec (partition 2 1 argv)))
            triples (set (map vec (partition 3 1 argv)))
            common (str (fs/real-path (fs/path workspace ".git")))]
        (is (contains? pairs ["--tmpfs" ssh]))
        (is (contains? triples ["--ro-bind" "/dev/null" aws]))
        (is (contains? triples ["--bind" cache cache]))
        (is (contains? triples ["--bind" workspace workspace]))
        (doseq [file ["config" "hooks"]]
          (let [path (str (fs/path common file))]
            (is (contains? triples ["--ro-bind" path path]) file)))))))

(deftest refuses-to-make-home-or-its-ancestors-writable
  (fs/with-temp-dir [root {}]
    (let [home (str (fs/real-path root))
          env {"HOME" home "PATH" (System/getenv "PATH")}]
      (doseq [workspace [home (str (fs/parent home))]]
        (let [err (java.io.StringWriter.)
              code (binding [*err* err]
                     (sandbox/run-cli! ["--workspace" workspace "--" "true"] {:env env :bin "/bin/true"}))]
          (is (= 1 code))
          (is (str/includes? (str err) "refusing to make the home directory writable")))))))
