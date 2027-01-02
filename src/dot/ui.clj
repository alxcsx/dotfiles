(ns dot.ui
  (:require [babashka.process :as proc]
            [clojure.string :as str]))

(declare colors prompt-line heard)

(defn tty? []
  (zero? (:exit @(proc/process {:cmd ["/bin/sh" "-c" "test -t 1"] :out :inherit}))))

(defn paint [{:keys [color?]} color text]
  (if color? (str (colors color) text "\u001b[0m") text))

(defn line! [& parts]
  (binding [*out* *err*] (println (apply str parts))))

(defn begin! [env]
  (line! "\n" (paint env :blue "[i]") " Starting dotfiles manager in "
         (paint env :yellow "install") " mode...")
  (when (:dry-run env)
    (line! "    " (paint env :yellow "[!] DRY RUN ENABLED - No changes will be made to the system."))))

(defn module!
  "Announce a module, also to a frontend that follows them."
  [env module]
  (when-let [on-module (:on-module (:frontend env))]
    (on-module module))
  (line! (paint env :blue (str "=== [ Module: " module " ] ===")))
  (line! (paint env :blue "[i]") " Verifying Module Requirements:"))

(defn prefix [{:keys [module step-number]}]
  (str "[" module ":" step-number "]"))

(defn step! [ctx desc]
  (let [label (if (:color? ctx)
                (str (colors :blue) (prefix ctx) (colors :yellow) "[|>]\u001b[0m")
                (str (prefix ctx) "[|>]"))]
    (line! label " " (paint ctx :bold (str desc ".")))))

(defn result! [ctx color label & details]
  (line! "\t" (paint ctx color label) " " (apply str details)))

(defn console? []
  (some? (System/console)))

(defn ask-yn
  "true or false. An empty line takes the default."
  [ctx prompt default]
  (let [yes? (= default :y)
        line (prompt-line ctx (str "[?] " prompt " " (if yes? "[Y/n]" "[y/N]") " "))]
    (cond
      (nil? line) yes?
      (empty? line) (heard ctx yes?)
      :else (heard ctx (contains? #{"y" "yes"} (str/lower-case line))))))

(defn ask-input
  "The typed text. An empty line takes the default."
  [ctx prompt default]
  (if-let [line (prompt-line ctx (str "[?] " prompt " [" default "]: "))]
    (heard ctx (if (empty? line) default line))
    default))

(defn- prompt-line
  "The line typed at the console, or nil when there is no console to answer."
  [{:keys [dry-run]} prompt]
  (when (and (not dry-run) (console?))
    (binding [*out* *err*] (print prompt) (flush))
    (read-line)))

(defn- heard
  "Report an answer the console gave to ctx's :on-console-answer, and return it."
  [{:keys [on-console-answer]} value]
  (when on-console-answer (on-console-answer value))
  value)

(def ^:private colors
  {:red "\u001b[0;31m" :green "\u001b[0;32m" :yellow "\u001b[1;33m"
   :blue "\u001b[0;34m" :bold "\u001b[1m"})
