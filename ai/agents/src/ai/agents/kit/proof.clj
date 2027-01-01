(ns ai.agents.kit.proof
  "The proof check: the tests must fail when the non-test changes are reverted."
  (:require [ai.agents.kit.support :as support]
            [ai.agents.proc :as proc]
            [ai.agents.spec :as spec]
            [ai.agents.state :as state]
            [ai.agents.value :as value]
            [babashka.fs :as fs]))

(def min-killed-percent 60)

(defn proof-root [env]
  (state/join-path (state/cache-home env) "agent-kits"))

(defn mutation-runs-path [ctx]
  ;; In the cache: the agents state folder is read-only inside the sandbox.
  (state/join-path (state/cache-home (:env ctx)) "agent-kit-mutations.jsonl"))

(defn- run-id [ctx]
  (value/present (get-in ctx [:env "ASK_RUN_ID"])))

(defn mutation-run
  "This ask run's latest mutate run for project `root` (optionally one file)."
  ([ctx root] (mutation-run ctx root nil))
  ([ctx root rel]
   (->> (state/read-journal (mutation-runs-path ctx))
        (filter #(and (= "mutate" (get % "event"))
                      (= (str (state/resolve-path* root)) (get % "root"))
                      (= (run-id ctx) (get % "run_id"))
                      (or (nil? rel) (= (str rel) (get % "file")))))
        last)))

(defn record-mutation!
  "Record a mutate run (killed/total/survivors) for the proof check."
  [ctx root rel result]
  (state/append-jsonl!
   (mutation-runs-path ctx)
   (state/omap "at" (long (if (:now-fn ctx) ((:now-fn ctx)) (proc/now-seconds)))
               "event" "mutate"
               "root" (str (state/resolve-path* root))
               "run_id" (run-id ctx)
               "file" (str rel)
               "killed" (:killed result)
               "total" (:total result)
               "survivors" (vec (:survivors result)))))

(defn base-bytes
  "Bytes of `rel` at the recorded base commit, or nil when the file is new or was untracked."
  [ctx root rel]
  (let [base (support/load-diff-base ctx)
        commit (or (get base "commit") "HEAD")]
    (when-not (contains? (or (get base "untracked") {}) rel)
      (let [res (spec/run-bytes ctx ["git" "-C" (str root) "show" (str commit ":" rel)])]
        (when (zero? (:exit res))
          (:out res))))))

(defn- run-accept [ctx copy]
  (mapv #(support/run ctx ["bash" "-c" %] {:dir copy}) (get ctx :proof-accept [])))

(defn- restore-base! [ctx root copy rel]
  (let [target (fs/path copy rel)]
    (if-let [content (base-bytes ctx root rel)]
      (do (fs/create-dirs (fs/parent target))
          (fs/write-bytes target content))
      (fs/delete-if-exists target))))

(defn- unproven [message]
  [{:id "proof:tests" :where "tests" :message message}])

(defn check-proof
  "Run the proof check for `ctx` and the diff `{:root :changed}`. Returns problems,
  {:skipped why} or []."
  [ctx {:keys [root changed]}]
  (let [non-test (filterv #(not (support/test-file? %)) changed)
        tests (filterv support/test-file? changed)]
    (cond
      (empty? changed)
      {:skipped "no changed files"}

      (and (empty? non-test) (seq tests))
      (let [best (mutation-run ctx root)
            killed (long (or (get best "killed") 0))
            total (long (or (get best "total") 0))]
        (cond
          (nil? best)
          (unproven "only tests changed and no `agent-kit mutate` run was recorded (run agent-kit mutate <source file> -- <test command>)")

          (or (not (pos? total)) (< (* 100 killed) (* min-killed-percent total)))
          (unproven (str "only tests changed; the recorded mutate run killed " killed "/" total
                         " (need " min-killed-percent "% or more)"))

          :else []))

      (empty? (get ctx :proof-accept))
      {:skipped "no accept[] commands to prove the change"}

      :else
      (let [base-dir (do (fs/create-dirs (proof-root (:env ctx)))
                         (proof-root (:env ctx)))
            dir (str (fs/create-temp-dir {:dir base-dir :prefix "run-"}))
            copy (str (fs/path dir "tree"))]
        (try
          (support/copy-tree! ctx root copy)
          (if-not (every? #(zero? (:exit %)) (run-accept ctx copy))
            {:skipped "accept[] does not pass in the isolated copy"}
            (do
              (doseq [rel non-test]
                (restore-base! ctx root copy rel))
              (if (some #(not (zero? (:exit %))) (run-accept ctx copy))
                []
                (unproven "accept[] still passes after restoring non-test files to the base: the tests prove nothing"))))
          (finally
            (try (fs/delete-tree dir) (catch Exception _ nil))))))))

(defn check
  "Check registry entry for 'proof'."
  [{:keys [root changed ctx]}]
  (check-proof ctx {:root root :changed changed}))
