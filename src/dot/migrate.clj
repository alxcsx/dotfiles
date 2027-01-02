(ns dot.migrate
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.module :as module]
            [dot.os :as os]
            [dot.state :as state]
            [dot.step :as step]
            [dot.system :as system]))

(declare strip-old-zsh-blocks! stale-shell-links)

(defn run-pending!
  "Run, in order, the migrations ({:id :steps}) this host has not recorded, stopping at the first
  failure. Each is recorded only when it succeeds, and never on a dry run. Steps are numbered from
  `first-number`. Returns {:exit :next-number}."
  [{:keys [dry-run] :as ctx} first-number migrations]
  (loop [[{:keys [id steps] :as migration} & more] (remove #(state/migrated? ctx (:id %)) migrations)
         number first-number]
    (if-not migration
      {:exit 0 :next-number number}
      (let [{:keys [exit next-number]} (step/run-steps! (if dry-run :dry-run :run) ctx number (steps ctx))]
        (if (zero? exit)
          (do (when-not dry-run (state/record-migration! ctx id))
              (recur more next-number))
          {:exit exit :next-number next-number})))))

(defn module-migrations
  "The migrations in the module's migrations/ folder, oldest name first."
  [{:keys [module module-dir]}]
  (vec (for [file (sort-by str (fs/glob (fs/path module-dir "migrations") "*.clj"))]
         {:id (str module "/" (str/replace (str (fs/file-name file)) #"\.clj$" ""))
          :steps (fn [ctx] ((module/load-migration module-dir file) ctx))})))

(defn global-migrations
  "The installer's own cleanups, recorded once per host like a module's."
  [{:keys [dirs] :as ctx}]
  (let [zdot (or (not-empty (os/env ctx "ZDOTDIR"))
                 (fs/path (:config dirs) "zsh"))
        snippets (fs/path zdot ".dotsh")
        rc (fs/absolutize (fs/path zdot ".zshrc.local"))
        stale (delay (stale-shell-links (system/roots ctx) (fs/path zdot "conf.d")))
        migration (fn [id step] {:id (str "dot/" id) :steps (constantly [step])})]
    [(migration "2027-01-01-dotsh-snippets"
                {:desc "Remove obsolete .dotsh snippets"
                 :run-if (fn [_] (fs/directory? snippets))
                 :cmd ["rm" "-rf" (str snippets)]})
     (migration "2027-01-01-zshrc-local-blocks"
                {:desc "Strip old dotfiles blocks from .zshrc.local"
                 :run-if (fn [_] (and (fs/regular-file? rc)
                                      (re-find #">>> dotfiles .* module >>>" (slurp (str rc)))))
                 :backup (str rc)
                 :fn (fn [_] (strip-old-zsh-blocks! rc))})
     (migration "2027-01-01-shell-module-links"
                {:desc "Remove old or dangling shell module links"
                 :run-if (fn [_] (seq @stale))
                 :fn (fn [_] (run! fs/delete @stale))})]))

(defn- stale-shell-links
  "Links below conf.d that point into a checkout and are dangling or named after an old module name.
   An old name's dangling link counts wherever it points."
  [checkouts conf]
  (let [roots (distinct (mapcat (fn [root] [(str (fs/absolutize root) "/") (str (fs/real-path root) "/")]) checkouts))]
    (vec (for [kind ["env" "rc"]
               link (sort (fs/glob (fs/path conf kind) "*.zsh"))
               :when (fs/sym-link? link)
               :let [old? (contains? state/renamed (str/replace (str (fs/file-name link)) #"\.zsh$" ""))
                     ours? (some #(str/starts-with? (str (fs/read-link link)) %) roots)
                     dangling? (not (fs/exists? link))]
               :when (or (and old? (or ours? dangling?)) (and ours? dangling?))]
           link))))

(def ^:private old-zsh-block
  #"(?dm)^# >>> dotfiles .* module >>>(?:\n|\z)(?s:.*?)(?:^# <<< dotfiles .* module <<<(?:\n|\z)|\z)")

(defn- strip-old-zsh-blocks! [rc]
  (let [source (slurp (str rc) :encoding "ISO-8859-1")
        cleaned (str/replace source old-zsh-block "")]
    (when (not= source cleaned)
      ;; Replace the entry, not its referent, as sed -i did.
      (let [tmp (fs/create-temp-file {:dir (fs/parent rc) :prefix ".zshrc.local."})]
        (try
          (fs/copy rc tmp {:copy-attributes true :replace-existing true})
          (let [mode (fs/get-attribute tmp "unix:mode")
                writable? (bit-test mode 7)]
            (when-not writable? (fs/set-attribute tmp "unix:mode" (int (bit-set mode 7))))
            (spit (str tmp) cleaned :encoding "ISO-8859-1")
            (when-not writable? (fs/set-attribute tmp "unix:mode" mode)))
          (fs/move tmp rc {:atomic-move true :replace-existing true})
          (finally (fs/delete-if-exists tmp)))))))
