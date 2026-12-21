(ns dot.compat-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.test :refer [deftest is]]
            [dot.compat :as compat]))

(deftest brew-discovery
  (with-redefs [fs/executable? #{"/opt/homebrew/bin/brew" "/usr/local/bin/brew"}
                fs/which (constantly nil)]
    (is (= "/opt/homebrew" (compat/brew-prefix))))
  (with-redefs [fs/executable? #{"/usr/local/bin/brew"}]
    (is (= "/usr/local" (compat/brew-prefix))))
  (with-redefs [fs/executable? (constantly false)
                fs/which {"brew" "/custom/bin/brew"}
                proc/process (fn [{:keys [cmd]}]
                               (is (= ["/custom/bin/brew" "--prefix"] cmd))
                               (delay {:exit 0 :out "/custom\n"}))]
    (is (= "/custom" (compat/brew-prefix))))
  (with-redefs [fs/executable? (constantly false) fs/which (constantly nil)]
    (is (nil? (compat/brew-prefix)))))

(deftest path-includes-existing-gnu-bins-without-duplicates
  (let [root (fs/create-temp-dir)]
    (try
      (let [bin (fs/create-dirs (fs/path root "bin"))
            core (fs/create-dirs (fs/path root "opt" "coreutils" "libexec" "gnubin"))
            grep (fs/create-dirs (fs/path root "opt" "grep" "libexec" "gnubin"))
            path (str bin ":/usr/bin:")
            ctx {:os "darwin" :env {"PATH" path}}]
        (with-redefs [compat/brew-prefix (constantly (str root))]
          (is (= (str grep ":" core ":" path) (compat/compat-env ctx))))
        (with-redefs [compat/brew-prefix (constantly nil)]
          (is (= path (compat/compat-env ctx))))
        (with-redefs [compat/brew-prefix (fn [] (throw (ex-info "Unexpected brew probe" {})))]
          (is (= path (compat/compat-env (assoc ctx :os "linux"))))))
      (finally (fs/delete-tree root)))))

(deftest brew-is-available-to-later-steps-without-path-mutation
  (let [ctx {:repo "." :os "darwin" :distro "macos"}
        installed (atom false)
        calls (atom [])
        binary "/opt/homebrew/bin/brew"
        [brew packages] (compat/compat-ensure-deps ctx)]
    (is (= [] (compat/compat-ensure-deps {:os "linux"})))
    (with-redefs [fs/executable? #(and @installed (= binary %))
                  fs/which #(when (and @installed (= binary %)) %)
                  proc/process (fn [{:keys [cmd in extra-env] :as opts}]
                                 (swap! calls conj opts)
                                 (delay (case (first cmd)
                                          "curl" {:exit 0 :out "installer payload"}
                                          "/bin/bash" (do (is (= "installer payload" in))
                                                          (is (= {"NONINTERACTIVE" "1"} extra-env))
                                                          (reset! installed true)
                                                          {:exit 0})
                                          "/opt/homebrew/bin/brew" {:exit (if (and (= "ls" (second cmd))
                                                                                   (= "grep" (peek cmd)))
                                                                            1 0)})))]
      (is (false? ((:skip-if brew) ctx)))
      (is (= 0 ((:fn brew) ctx)))
      (is ((:skip-if brew) ctx))
      (is (not ((:skip-if packages) ctx)))
      (is (= 0 ((:fn packages) ctx)))
      (is (= [binary "install" "grep"] (:cmd (peek @calls)))))))
