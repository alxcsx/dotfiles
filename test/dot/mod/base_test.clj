(ns dot.mod.base-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.main :as main]
            [dot.module :as module]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.systemd :as systemd]))

(declare repo make-env cli modules)

(deftest manifests-satisfy-contract
  (doseq [m modules]
    (testing m
      (let [manifest (module/load-module (str (fs/path repo m)))]
        (is (map? manifest))
        (is (vector? (:depends manifest)))
        (is (vector? (:os manifest)))
        (is (fn? (:requires manifest)))
        (is (fn? (:install manifest)))))))

(deftest plan-matches-expected-order
  (fs/with-temp-dir [root {}]
    (testing "janga"
      (let [{:keys [exit out err]} (cli (make-env root {:host "janga"}) "--plan" "install")]
        (is (zero? exit) err)
        (is (= "zsh\ndev\nkitty\nemacs\nunix_base\narch_desktop\nai\nlocal-ai\n" out))))
    (testing "derby"
      (let [{:keys [exit out err]} (cli (make-env root {:host "derby"}) "--plan" "install")]
        (is (zero? exit) err)
        (is (= "zsh\ndev\nai\nlocal-ai\nunix_base\narch_server\n" out))))
    (testing "macos"
      (let [{:keys [exit out err]} (cli (make-env root {:os "darwin" :distro "macos" :host "mac"})
                                        "--plan" "install" "macos")]
        (is (zero? exit) err)
        (is (= "unix_base\nmacos\n" out))))))

(deftest dry-run-step-sequences
  (fs/with-temp-dir [root {}]
    (let [linux-env (make-env root {:os "linux" :distro "arch" :host "janga"})]
      (doseq [m ["unix_base" "zsh" "kitty" "emacs"]]
        (testing (str "linux dry-run " m)
          (let [{:keys [exit err]} (cli linux-env "--dry-run" "--no-deps" "install" m)]
            (is (zero? exit) err)
            (is (str/includes? err (str "=== [ Module: " m " ] ===")))))))

    (let [mac-env (make-env root {:os "darwin" :distro "macos" :host "mac"})]
      (testing "darwin/macos dry-run macos"
        (let [{:keys [exit err]} (cli mac-env "--dry-run" "--no-deps" "install" "macos")]
          (is (zero? exit) err)
          (is (str/includes? err "=== [ Module: macos ] ==="))
          (is (str/includes? err "com.apple.dock"))
          (is (str/includes? err "Build and sign Emacs Client.app"))
          (is (str/includes? err "Install and load org.gnu.Emacs LaunchAgent"))))

      (testing "darwin/macos dry-run macos/emacs-client"
        (let [ec-dir (str (fs/path repo "macos" "emacs-client"))
              manifest (module/load-module ec-dir)
              ctx (assoc mac-env :module "macos/emacs-client" :module-dir ec-dir :dry-run true)
              req (step/run-steps! :dry-run ctx ((:requires manifest) ctx))
              inst (step/run-steps! :dry-run ctx (:next-number req) ((:install manifest) ctx))]
          (is (zero? (:exit req)))
          (is (zero? (:exit inst)))
          (is (= ["Build and sign Emacs Client.app" "Install and load org.gnu.Emacs LaunchAgent"]
                 (mapv :desc (:results inst)))))))))

(deftest unix-base-restarts-services-only-when-resolv-newly-linked
  (fs/with-temp-dir [root {}]
    (let [manifest (module/load-module (str (fs/path repo "unix_base")))
          ctx (assoc (make-env root {:os "linux" :distro "arch" :host "janga"})
                     :module "unix_base"
                     :module-dir (str (fs/path repo "unix_base")))
          ssh-dir (fs/path (get-in ctx [:dirs :home]) ".ssh")]
      ;; an existing key skips the interactive SSH key prompt
      (fs/create-dirs ssh-dir)
      (spit (str (fs/path ssh-dir "id_test.pub")) "")
      (testing "restarts active services after linking /etc/resolv.conf"
        (let [linked? (atom false)
              ran (atom [])]
          (with-redefs-fn
            {(ns-resolve 'unix-base 'stub-linked?) (fn [_] @linked?)
             #'systemd/unit-active? (fn ([_ unit] (= unit "tailscaled")) ([_ _ unit] (= unit "tailscaled")))
             #'proc/process (fn [{:keys [cmd]}]
                              (swap! ran conj cmd)
                              (when (= ["sudo" "-n" "ln"] (take 3 cmd))
                                (reset! linked? true))
                              (delay {:exit 0 :out "" :err ""}))}
            (fn []
              (let [{:keys [exit results]} (step/run-steps! :run ctx ((:install manifest) ctx))
                    statuses (into {} (map (juxt :desc :status)) results)]
                (is (zero? exit))
                (is (= :ok (get statuses "Point /etc/resolv.conf to systemd-resolved stub")))
                (is (= :ok (get statuses "Restart tailscaled for systemd-resolved DNS")))
                (is (= :noop (get statuses "Restart NetworkManager for systemd-resolved DNS")))
                (is (some #(= ["sudo" "-n" "systemctl" "restart" "tailscaled"] %) @ran)))))))
      (testing "skips restarts when /etc/resolv.conf was already linked"
        (let [ran (atom [])]
          (with-redefs-fn
            {(ns-resolve 'unix-base 'stub-linked?) (constantly true)
             #'systemd/unit-active? (constantly true)
             #'proc/process (fn [{:keys [cmd]}]
                              (swap! ran conj cmd)
                              (delay {:exit 0 :out "" :err ""}))}
            (fn []
              (let [{:keys [exit results]} (step/run-steps! :run ctx ((:install manifest) ctx))
                    statuses (into {} (map (juxt :desc :status)) results)]
                (is (zero? exit))
                (is (= :skipped (get statuses "Point /etc/resolv.conf to systemd-resolved stub")))
                (is (= :noop (get statuses "Restart tailscaled for systemd-resolved DNS")))
                (is (= :noop (get statuses "Restart NetworkManager for systemd-resolved DNS")))
                (is (not-any? #(= "restart" (nth % 2 nil)) @ran))))))))))

(deftest starship-updates-even-when-the-binary-exists
  (fs/with-temp-dir [root {}]
    (let [ctx (assoc (make-env root {:distro "debian"}) :module "zsh")
          manifest (module/load-module (str (fs/path repo "zsh")))
          install (last ((:requires manifest) ctx))
          calls (atom [])]
      (with-redefs [fs/which (constantly "/usr/local/bin/starship")
                    proc/process (fn [{:keys [cmd in]}]
                                   (swap! calls conj [cmd in])
                                   (delay {:exit 0 :out "fixture installer"}))]
        (binding [*err* (java.io.StringWriter.)]
          (is (zero? (:exit (step/run-steps! :run ctx [install])))))
        (is (= [["curl" "-fsSL" "https://starship.rs/install.sh"]
                ["sh" "-s" "--" "-y" "--bin-dir" (get-in ctx [:dirs :bin])]]
               (mapv first @calls)))
        (is (= "fixture installer" (second (peek @calls)))))
      (with-redefs [pkg/pkg-installed? (fn [_ package] (= "starship" package))
                    proc/process (fn [_] (throw (ex-info "Unexpected installer" {})))]
        (binding [*err* (java.io.StringWriter.)]
          (is (= :skipped (get-in (step/run-steps! :run ctx [(last ((:requires manifest) (assoc ctx :distro "arch")))])
                                  [:results 0 :status]))))))))

(def ^:private repo (str (fs/canonicalize ".")))

(defn- make-env [root {:keys [os distro host]}]
  (let [vars {"HOME" (str (fs/path root "home"))
              "XDG_CONFIG_HOME" (str (fs/path root "config"))
              "XDG_CACHE_HOME" (str (fs/path root "cache"))
              "XDG_DATA_HOME" (str (fs/path root "data"))
              "XDG_BIN_HOME" (str (fs/path root "bin"))
              "XDG_STATE_HOME" (str (fs/path root "state"))
              "DOT_OS" (or os "linux")
              "DOT_DISTRO" (or distro "arch")}
        base (os/platform vars)]
    (assoc base
           :repo repo
           :host (or host "janga"))))

(defn- cli [env & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err]
               (main/run-cli! (vec args) (constantly env)))]
    {:exit exit :out (str out) :err (str err)}))

(def ^:private modules
  ["unix_base" "zsh" "kitty" "emacs" "macos" "macos/emacs-client"])
