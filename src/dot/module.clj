(ns dot.module
  "The module DSL. A module.clj reads top to bottom:

     (dot.module/defmodule extra.kitty
       {:os #{:linux :macos}           ; omit for any OS
        :needs [dev/base]              ; hard dependencies
        :after [core/zsh]              ; order only
        :packages [\"linux:kitty\"]      ; installed before anything else
        :require [[babashka.fs :as fs]]})
     (requires step...)                ; optional, runs after :packages
     (install step...)

   Steps may be nested in vectors and may be nil; a shell/ folder is linked automatically.
   Sections below: header, loading, steps, verbs. Running the steps stays in dot.step."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [dot.exec :as exec]
            [dot.link :as link]
            [dot.os :as os]
            [dot.pkg :as pkg]
            [dot.step :as step]
            [dot.system :as system]))

(def ^:dynamic *ctx* "The run context, bound while steps are built and while they run." nil)
(def ^:dynamic *loading* "Atom collecting the module being loaded." nil)

;; --- header ---

(def verbs
  "Names every module can use without requiring them."
  '[requires install step sh sh-interactive ok? out which on os? ctx here host-file home config bin data cache state-home units
    mkdir link link-tree shell-links packages mise uv run-now!
    migration merge-json-step])

(defn declare-header! [header]
  (swap! *loading* assoc :header header))

(def ^:private header-keys #{:os :needs :after :packages :require})

(defmacro defmodule
  "Replace the ns form: create the namespace with the verbs referred and record the header."
  [module-name {:keys [os needs after packages] extra :require :as header}]
  (when-let [unknown (seq (remove header-keys (keys header)))]
    (throw (ex-info (str "Unknown header keys in " module-name ": " (str/join " " unknown)) {})))
  (let [edges (fn [kind modules] (for [m modules] {:to (str m) :kind kind}))]
    `(do (~'ns ~module-name (:require [dot.module :refer ~verbs] ~@extra))
         (declare-header! {:depends ~(vec (concat (edges :hard needs) (edges :order-only after)))
                           :os ~(vec (sort (map name os)))
                           :packages ~(vec packages)}))))

(defmacro defmigration
  "The header of a migration file: a namespace with the verbs referred."
  [migration-name {extra :require}]
  `(~'ns ~migration-name (:require [dot.module :refer ~verbs] ~@extra)))

(defn add-phase! [phase build]
  (swap! *loading* assoc phase build))

(defmacro requires [& steps]
  `(add-phase! :requires (fn [] [~@steps])))

(defmacro install [& steps]
  `(add-phase! :install (fn [] [~@steps])))

(defmacro checks
  "Manual steps `./dotsh doctor` looks for: read-only {:desc \"what to do\" :ok done?} maps.
   Call it as dot.module/checks. Only doctor evaluates them."
  [& forms]
  `(add-phase! :checks (fn [] [~@forms])))

;; --- loading ---

(declare packages shell-links layers)

(defn- flat [steps]
  (into [] (remove nil?) (flatten steps)))

(defn- build
  "Call `steps-fn` with ctx bound. A ctx that already has :module-dir keeps it."
  [ctx dir steps-fn]
  (binding [*ctx* (update ctx :module-dir #(or % dir))]
    (flat (steps-fn))))

(defn- link-name
  "The name of the module's shell snippet links: its full name with - for /."
  [{:keys [module module-dir]}]
  (str/replace (or module (str (fs/file-name module-dir))) "/" "-"))

(defn- load-source
  "load-file, with the file, and the line and column when known, in front of the error."
  [file]
  (try
    (load-file (str file))
    (catch Exception e
      (let [{:keys [line column]} (ex-data e)]
        (throw (ex-info (str file (when line (str ":" line ":" column)) ": " (ex-message e))
                        {:file (str file)}
                        e))))))

(defn- add-src!
  "Put the module's src/, when it has one, on the classpath."
  [dir]
  (let [src (fs/path dir "src")]
    (when (fs/directory? src)
      (cp/add-classpath (str src)))))

(defmacro migration
  "The steps of one <module>/migrations/<yyyy-mm-dd>-<name>.clj file, run once per host."
  [& steps]
  `(add-phase! :migration (fn [] [~@steps])))

(defn load-migration
  "Load a migration file of the module in `dir` into (fn [ctx] steps)."
  [dir file]
  (let [loading (atom {})]
    (add-src! dir)
    (binding [*loading* loading]
      (load-source file))
    (let [steps-fn (:migration @loading)]
      (when-not steps-fn
        (throw (ex-info (str "Invalid migration: " file) {:file (str file)})))
      (fn [ctx]
        (build ctx (str dir) steps-fn)))))

(defn load-module
  "Load dir/module.clj into {:depends :os} plus :requires, :install and :checks, each a (fn [ctx] items)."
  [dir]
  (let [dir (str (fs/absolutize dir))
        file (str (fs/path dir "module.clj"))
        loading (atom {})]
    (add-src! dir)
    (binding [*loading* loading]
      (load-source file))
    (let [{:keys [header] requires-fn :requires install-fn :install checks-fn :checks} @loading]
      (when-not (and header install-fn)
        (throw (ex-info (str "Invalid module contract: " file) {:file file})))
      {:depends (:depends header)
       :os (:os header)
       :checks (fn [ctx]
                 (if checks-fn (build ctx dir checks-fn) []))
       :requires (fn [ctx]
                   (build ctx dir #(vector (apply packages (:packages header))
                                           (when requires-fn (requires-fn)))))
       :install (fn [ctx]
                  (build ctx dir #(vector (install-fn)
                                          (when (seq (layers "shell"))
                                            (shell-links (link-name *ctx*) (:module-dir *ctx*))))))})))

;; --- steps ---

(defn argv [& args]
  (mapv str (flatten args)))

(defn- plain-command?
  "A lone (sh \"prog\" ...) without an options map becomes a :cmd step, shown in full by --dry-run."
  [body]
  (let [[form & more] body]
    (and (nil? more) (seq? form) (= 'sh (first form)) (not (map? (second form))))))

(defmacro in-ctx
  "Delay body into a function of the run context."
  [& body]
  `(fn [run-ctx#] (binding [*ctx* run-ctx#] ~@body)))

(defmacro step
  "(step desc :when expr :unless expr :ask map :interactive true :backup path body...)
   The body, including every sh argument, is evaluated only when the step runs (or, for a
   plain (sh ...), is shown by --dry-run). An integer result is its exit status, false fails."
  [desc & forms]
  (let [pairs (take-while (comp keyword? first) (partition 2 forms))
        opts (into {} (map vec) pairs)
        body (drop (* 2 (count pairs)) forms)]
    `(cond-> {:desc ~desc}
       true (merge ~(if (plain-command? body)
                      {:cmd `(in-ctx (argv ~@(rest (first body))))}
                      {:fn `(in-ctx ~@body)}))
       ~(contains? opts :when) (assoc :run-if (in-ctx ~(:when opts)))
       ~(contains? opts :unless) (assoc :skip-if (in-ctx ~(:unless opts)))
       ~(contains? opts :ask) (assoc :ask (in-ctx ~(:ask opts)))
       ~(contains? opts :interactive) (assoc :interactive ~(:interactive opts))
       ~(contains? opts :backup) (assoc :backup ~(:backup opts)))))

;; --- verbs ---

(defn ctx [] *ctx*)

(defn os? [& names]
  (apply os/is-os *ctx* (map name names)))

(defmacro on
  "Steps that exist only on the given OS or distro."
  [os-name & steps]
  `(when (os? ~os-name) [~@steps]))

(defn- under [dir-key parts]
  (apply fs/path (get-in *ctx* [:dirs dir-key]) parts))

(defn home [& parts] (under :home parts))
(defn config [& parts] (under :config parts))
(defn bin [& parts] (under :bin parts))
(defn data [& parts] (under :data parts))
(defn cache [& parts] (under :cache parts))
(defn state-home [& parts] (under :state-home parts))
(defn units [& parts] (under :units parts))

(defn here
  "A path inside the module folder. Use resource for a file the config root may replace."
  [& parts]
  (apply fs/path (:module-dir *ctx*) parts))

(defn host-file
  "This host's copy of rel-path, from the config root's hosts/<host>/<module>/, or nil."
  [rel-path]
  (system/host-file *ctx* (:module-dir *ctx*) rel-path))

(defn resource
  "The copy of rel that applies on this host: the config root's hosts/<host>/<module>/rel, then its
   overrides/<module>/rel, then the module's own; nil when there is none. Call it as dot.module/resource."
  [rel]
  (system/resource *ctx* (:module-dir *ctx*) rel))

(defn layers
  "Every copy of rel, the module's own first, for folders whose files are combined."
  [rel]
  (system/layers *ctx* (:module-dir *ctx*) rel))

(defn which [program]
  (boolean (exec/which program)))

(defn out
  "Trimmed stdout of a command, or nil when it fails."
  [& args]
  (system/command-output (apply argv args)))

(defn sh
  "Run a command from the repo and return its exit status. An optional leading map takes
   :env plus any process option, e.g. {:in :inherit :out :inherit}."
  [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])
        {:keys [env]} opts]
    (exec/run-command! *ctx* (apply argv args)
                       (cond-> (dissoc opts :env) env (assoc :extra-env env)))))

(defn sh-interactive
  "sh with the terminal attached, for commands that prompt. Takes the same optional leading map."
  [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])]
    (apply sh (merge {:in :inherit :out :inherit :err :inherit} opts) args)))

(defn ok?
  "True when the command exists and succeeds."
  [& args]
  (exec/probe-ok? (apply argv args)))

(defn mkdir [& dirs]
  (apply link/ensure-dir dirs))

(defn- from-module
  "An absolute src as is; else the module file that applies here."
  [src]
  (cond
    (fs/absolute? src) (fs/path src)
    :else (fs/path (or (resource (str src)) (here src)))))

(defn link
  "(link src... :into dir) links each file under its own name; (link src :to dest) names it.
   Sources are relative to the module folder, unless the config root overrides them. :desc overrides the step name."
  [& args]
  (let [[sources opts] (split-with (complement keyword?) args)
        {:keys [into to desc]} (apply hash-map opts)]
    (when-not (if to (= 1 (count sources)) into)
      (throw (ex-info "link needs :into dir, or :to dest with one source" {:args args})))
    (vec (for [src sources]
           (link/link-file {:desc desc} (from-module src) (or to (fs/path into (fs/file-name src))))))))

(defn link-tree
  "Link every file below src into dest, a config-root file replacing the module's one of the same
   name. Options: :backup (default true), :prune."
  [src dest & {:as opts}]
  (link/link-dir-content (or opts {})
                         (or (when-not (fs/absolute? src) (seq (layers (str src))))
                             (from-module src))
                         dest))

(defn shell-links
  "Link dir/shell/{env,rc}.zsh into zsh's conf.d as `module-name`."
  [module-name dir]
  (link/link-shell-module *ctx* module-name (from-module dir)))

(defn packages [& names]
  (apply pkg/require-pkgs *ctx* names))

(defn mise
  ([tool] (mise tool "latest"))
  ([tool version] (pkg/mise-install-step tool version)))

(defn uv [& tools]
  (mapv pkg/uv-tool-step tools))

(defn run-now!
  "Run steps from inside another step, stopping at the first failure; returns the exit status."
  [& steps]
  (:exit (step/run-steps! :run (assoc (dissoc *ctx* :counted?) :halt? true) (flat steps))))

;; --- JSON settings ---

(defn read-json-map
  "The JSON object in the file, or {} when there is none."
  [path]
  (if (and path (fs/regular-file? path))
    (let [parsed (json/parse-string (slurp (str path)))]
      (if (map? parsed) parsed {}))
    {}))

(defn deep-merge-patch
  "RFC 7396 JSON Merge Patch: recursively merge maps, replacing non-maps and vectors,
   and removing keys whose patch value is nil."
  [target patch]
  (if (map? patch)
    (reduce-kv (fn [m k v]
                 (if (nil? v)
                   (dissoc m k)
                   (assoc m k (if (map? v)
                                (deep-merge-patch (let [cur (get m k)] (if (map? cur) cur {})) v)
                                v))))
               (if (map? target) target {})
               patch)
    patch))

(defn merged-json-state
  "Compute {:before map :after map} for merging module rel-path (or its override, and the optional
  host overlay) into dest."
  [{:keys [module-dir] :as ctx} rel-path dest]
  (let [before (read-json-map dest)
        base (read-json-map (system/override ctx module-dir rel-path))
        overlay-path (system/host-file ctx module-dir rel-path)
        after (cond-> (deep-merge-patch before base)
                overlay-path (deep-merge-patch (read-json-map overlay-path)))]
    {:before before :after after}))

(defn merge-json-step
  "Return a step that deep-merges rel-path (and optional host overlay) into dest."
  [desc rel-path dest]
  (step desc
    :unless (let [{:keys [before after]} (merged-json-state (ctx) rel-path dest)]
              (= before after))
    (let [{:keys [before after]} (merged-json-state (ctx) rel-path dest)]
      (when (not= before after)
        (fs/create-dirs (fs/parent dest))
        (spit (str dest) (str (json/generate-string after {:pretty true}) "\n"))))))
