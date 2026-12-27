(ns agent.sandbox-test
  (:require [agent.sandbox :as sandbox]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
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
          module (fs/path workspace "ai")
          paths (mapv #(str (fs/create-dirs (fs/path module %))) ["bin" "src" "omp"])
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
      (let [p (proc/process {:cmd [(str (fs/which "bb")) "-cp" "ai/src" "-e"
                                   "(require '[agent.sandbox :as s]) (prn (apply s/read-message *command-line-args*))" fifo]
                             :out :string :err :string})
            result (deref p 5000 ::timeout)]
        (if (= result ::timeout)
          (do
            (proc/destroy-tree p {:force true})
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
