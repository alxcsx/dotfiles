(ns agent.sandbox-test
  (:require [agent.sandbox :as sandbox]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is]]))

(deftest cli-parsing
  (is (= {:workspace "/w/project"
          :readonly false
          :command ["echo" "hi"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--" "echo" "hi"])))
  (is (= {:workspace "/w/project"
          :readonly true
          :command ["true"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--readonly" "--" "true"])))
  (is (= {:workspace "/w/project"
          :readonly false
          :command ["--readonly" "true"]}
         (sandbox/parse-args ["--workspace" "/w/project" "--" "--readonly" "true"])))
  (is (= {:workspace "/w/project"
          :readonly true
          :command []}
         (sandbox/parse-args ["--workspace" "/w/project" "--readonly" "--"])))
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
          argv (sandbox/bwrap-argv ctx workspace false (fs/path root "outbox") ["true"])
          mounts (vec (partition 3 1 argv))
          workspace-bind (.indexOf mounts ["--bind" workspace workspace])]
      (is (not (neg? workspace-bind)))
      (doseq [path paths]
        (is (< workspace-bind (.indexOf mounts ["--ro-bind" path path])) path)))))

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
