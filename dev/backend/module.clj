;; Server languages: Erlang, Elixir, Java and Rust.
(dot.module/defmodule dev.backend
  {:needs [dev/base]
   :after [core/zsh]
   :os #{:linux :macos}
   :packages ["wxwidgets" "libffi" "unixodbc" "linux:inotify-tools"]
   :require [[babashka.fs :as fs]
             [clojure.string :as str]
             [dot.system :as system]]})

(declare link-current-elixir-step linux-elixir-runner-steps current-elixir-path)

(install
  (mise "java" "lts")
  (mise "erlang" "29.0.4")
  (mise "elixir")
  (mise "elixir-ls")
  (link-current-elixir-step)
  (on :linux (linux-elixir-runner-steps))
  (mise "rust"))

(defn- current-elixir-path []
  (home ".local/share/mise/current-elixir"))

(defn- link-current-elixir-step []
  (step "Link mise's current Elixir"
    (let [target (system/command-output ["mise" "where" "elixir"] str/trim-newline)]
      (when (and (seq target) (fs/directory? target))
        (run-now! (link target :to (current-elixir-path)))))))

(defn- linux-elixir-runner-steps []
  (let [target (str (current-elixir-path))
        work "/home/runner/work/elixir"
        link-path (str (fs/path work "elixir"))]
    [(step "Create Elixir runner work directory"
       :unless (fs/directory? work)
       (sh "sudo" "mkdir" "-p" work))
     (step "Symlink Elixir runner path for elixir-ls"
       :unless (and (fs/sym-link? link-path)
                    (= target (some-> (fs/read-link link-path) str)))
       (sh "sudo" "ln" "-sfn" target link-path))]))
