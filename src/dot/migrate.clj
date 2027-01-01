(ns dot.migrate
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.module :as module]
            [dot.os :as os]
            [dot.state :as state]
            [dot.step :as step]))

(declare strip-old-zsh-blocks! stale-shell-links)

(defn run-pending!
  "Run, in order, the migrations ({:id :steps}) this host has not recorded, stopping at the first
  failure. Each is recorded only when it succeeds, and never on a dry run. Returns an exit status."
  [{:keys [dry-run] :as ctx} migrations]
  (loop [[{:keys [id steps] :as migration} & more] (remove #(state/migrated? ctx (:id %)) migrations)]
    (if-not migration
      0
      (let [exit (:exit (step/run-steps! (if dry-run :dry-run :run) ctx (steps ctx)))]
        (if (zero? exit)
          (do (when-not dry-run (state/record-migration! ctx id))
              (recur more))
          exit)))))

(defn module-migrations
  "The migrations in the module's migrations/ folder, oldest name first."
  [{:keys [module module-dir]}]
  (vec (for [file (sort-by str (fs/glob (fs/path module-dir "migrations") "*.clj"))]
         {:id (str module "/" (str/replace (str (fs/file-name file)) #"\.clj$" ""))
          :steps (fn [ctx] ((module/load-migration module-dir file) ctx))})))

(defn migration-steps [{:keys [dirs repo] :as ctx}]
  (let [zdot (or (not-empty (os/env ctx "ZDOTDIR"))
                 (fs/path (:config dirs) "zsh"))
        snippets (fs/path zdot ".dotsh")
        rc (fs/absolutize (fs/path zdot ".zshrc.local"))
        stale (delay (stale-shell-links repo (fs/path zdot "conf.d")))]
    [{:desc "Remove obsolete .dotsh snippets"
      :run-if (fn [_] (fs/directory? snippets))
      :cmd ["rm" "-rf" (str snippets)]}
     {:desc "Strip old dotfiles blocks from .zshrc.local"
      :run-if (fn [_] (and (fs/regular-file? rc)
                           (re-find #">>> dotfiles .* module >>>" (slurp (str rc)))))
      :backup (str rc)
      :fn (fn [_] (strip-old-zsh-blocks! rc))}
     {:desc "Remove old or dangling shell module links"
      :run-if (fn [_] (seq @stale))
      :fn (fn [_] (run! fs/delete @stale))}]))

(defn- stale-shell-links
  "Links below conf.d that point into the repo and are dangling or named after an old module name.
   An old name's dangling link counts wherever it points."
  [repo conf]
  (let [roots (when repo (distinct [(str (fs/absolutize repo) "/") (str (fs/real-path repo) "/")]))]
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
