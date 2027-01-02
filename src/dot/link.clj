(ns dot.link
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [dot.os :as os]
            [dot.system :as system]
            [dot.systemd :as systemd]))

(declare dangling? resolved-target removal-step file-steps files-under resolved-path inside?)

(defn ensure-dir [& dirs]
  (when (seq dirs)
    {:desc (str "Create directories: " (str/join " " dirs))
     :skip-if (fn [_] (every? fs/directory? dirs))
     :cmd (into ["mkdir" "-p"] (map str) dirs)}))

(defn remove-stale-links [& paths]
  (removal-step "Remove stale links" (fn [_ path] (dangling? path)) paths))

(defn remove-link-if [path]
  {:desc (str "Remove link " path)
   :run-if (fn [_] (fs/sym-link? path))
   :cmd ["rm" "--" (str path)]})

(defn link-file
  ([target dest] (link-file {} target dest))
  ([{:keys [desc]} target dest]
   (file-steps (or desc (str "Symlink " (fs/file-name target))) true target dest)))

(defn link-files [src-dir dest-dir & entries]
  (let [src-dir (fs/absolutize src-dir)]
    (into [] (mapcat (fn [entry]
                       (let [[src dest] (str/split entry #"=" 2)]
                         (link-file (fs/path src-dir src) (fs/path dest-dir (or dest src))))))
          entries)))

(defn link-dir-content
  "Link the files of src-dir into dest-dir. A vector of folders is combined, the later one winning."
  ([src-dir dest-dir] (link-dir-content {} src-dir dest-dir))
  ([{:keys [backup prune] :or {backup true}} src-dir dest-dir]
   (let [srcs (mapv fs/real-path (if (sequential? src-dir) src-dir [src-dir]))
         files (into (sorted-map)
                     (for [src srcs
                           file (files-under src #(fs/regular-file? % {:nofollow-links true}))]
                       [(str (fs/relativize src file)) file]))
         steps (into []
                     (mapcat (fn [[rel file]]
                               (let [dest (fs/path dest-dir rel)]
                                 (file-steps (str "Link " rel " (" file " -> " dest ")")
                                             backup file dest))))
                     files)]
     (if (and prune (fs/directory? dest-dir))
       (let [paths (files-under (fs/real-path dest-dir) dangling?)
             owned? (fn [ctx link]
                      (when (dangling? link)
                        (let [target (resolved-path (resolved-target link (fs/read-link link)) 40)]
                          (some #(inside? target %)
                                (concat srcs (map (fn [root] (resolved-path (fs/absolutize root) 40))
                                                  (system/roots ctx)))))))]
         (cond-> steps (seq paths) (conj (removal-step "Prune stale links" owned? paths))))
       steps))))

(defn link-shell-module [{:keys [dirs] :as ctx} module-name module-dir]
  (let [module-dir (fs/absolutize module-dir)
        zdot (os/env ctx "ZDOTDIR")
        conf (fs/path (or (not-empty zdot) (fs/path (:config dirs) "zsh")) "conf.d")
        repos (mapv fs/real-path (system/roots ctx))
        check! (fn [dir]
                 (when (some #(inside? (resolved-path (fs/absolutize dir) 40) %) repos)
                   (throw (ex-info (str dir " resolves inside the repo; refusing to link shell modules")
                                   {:dir dir}))))]
    (check! conf)
    (into [] (mapcat (fn [kind]
                       (let [snippet (system/resource ctx module-dir (str "shell/" kind ".zsh"))
                             dest-dir (fs/path conf kind)]
                         (when (and snippet (fs/regular-file? snippet))
                           (check! dest-dir)
                           (link-file {:desc (str "Shell module '" module-name "' (" kind ")")}
                                      snippet (fs/path dest-dir (str module-name ".zsh")))))))
          ["env" "rc"])))

(defn link-units
  ([ctx src-dir] (link-units ctx {} src-dir))
  ([{:keys [dirs] :as ctx} opts src-dir]
   (let [src (fs/absolutize src-dir)
         units (when (fs/directory? src)
                 (filter #(and (fs/regular-file? %)
                               (re-find #"\.(service|timer)$" (str (fs/file-name %))))
                         (sort (fs/list-dir src))))]
     (if (seq units)
       (conj (into [] (mapcat #(link-file % (fs/path (:units dirs) (fs/file-name %)))) units)
             (systemd/systemd-reload ctx opts))
       []))))

(defn- dangling? [path]
  (and (fs/sym-link? path) (not (fs/exists? path))))

(defn- resolved-target [link target]
  (if (fs/absolute? target) (fs/path target)
      (fs/path (fs/parent (fs/absolutize link)) target)))

(defn- removal-step [desc pred paths]
  {:desc desc
   :skip-if (fn [ctx] (not-any? #(pred ctx %) paths))
   :fn (fn [ctx]
         (doseq [path paths :when (pred ctx path)]
           (fs/delete path)))})

(defn- check-dest! [target dest]
  (when (and (fs/directory? dest) (not (fs/sym-link? dest)))
    (throw (ex-info (str "Refusing to replace directory " dest " with a symlink to " target)
                    {:target target :dest dest}))))

(defn- file-steps [desc backup target dest]
  (check-dest! target dest)
  (let [parent (fs/parent (fs/absolutize dest))
        referent (resolved-target dest target)]
    (cond-> []
      (not (fs/directory? parent)) (conj (ensure-dir parent))
      ;; The step runner backs up referents; a dangling link has no referent to copy.
      (and backup (dangling? dest)) (conj (remove-stale-links dest))
      true (conj {:desc desc :backup backup :cmd ["ln" "-sfn" (str target) (str dest)]
                  :skip-if (fn [_]
                             (check-dest! target dest)
                             (and (fs/exists? referent) (fs/exists? dest)
                                  (= (fs/real-path referent) (fs/real-path dest))))}))))

(defn files-under
  ([dir] (files-under dir #(fs/regular-file? % {:nofollow-links true})))
  ([dir accept?] (sort (filter accept? (fs/glob dir "**" {:hidden true :follow-links false})))))

(defn linked?
  "True when `dir` holds a link to the `entry` of `src-dir`; entry is \"file\" or \"file=name\" like link-files."
  [src-dir entry dir]
  (let [[from to] (str/split entry #"=" 2)
        dest (fs/path dir (or to (fs/file-name from)))]
    (and (fs/exists? dest) (fs/same-file? (fs/path src-dir from) dest))))

(defn- resolved-path
  "Resolve existing ancestors and symlinks even when the final target is missing."
  [path hops]
  (cond
    (zero? hops) nil
    (fs/exists? path) (fs/real-path path)
    :else (when-let [parent (some-> (fs/parent path) (resolved-path hops))]
            (let [child (fs/normalize (fs/path parent (fs/file-name path)))]
              (if (fs/sym-link? child)
                (resolved-path (resolved-target child (fs/read-link child)) (dec hops))
                child)))))

(defn- inside? [path root]
  (and path root (fs/starts-with? path root)))
