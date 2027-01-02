(ns screenshots
  (:require [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.string :as str]
            [dot.tui.ansi :as ansi]
            [dot.tui.boxes :as boxes]
            [dot.tui.markdown :as markdown]
            [dot.tui.state :as state]
            [dot.tui.theme :as theme]
            [dot.tui.view :as view]
            [dot.tui.view.details :as details]))

(def ^:private assets (fs/parent (fs/absolutize *file*)))

;; The view is pure. Supply the same state shapes as the running TUI, without invoking any effects.
(def ^:private inventory
  [["core/unix" "dependency"] ["core/zsh" "installed"]
   ["dev/base" "changed"] ["dev/backend" "installed"] ["dev/devops" "installed"]
   ["dev/emacs" "installed"] ["dev/gamedev" "missing"]
   ["ai/agents" "installed"] ["ai/local" "missing"]
   ["arch/desktop" "installed"] ["arch/server" "not installed"]
   ["extra/backup" "changed"] ["extra/herdr" "installed"] ["extra/kitty" "installed"]
   ["extra/mntssh" "not installed"] ["extra/syncthing" "installed"]])

(def ^:private listed
  ["dev/base" "core/zsh" "dev/backend" "dev/devops" "dev/emacs" "ai/agents" "ai/local"
   "arch/desktop" "extra/backup" "extra/herdr" "extra/kitty" "extra/syncthing"])

(def ^:private screen
  (assoc (state/initial {:modules (mapv (fn [[name status]] {:name name :state status}) inventory)
                         :listed listed}
                        true)
         :width 104 :height 25 :truecolor? true
         :info {:host "atlas-demo" :system "Arch Linux"}))

(defn- modules-screen []
  (let [shown (assoc screen
                     :cursor (.indexOf (state/rows screen) [:module "dev/base"])
                     :folded #{"arch"}
                     :options [{:id "llama-models" :module "ai/local" :default false
                                :text "Download models (cpu) now?"}
                               {:id "llama-preset" :module "ai/local" :default false
                                :text "Replace the CPU preset?"}])
        [subject room :as request] (details/readme-request shown)
        readme (slurp (str (fs/path (fs/parent assets) subject "README.md")) :encoding "UTF-8")]
    (assoc-in shown [:readmes request] (markdown/render readme room))))

(def ^:private doctor
  ["[!] unit backup.timer (user) is not active"
   "[!] unit sshd.service is not enabled or active"
   "[!] unit syncthing.service (user) is not enabled"
   "[!] dangling link /home/demo/.zshrc -> /demo/dotfiles/core/zsh/zshrc"
   "[!] dangling link /home/demo/.emacs.d -> /demo/dotfiles/dev/emacs/config"
   "[!] dangling link /home/demo/.config/kitty/kitty.conf -> /demo/dotfiles/extra/kitty/kitty.conf"
   "[!] extra/backup: pending: Configure an off-site backup target"
   "[!] extra/syncthing: pending: Pair with the sync hub"
   "[!] dev/backend: pending: Start the local database"])

(def ^:private drift
  ["ascii-image-converter" "broot" "calcurse" "catimg" "ddgr" "gdu" "hexyl" "hledger"
   "miniserve" "ncdu" "pastel" "pueue" "taskwarrior" "visidata" "w3m"])

(defn- captures []
  {"modules" (modules-screen)
   "doctor" (assoc screen :tab :doctor :doctor doctor)
   "drift" (assoc screen :tab :drift :drift drift)
   "about" (assoc-in (assoc screen :tab :about) [:info :version] "a1b2c3d (2026-10-15)")
   "install" (assoc screen :busy :install
                    :run {:status :running :order (into ["core/unix"] listed)
                          :done 49 :total 67 :elapsed 28 :module "extra/backup"
                          :step "Enable backup.timer: systemctl --user enable --now backup.timer"
                          :line "[OK] Linked backup.timer"})})

;; Paint the actual truecolour ANSI output. Grid glyphs are drawn on cell edges so boxes join
;; regardless of font metrics; ordinary text uses the advance of DejaVu Sans Mono.
(def ^:private cell-width 11)
(def ^:private cell-height 21)
(def ^:private padding 15)
(def ^:private glyphs #"─+|█+|[│╭╮╰╯▐▌]|[^─█│╭╮╰╯▐▌]+")
(def ^:private corners
  {\╭ "M5.5 21v-5.5q0-5 5-5h0.5"
   \╮ "M0 10.5h0.5q5 0 5 5V21"
   \╰ "M5.5 0v5.5q0 5 5 5h0.5"
   \╯ "M0 10.5h0.5q5 0 5-5V0"
   \│ "M5.5 0v21"})

(defn- rgb [channels] (str "rgb(" (str/join "," channels) ")"))
(defn- palette [key] (rgb (rest (theme/palette key))))

(defn- xml [text]
  (str/escape text {\& "&amp;" \< "&lt;" \> "&gt;"}))

(defn- svg-style [sgr]
  (reduce (fn [style [code layer r g b]]
            (case code
              "1" (assoc style :bold true)
              "3" (assoc style :italic true)
              "4" (assoc style :underline true)
              (if layer (assoc style (if (= layer "38") :fg :bg) (rgb [r g b])) style)))
          {:fg (palette :fg)}
          (re-seq #"(?:(38|48);2;(\d+);(\d+);(\d+)|\d+)" (or sgr ""))))

(defn- rect [x y width height fill]
  (println (format "<rect x='%s' y='%s' width='%s' height='%s' fill='%s'/>" x y width height fill)))

(defn- draw-run [x y {:keys [fg bold italic underline]} text width]
  (let [ch (first text)
        path (if (= ch \─) (str "M0 10.5h" width) (corners ch))]
    (cond
      path (println (format "<path transform='translate(%d %d)' d='%s' fill='none' stroke='%s'/>" x y path fg))
      (= ch \█) (rect x y width cell-height fg)
      (= ch \▐) (rect (+ x 5.5) y 5.5 cell-height fg)
      (= ch \▌) (rect x y 5.5 cell-height fg)
      (not (str/blank? text))
      (println (format "<text x='%d' y='%d' fill='%s'%s%s%s>%s</text>"
                       x (+ y 17) fg
                       (if bold " font-weight='bold'" "")
                       (if italic " font-style='italic'" "")
                       (if underline " text-decoration='underline'" "")
                       (xml text))))))

(defn- draw-line [row line]
  (let [y (+ padding (* row cell-height))]
    (reduce (fn [left {:keys [text style]}]
              (let [{:keys [bg] :as style} (svg-style (:sgr style))]
                (when bg (rect left y (* cell-width (boxes/text-width text)) cell-height bg))
                (reduce (fn [x run]
                          (let [width (* cell-width (boxes/text-width run))]
                            (draw-run x y style run width)
                            (+ x width)))
                        left (re-seq glyphs text))))
            padding (first (ansi/runs line)))))

(defn- screen-svg [label {:keys [width height] :as snapshot}]
  (let [w (+ (* width cell-width) (* 2 padding))
        h (+ (* height cell-height) (* 2 padding))]
    (with-out-str
      (println (format "<svg xmlns='http://www.w3.org/2000/svg' width='%d' height='%d' viewBox='0 0 %d %d'>" w h w h))
      (println (str "<title>dotsh: " (str/capitalize label) "</title>"))
      (rect 0 0 w h (palette :bg))
      (println "<g font-family='DejaVu Sans Mono, monospace' font-size='18.27' xml:space='preserve'>")
      (run! (fn [[row line]] (draw-line row line))
            (map-indexed vector (str/split-lines (view/view snapshot))))
      (println "</g></svg>"))))

(defn- rasterise [svg png]
  (shell "rsvg-convert" "--output" (str png) (str svg)))

(let [dir (fs/create-dirs (fs/path assets "screenshots"))]
  (doseq [[name snapshot] (captures)
          :let [svg (fs/path dir (str name ".svg"))
                png (fs/path dir (str name ".png"))]]
    ;; Re-running unchanged captures must not invalidate the design proof.
    (let [markup (screen-svg name snapshot)]
      (when (or (not (fs/exists? svg))
                (not= markup (slurp (str svg) :encoding "UTF-8")))
        (spit (str svg) markup :encoding "UTF-8")))
    (rasterise svg png)))
