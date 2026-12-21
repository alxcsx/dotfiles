(ns ops.caffeinate-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest caffeinate-preserves-argv-and-status
  (when-let [zsh (and (= "Linux" (System/getProperty "os.name")) (fs/which "zsh"))]
    (fs/with-temp-dir [root {}]
      (let [fixture (str (fs/path root "fixture.zsh"))
            env {"ZSH_BIN" (str zsh) "FIXTURE" fixture
                 "ALIASES" (str (fs/absolutize "zsh/modules/aliases.zsh"))}
            run! (fn [cmd] @(proc/process {:cmd cmd :extra-env env :in "" :out :string :err :string}))]
        (spit fixture "compdef() { :; }
herdr() { :; }
source \"$ALIASES\"
setterm() { print -r -- \"blank $2\"; return 42; }
systemd-inhibit() {
  [[ $3 = -- ]] || return 99
  shift 3
  printf '<%s>\\n' \"$@\"
  [[ $1 = sleep ]] || return 17
}
if [[ -t 1 ]]; then
  caffeinate -i -- worker 'two words' -s
else
  caffeinate
fi
")
        (let [{:keys [exit out]} (run! [(str zsh) "-f" fixture])]
          (is (= 0 exit))
          (is (= ["<sleep>" "<infinity>"] (str/split-lines out))))
        (when-let [script (fs/which "script")]
          (let [{:keys [exit out]} (run! [(str script) "-qec" "\"$ZSH_BIN\" -f \"$FIXTURE\"" "/dev/null"])]
            (is (= 17 exit))
            (is (= ["blank 0" "<worker>" "<two words>" "<-s>" "blank 1"] (str/split-lines out)))))))))
