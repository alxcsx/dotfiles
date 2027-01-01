(ns core.unix.caffeinate-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- stub! [root name body]
  (let [path (str (fs/path root name))]
    (spit path (str "#!/usr/bin/env bash\n" body))
    (fs/set-posix-file-permissions path "rwx------")))

(deftest caffeinate-preserves-argv-and-status
  (when (= "Linux" (System/getProperty "os.name"))
    (fs/with-temp-dir [root {}]
      (let [bin (str (fs/absolutize "core/unix/bin/caffeinate"))
            env {"PATH" (str root ":" (System/getenv "PATH")) "BIN" bin}
            run! (fn [cmd] @(proc/process {:cmd cmd :extra-env env :in "" :out :string :err :string}))]
        (stub! root "setterm" "echo \"blank $2\"\n")
        (stub! root "systemd-inhibit" "shift 3\nprintf '<%s>\\n' \"$@\"\n[[ $1 = sleep ]] || exit 17\n")
        (let [{:keys [exit out]} (run! [bin])]
          (is (= 0 exit))
          (is (= ["<sleep>" "<infinity>"] (str/split-lines out))))
        (when-let [script (fs/which "script")]
          (let [{:keys [exit out]} (run! [(str script) "-qec" "\"$BIN\" -i -- worker 'two words' -s" "/dev/null"])]
            (is (= 17 exit))
            (is (= ["blank 0" "<worker>" "<two words>" "<-s>" "blank 1"] (str/split-lines out)))))))))
