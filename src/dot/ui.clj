(ns dot.ui
  (:require [babashka.process :as proc]
            [clojure.string :as str]))

(declare colors prompt-line)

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

(defn module! [env module]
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

(defn ask-yn [ctx prompt default]
  (let [yes? (= default :y)
        answer (prompt-line ctx (str "[?] " prompt " " (if yes? "[Y/n]" "[y/N]") " "))]
    (if answer (contains? #{"y" "yes"} (str/lower-case answer)) yes?)))

(defn ask-input [ctx prompt default]
  (or (prompt-line ctx (str "[?] " prompt " [" default "]: ")) default))

(defn- prompt-line [{:keys [dry-run]} prompt]
  (when (and (not dry-run) (System/console))
    (binding [*out* *err*] (print prompt) (flush))
    (not-empty (read-line))))

(def ^:private colors
  {:red "\u001b[0;31m" :green "\u001b[0;32m" :yellow "\u001b[1;33m"
   :blue "\u001b[0;34m" :bold "\u001b[1m"})
