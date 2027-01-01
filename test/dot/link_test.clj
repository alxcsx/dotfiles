(ns dot.link-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [dot.link :as link]
            [dot.step :as step]))

(declare run-link-steps!)

(deftest link-files-back-up-and-skip
  (let [root (fs/real-path (fs/create-temp-dir))] ; backups use real paths
    (try
      (let [src (fs/create-dirs (fs/path root "src"))
            dest (fs/create-dirs (fs/path root "dest"))
            preexisting (fs/path dest "old")
            nested (fs/path dest "nested" "renamed")]
        (spit (str preexisting) "keep")
        (spit (str (fs/path src "old")) "replace")
        (spit (str (fs/path src "new")) "new")
        (let [steps (link/link-files src dest "old" "new=nested/renamed")]
          (is (not (fs/exists? nested)))
          (run-link-steps! root steps)
          (is (= "replace" (slurp (str preexisting))))
          (is (= "keep" (slurp (str root "/state/backups" preexisting))))
          (is (= "new" (slurp (str nested))))
          (is (every? #((:skip-if %) {}) steps)))
        (is (link/linked? src "old" dest))
        (is (link/linked? src "new=nested/renamed" dest))
        (is (not (link/linked? src "new=old" dest)))
        (is (thrown-with-msg? Exception #"Refusing to replace directory" (link/link-file src dest)))
        (fs/create-sym-link (fs/path dest "dangling") "missing")
        (run-link-steps! root (link/link-file (fs/path src "new") (fs/path dest "dangling")))
        (is (= "new" (slurp (str (fs/path dest "dangling"))))))
      (finally (fs/delete-tree root)))))

(deftest sync-prunes-only-owned-dangling-links
  (let [root (fs/real-path (fs/create-temp-dir))] ; backups use real paths
    (try
      (let [repo (fs/create-dirs (fs/path root "repo"))
            src (fs/create-dirs (fs/path repo "src"))
            dest (fs/create-dirs (fs/path root "dest"))
            external (fs/create-dirs (fs/path root "repo-external"))]
        (spit (str (fs/path src ".hidden")) "payload")
        (spit (str (fs/path src "real")) "real")
        (fs/create-sym-link (fs/path src "alias") (fs/path src "real"))
        (is (= [(fs/path src ".hidden") (fs/path src "real")] (link/files-under src)))
        (fs/create-sym-link (fs/path src "external") external)
        (fs/create-sym-link (fs/path src "linked-dir") external)
        (fs/create-sym-link (fs/path dest "owned") "../repo/src/missing")
        (fs/create-sym-link (fs/path dest "other-owned") "../repo/missing")
        (fs/create-sym-link (fs/path dest "external") "../repo-external/missing")
        (fs/create-sym-link (fs/path dest "through-src") "../repo/src/external/missing")
        (fs/create-sym-link (fs/path dest "loop") "loop")
        (fs/create-sym-link (fs/path dest "valid") "../repo/src/.hidden")
        (let [file (fs/path dest ".hidden")]
          (spit (str file) "original")
          (let [steps (link/link-dir-content {:prune true} src dest)]
            (is (= 0 (:exit (step/run-steps! :run {:repo (str repo)
                                                   :state-dir (str (fs/path root "state"))} steps)))))
          (is (= "payload" (slurp (str file))))
          (is (= "original" (slurp (str root "/state/backups" file))))
          (is (not (fs/sym-link? (fs/path dest "alias"))))
          (is (not (fs/sym-link? (fs/path dest "linked-dir"))))
          (is (fs/sym-link? (fs/path dest "loop")))
          (is (not-any? #(fs/sym-link? (fs/path dest %)) ["owned" "other-owned"]))
          (is (every? #(fs/sym-link? (fs/path dest %)) ["external" "through-src" "valid"])))
        (let [plain (fs/path dest "plain")]
          (spit (str plain) "keep")
          (run-link-steps! root [(link/remove-stale-links (fs/path dest "valid") (fs/path dest "external"))
                                 (link/remove-link-if (fs/path dest "valid"))
                                 (link/remove-link-if plain)])
          (is (not-any? #(fs/sym-link? (fs/path dest %)) ["external" "valid"]))
          (is (= "keep" (slurp (str plain))))))
      (finally (fs/delete-tree root)))))

(deftest shell-and-unit-destinations
  (let [root (fs/create-temp-dir)]
    (try
      (let [repo (fs/create-dirs (fs/path root "repo"))
            shell (fs/create-dirs (fs/path repo "shell"))
            cfg (fs/create-dirs (fs/path root "cfg"))
            conf (fs/path cfg "zsh" "conf.d")
            units (fs/path root "units")
            ctx {:repo (str repo) :env {} :dirs {:config (str cfg) :units (str units)}}]
        (spit (str (fs/path shell "env.zsh")) "export X=y")
        (is (nil? (link/ensure-dir)))
        (is (false? ((:skip-if (link/ensure-dir cfg units)) ctx)))
        (run-link-steps! root (link/link-shell-module ctx "demo" repo))
        (is (= "export X=y" (slurp (str (fs/path conf "env" "demo.zsh")))))
        (let [zdot (fs/create-dirs (fs/path root "zdot"))]
          (run-link-steps! root (link/link-shell-module (assoc ctx :env {"ZDOTDIR" (str zdot)}) "demo" repo))
          (is (= "export X=y" (slurp (str (fs/path zdot "conf.d" "env" "demo.zsh"))))))
        (is (= [] (link/link-units ctx repo)))
        (spit (str (fs/path repo "demo.timer")) "timer")
        (spit (str (fs/path repo "demo.service")) "unit")
        (spit (str (fs/path repo "notes.txt")) "not a unit")
        (fs/create-dirs (fs/path repo "nested.service"))
        (let [steps (link/link-units ctx {:user? true} repo)]
          (is (= ["systemctl" "--user" "daemon-reload"] (:cmd (peek steps))))
          (run-link-steps! root (pop steps))
          (is (= #{"demo.timer" "demo.service"} (set (map fs/file-name (fs/list-dir units))))))
        (fs/delete-tree conf)
        (fs/create-sym-link (fs/path cfg "zsh" "conf.d") repo)
        (is (thrown-with-msg? Exception #"resolves inside the repo" (link/link-shell-module ctx "demo" repo))))
      (finally (fs/delete-tree root)))))

(defn- run-link-steps! [root steps]
  (with-out-str
    (is (= 0 (:exit (step/run-steps! :run {:repo (str root) :state-dir (str (fs/path root "state"))} steps))))))
