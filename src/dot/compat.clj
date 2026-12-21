(ns dot.compat
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.system :as system]))

(declare gnu-packages default-value install-brew!)

(defn brew-prefix []
  (when-let [brew (pkg/brew-executable)]
    (case brew
      "/opt/homebrew/bin/brew" "/opt/homebrew"
      "/usr/local/bin/brew" "/usr/local"
      (let [{:keys [exit out]} @(proc/process {:cmd [brew "--prefix"] :out :string :err :discard})]
        (when (zero? exit) (not-empty (str/trim out)))))))

(defn compat-env [ctx]
  (let [path (or (get-in proc/*defaults* [:env "PATH"]) (os/env ctx "PATH") "")]
    (if-let [prefix (when (os/is-os ctx "darwin") (brew-prefix))]
      (let [original (if (seq path) (str/split path #":" -1) [])
            candidates (cons (str prefix "/bin") (map #(str prefix "/opt/" % "/libexec/gnubin") gnu-packages))
            present (into #{} original)
            added (remove present (filter fs/directory? candidates))]
        (str/join ":" (concat (reverse added) original)))
      path)))

(defn compat-ensure-deps [ctx]
  (if (os/is-os ctx "darwin")
    (into [{:desc "Install Homebrew"
            :skip-if (fn [_] (boolean (pkg/brew-executable)))
            :fn install-brew!}]
          (apply pkg/require-pkgs ctx gnu-packages))
    []))

(defn macos-defaults [domain & triples]
  (when-not (and (seq domain) (zero? (mod (count triples) 3)))
    (throw (ex-info "macos-defaults requires a domain and complete key/type/value triples" {:domain domain})))
  (mapv (fn [[key type value]]
          (let [type (str/replace (name type) #"^-" "")
                value (str value)
                expected (default-value type value)]
            {:desc (str "Set macOS default: " domain " -> " key " (" value ")")
             :cmd ["defaults" "write" domain key (str "-" type) value]
             :skip-if (fn [_]
                        (when-let [current (system/command-output ["defaults" "read" domain key])]
                          (= expected (default-value type current))))}))
        (partition 3 triples)))

(def ^:private gnu-packages ["gnu-sed" "coreutils" "grep" "gnu-tar" "findutils" "gawk" "make"])

(defn- default-value [type value]
  (case type
    "bool" (case (str/lower-case (str/trim value))
             ("1" "true") "true"
             ("0" "false") "false"
             value)
    ("array" "array-add") (str/replace value #"[\s()]" "")
    value))

(defn- install-brew! [{:keys [repo]}]
  (let [{:keys [exit out]} @(proc/process {:cmd ["curl" "-fsSL" "https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh"]
                                           :out :string :err :inherit})]
    (if (zero? exit)
      (:exit @(exec/process {:cmd ["/bin/bash" "-s"] :dir repo :in out :elevated? true
                             :extra-env {"NONINTERACTIVE" "1"} :out :inherit :err :inherit}))
      exit)))
