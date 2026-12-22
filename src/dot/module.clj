(ns dot.module
  "The module DSL. A module.clj reads top to bottom:

     (dot.module/defmodule kitty
       {:os #{:linux :macos}           ; omit for any OS
        :needs [dev]                   ; hard dependencies
        :after [zsh]                   ; order only
        :packages [\"linux:kitty\"]      ; installed before anything else
        :require [[babashka.fs :as fs]]})
     (requires step...)                ; optional, runs after :packages
     (install step...)

   Steps may be nested in vectors and may be nil; a shell/ folder is linked automatically.
   Sections below: header, loading, steps, verbs. Running the steps stays in dot.step."
  (:require [babashka.fs :as fs]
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
    mkdir link link-tree shell-links include packages mise uv run-now!])

(defn declare-header! [header]
  (swap! *loading* assoc :header header))

(defmacro defmodule
  "Replace the ns form: create the namespace with the verbs referred and record the header."
  [module-name {:keys [os needs after packages] extra :require}]
  (let [edges (fn [kind modules] (for [m modules] {:to (str m) :kind kind}))]
    `(do (~'ns ~module-name (:require [dot.module :refer ~verbs] ~@extra))
         (declare-header! {:depends ~(vec (concat (edges :hard needs) (edges :order-only after)))
                           :os ~(vec (sort (map name os)))
                           :packages ~(vec packages)}))))

(defn add-phase! [phase build]
  (swap! *loading* assoc phase build))

(defmacro requires [& steps]
  `(add-phase! :requires (fn [] [~@steps])))

(defmacro install [& steps]
  `(add-phase! :install (fn [] [~@steps])))

;; --- loading ---

(declare packages shell-links)

(defn- flat [steps]
  (into [] (remove nil?) (flatten steps)))

(defn- build
  "Call `steps-fn` with ctx bound. A ctx that already has :module-dir keeps it."
  [ctx dir steps-fn]
  (binding [*ctx* (update ctx :module-dir #(or % dir))]
    (flat (steps-fn))))

(defn load-module
  "Load dir/module.clj into {:depends :os :requires (fn [ctx] steps) :install (fn [ctx] steps)}."
  [dir]
  (let [dir (str (fs/absolutize dir))
        file (str (fs/path dir "module.clj"))
        loading (atom {})]
    (binding [*loading* loading]
      (load-file file))
    (let [{:keys [header] requires-fn :requires install-fn :install} @loading]
      (when-not (and header install-fn)
        (throw (ex-info (str "Invalid module contract: " file) {:file file})))
      {:depends (:depends header)
       :os (:os header)
       :requires (fn [ctx]
                   (build ctx dir #(vector (apply packages (:packages header))
                                           (when requires-fn (requires-fn)))))
       :install (fn [ctx]
                  (build ctx dir #(vector (install-fn)
                                          (when (fs/directory? (fs/path (:module-dir *ctx*) "shell"))
                                            (shell-links (str (fs/file-name (:module-dir *ctx*)))
                                                         (:module-dir *ctx*))))))})))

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
  "(step desc :when expr :unless expr :interactive true :backup path body...)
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
  "A path inside the module folder."
  [& parts]
  (apply fs/path (:module-dir *ctx*) parts))

(defn host-file
  "The module's hosts/<host>/rel-path, or nil."
  [rel-path]
  (system/host-file *ctx* (:module-dir *ctx*) rel-path))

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

(defn- from-module [src]
  (if (fs/absolute? src) (fs/path src) (here src)))

(defn link
  "(link src... :into dir) links each file under its own name; (link src :to dest) names it.
   Sources are relative to the module folder. :desc overrides the step name."
  [& args]
  (let [[sources opts] (split-with (complement keyword?) args)
        {:keys [into to desc]} (apply hash-map opts)]
    (when-not (if to (= 1 (count sources)) into)
      (throw (ex-info "link needs :into dir, or :to dest with one source" {:args args})))
    (vec (for [src sources]
           (link/link-file {:desc desc} (from-module src) (or to (fs/path into (fs/file-name src))))))))

(defn link-tree
  "Link every file below src into dest. Options: :backup (default true), :prune."
  [src dest & {:as opts}]
  (link/link-dir-content (or opts {}) (from-module src) dest))

(defn shell-links
  "Link dir/shell/{env,rc}.zsh into zsh's conf.d as `module-name`."
  [module-name dir]
  (link/link-shell-module *ctx* module-name (from-module dir)))

(defn include
  "The install steps of a module nested in this one."
  [sub-dir]
  (let [dir (str (here sub-dir))]
    ((:install (load-module dir)) (assoc *ctx* :module-dir dir))))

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
  (:exit (step/run-steps! :run (assoc *ctx* :halt? true) (flat steps))))
