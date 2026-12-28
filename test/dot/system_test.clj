(ns dot.system-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is]]
            [dot.btrfs :as btrfs]
            [dot.compat :as compat]
            [dot.system :as system]
            [dot.ui :as ui]))

(deftest defaults-compare-existing-values
  (with-redefs [fs/which (constantly "/usr/bin/defaults")
                proc/process (fn [{[_ _ _ key] :cmd}]
                               (delay (case key
                                        "on" {:exit 0 :out "1\n"}
                                        "off" {:exit 0 :out "false\n"}
                                        "items" {:exit 0 :out "(\n one,\n two\n)\n"}
                                        "name" {:exit 0 :out "other\n"}
                                        {:exit 1 :out ""})))]
    (let [steps (compat/macos-defaults "org.demo" "on" "bool" "true" "off" :bool "0"
                                       "items" "array" "(one,two)" "name" "string" "new"
                                       "unset" "string" "")]
      (is (= [true true true false false] (mapv #(boolean ((:skip-if %) {})) steps)))
      (is (= ["defaults" "write" "org.demo" "name" "-string" "new"] (:cmd (nth steps 3))))
      (is (thrown? Exception (compat/macos-defaults "org.demo" "on" "bool"))))))

(deftest btrfs-gates-and-creates-under-existing-ancestor
  (let [root (fs/create-temp-dir)
        target (str (fs/path root "new" "subvol"))
        link (fs/path root "link")
        ctx {:os "linux"}
        step (btrfs/ensure-btrfs-subvol ctx target)
        fstype (atom "btrfs")
        inode (atom "256")
        calls (atom [])]
    (try
      (with-redefs [fs/which identity
                    proc/process (fn [{:keys [cmd]}]
                                   (swap! calls conj cmd)
                                   (delay (case (first cmd)
                                            "stat" {:exit 0 :out (str (if (= "-f" (second cmd)) @fstype @inode) "\n")}
                                            "btrfs" (do (fs/create-dir (peek cmd)) {:exit 0}))))]
        (is (not ((:run-if (btrfs/ensure-btrfs-subvol {:os "darwin"} target)) {})))
        (is (empty? @calls))
        (with-redefs [fs/which (constantly nil)] (is (not ((:run-if step) ctx))))
        (reset! fstype "ext2/ext3")
        (is (not ((:run-if step) ctx)))
        (reset! fstype "btrfs")
        (is ((:run-if step) ctx))
        (is (= ["stat" "-f" "-c" "%T" (str root)] (peek @calls)))
        (is (not ((:skip-if step) ctx)))
        (is ((:fn step) ctx))
        (is (fs/directory? target))
        (is ((:skip-if step) ctx))
        (reset! inode "257")
        (is (not ((:skip-if step) ctx)))
        (fs/create-sym-link link target)
        (let [for-link (btrfs/ensure-btrfs-subvol ctx link)]
          (is (not ((:skip-if for-link) ctx)))
          (is (not ((:run-if for-link) ctx)))
          (is (nil? ((:fn for-link) ctx)))
          (is (fs/sym-link? link))
          (is (fs/directory? target)))
        (let [plain (fs/path root "plain")
              ensure-file (do (spit (str plain) "keep") (btrfs/ensure-btrfs-subvol ctx (str plain)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not a directory" ((:fn ensure-file) ctx)))
          (is (= "keep" (slurp (str plain))))))
      (finally (fs/delete-tree root)))))

(deftest btrfs-migration-preserves-contents-and-restores-on-create-failure
  (let [root (fs/create-temp-dir)
        dir (fs/create-dir (fs/path root "existing"))
        nested (fs/create-dir (fs/path dir ".nested"))
        file (fs/path nested "important")
        failing (atom true)
        step (btrfs/ensure-btrfs-subvol {:os "linux"} dir)]
    (try
      (spit (str file) "data")
      (with-redefs [proc/process (fn [{:keys [cmd]}]
                                   (delay
                                     (case (first cmd)
                                       "stat" {:exit 0 :out "1234\n"}
                                       "btrfs" (if @failing {:exit 1}
                                                   (do (fs/create-dir (peek cmd)) {:exit 0}))
                                       "mv" (let [[_ _ src dest] cmd]
                                              (fs/move src (fs/path dest (fs/file-name src)))
                                              {:exit 0}))))]
        (is (thrown-with-msg? Exception #"Could not create btrfs subvolume" ((:fn step) {})))
        (is (= "data" (slurp (str file))))
        (reset! failing false)
        ((:fn step) {})
        (is (= "data" (slurp (str file))))
        (is (= [dir] (fs/list-dir root))))
      (finally (fs/delete-tree root)))))

(deftest prompts-take-their-default-without-a-terminal
  (doseq [ctx (cond-> [{:dry-run true}] (nil? (System/console)) (conj {}))]
    (is (true? (ui/ask-yn ctx "Proceed?" :y)))
    (is (false? (ui/ask-yn ctx "Proceed?" :n)))
    (is (= "default" (ui/ask-input ctx "Value" "default")))))

(deftest host-overrides
  (let [root (fs/create-temp-dir)]
    (try
      (let [hostdir (fs/create-dirs (fs/path root "hosts" "demo"))
            file (fs/path hostdir "settings")]
        (spit (str file) "host-only")
        (is (= (str file) (system/host-file {:host "demo"} root "settings")))
        (is (nil? (system/host-file {:host "other"} root "settings")))
        (is (nil? (system/host-file {} root "settings"))))
      (finally (fs/delete-tree root)))))
