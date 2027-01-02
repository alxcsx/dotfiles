(ns dot.tui.theme
  "The one palette (Gruber Darker, as dev/emacs/config/themes/gruber-darker-theme.el) and every
   escape code the screens use. Pure. Without :color? the screen is plain text; :truecolor? selects
   24-bit colour over the 256-colour palette. Written as SGR here because the views load without
   charm.clj."
  (:require [clojure.string :as str]))

(declare sgr color mix styles)

(def palette
  "Each colour as its 256-colour index and its RGB value."
  {:bg [234 24 24 24] :bg1 [235 40 40 40] :bg2 [238 69 61 65] :bg4 [239 82 73 78]
   :fg [254 228 228 239] :white [231 255 255 255] :red [203 255 79 88] :green [113 115 201 54]
   :yellow [220 255 221 51] :brown [172 204 140 60] :quartz [108 149 169 159] :niagara [110 150 166 200]
   :niagara1 [60 86 95 115] :wisteria [104 158 149 199]})

(defn paint
  "text in a style: a name, a map of :fg, :bg and :bold, or {:sgr codes} as a program printed it."
  [{:keys [color?] :as screen} style text]
  (let [style (if (keyword? style) (styles style) style)]
    (if (and color? style (seq text))
      (str (if-let [codes (:sgr style)] (str "\u001b[" codes "m") (sgr screen style)) text "\u001b[0m")
      text)))

(defn gradient
  "The style of cell i of a bar of n cells, from niagara through wisteria and yellow to green."
  [{:keys [truecolor?]} i n]
  (let [stops [:niagara :wisteria :yellow :green]
        at (if (< n 2) 0.0 (* (/ i (dec n)) (dec (count stops)) 1.0))
        low (min (long at) (- (count stops) 2))
        part (- at low)
        [from to] [(stops low) (stops (inc low))]]
    {:fg (if truecolor?
           (mix (palette from) (palette to) part)
           (if (< part 0.5) from to))}))

(defn border
  "The characters of a box. Without colour the active box is told apart by a heavy line."
  [{:keys [color?]} active?]
  (if (and active? (not color?))
    {:tl "┏" :tr "┓" :bl "┗" :br "┛" :h "━" :v "┃"}
    {:tl "╭" :tr "╮" :bl "╰" :br "╯" :h "─" :v "│"}))

(defn bar
  "A full-width reverse line, for the terminal lent to the install."
  [text]
  (str "\u001b[7m" text "\u001b[0m"))

(def ^:private styles
  {:text nil
   :bold {:bold true}
   :dim {:fg :quartz}
   :sub {:fg :niagara}
   :brand {:fg :yellow :bold true}
   :title {:fg :niagara :bold true}
   :border {:fg :bg4}
   :active {:fg :yellow}
   :ok {:fg :green}
   :warn {:fg :brown}
   :error {:fg :red}
   :info {:fg :niagara}
   :key {:fg :yellow :bold true}
   :cursor {:fg :bg :bg :yellow :bold true}
   :match {:fg :white :bg :bg4}
   :current {:fg :bg :bg :yellow :bold true}
   :tab-on {:fg :bg :bg :yellow :bold true}
   :tab-on-cap {:fg :yellow}
   :tab-off {:fg :fg :bg :bg1}
   :tab-off-cap {:fg :bg1}
   :button {:fg :bg :bg :niagara :bold true}
   :button-cap {:fg :niagara}
   :chip {:fg :bg :bg :brown :bold true}
   :chip-cap {:fg :brown}
   :md-title {:fg :yellow :bold true}
   :md-heading {:fg :niagara :bold true}
   :md-bold {:fg :white :bold true}
   :md-italic {:fg :quartz :italic true}
   :md-code {:fg :green}
   :md-block {:fg :quartz}
   :md-link {:fg :niagara :underline true}
   :md-link-text {:fg :niagara}
   :md-marker {:fg :niagara}
   :md-rule {:fg :niagara1}})

(defn- sgr [screen {:keys [fg bg bold italic underline]}]
  (str "\u001b["
       (str/join ";" (cond-> []
                       bold (conj "1")
                       italic (conj "3")
                       underline (conj "4")
                       fg (conj (color screen 38 fg))
                       bg (conj (color screen 48 bg))))
       "m"))

(defn- color
  "value is a palette name or an RGB vector."
  [{:keys [truecolor?]} layer value]
  (let [[index r g b] (if (keyword? value) (palette value) (into [nil] value))]
    (if (or truecolor? (nil? index))
      (str layer ";2;" r ";" g ";" b)
      (str layer ";5;" index))))

(defn- mix [[_ & from] [_ & to] part]
  (mapv (fn [a b] (Math/round (+ a (* part (- b a))))) from to))
