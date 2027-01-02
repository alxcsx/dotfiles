(ns dot.tui.render-test
  "READMEs and the markdown renderer."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dot.tui.effects :as effects]
            [dot.tui.fixtures-test :refer [env opened press put! widest]]
            [dot.tui.markdown :as markdown]
            [dot.tui.state :as state]
            [dot.tui.view :as view]
            [dot.tui.view.details :as details]))

(declare documented shown styled)

(deftest the-details-show-the-rendered-readme
  (fs/with-temp-dir [root {}]
    (let [e (env root)
          file (fs/path (:repo e) "a" "README.md")]
      (put! file (str "# Title\n\n\u001b[31mred\u001b[0m **bold**\n\n" (str/join "\n" (map #(str "- row " %) (range 60)))))
      (with-redefs [fs/which (constantly nil)]
        (let [screen (documented e)
              colored (view/view (assoc screen :color? true))
              paged (press screen :page-down)]
          (is (str/includes? (view/view screen) "# Title"))
          (is (str/includes? (view/view screen) "red bold"))
          (is (not (str/includes? (view/view screen) "\u001b")) "NO_COLOR")
          (is (str/includes? colored "\u001b[1;38;5;231mbold\u001b[0m"))
          (is (not (str/includes? colored "\u001b[31m")) "the README's own codes are stripped")
          (is (str/includes? (view/view (effects/with-readme e (press screen :down))) "No README.md in b."))
          (put! file "changed")
          (is (= screen (effects/with-readme e screen)) "cached")
          (testing "PgUp, PgDn and the wheel over the panel scroll it; the cursor stays"
            (is (pos? (:readme-scroll paged)))
            (is (not (str/includes? (view/view paged) "# Title")))
            (is (= 0 (:readme-scroll (press paged :page-up))))
            (is (details/over? screen 100 5))
            (is (not (details/over? screen 3 5)))
            (let [wheeled (state/update-state screen {:type :wheel :step 1 :details? true})]
              (is (= [3 0] [(:readme-scroll wheeled) (:cursor wheeled)]))))
          (testing "down reads to the end before it reaches the rows below"
            (let [panel (press screen :right)
                  read (first (drop-while :reading? (iterate #(press % :down) panel)))]
              (is (:reading? panel))
              (is (= (:cursor panel) (:cursor read)))
              (is (pos? (:readme-scroll read)))
              (is (= panel (press panel " ")) "nothing is selected while reading")
              (is (:reading? (press read :up)))
              (testing "going on down keeps the README where it is and stops at the last row"
                (let [bottom (nth (iterate #(press % :down) read) 20)]
                  (is (= (:readme-scroll read) (:readme-scroll bottom)))
                  (is (= bottom (press bottom :down)))))))
          (testing "the controls stay"
            (doseq [control ["sshd" "Dry run" "[ Install ]"]]
              (is (str/includes? (view/view screen) control)))))))))

(deftest markdown-headings-and-paragraphs
  (is (= ["# One" "" "### Two" "" "alpha beta" "gamma"] (shown "# One\n### Two ###\n\nalpha\nbeta gamma" 11)))
  (testing "a word wider than a line is split, not cut"
    (is (= ["abcd" "efgh" "ij"] (shown "abcdefghij" 4))))
  (testing "unknown syntax stays as text"
    (is (= ["<details> [ref]: x ~~old~~ a * b * c id_*.pub snake_case_name"]
           (shown "<details> [ref]: x ~~old~~ a * b * c id_*.pub snake_case_name" 80)))))

(deftest markdown-lists
  (is (= ["• one two three" "  • nested" "    • deeper" "• back"]
         (shown "- one two\nthree\n  * nested\n      + deeper\n- back" 20)))
  (is (= ["9. nine" "10. ten" "    more"] (shown "9. nine\n10. ten more" 9)) "numbers stay, wrapping under the text")
  (testing "a paragraph and code under an item stay indented"
    (is (= ["• item" "" "  after" "" "    run me" "" "end"]
           (shown "- item\n\n  after\n\n  ```sh\n  run me\n  ```\n\nend" 20)))))

(deftest markdown-code
  (is (= ["  # not a heading" "  - **as is**"] (shown "```\n# not a heading\n- **as is**\n```" 40)))
  (is (= ["  indented"] (shown "    indented" 40)))
  (testing "long lines continue under a mark, losing nothing"
    (is (= ["  echo one " "↳ two three" "  abcdefghi" "↳ jk"] (shown "~~~\necho one two three\nabcdefghijk\n~~~" 11))))
  (testing "an unclosed fence runs to the end"
    (is (= ["  a" "  b"] (shown "```\na\nb" 10))))
  (is (= [["use " nil] ["a *b*" :md-code] [" now" nil]] (styled "use `a *b*` now"))))

(deftest markdown-inline
  (is (= [["B" :md-bold] [" " nil] ["i" :md-italic] [" or " nil] ["j" :md-italic] [" *lit*" nil]]
         (styled "**B** *i* or _j_ \\*lit\\*")))
  (is (= [["docs" :md-link-text] [" (" nil] ["a/b.md" :md-link] [") " nil] ["http://x.y" :md-link]]
         (styled "[docs](a/b.md) <http://x.y>")))
  (is (= ["http://x.y"] (shown "[http://x.y](http://x.y)" 40))))

(deftest markdown-quotes-and-rules
  (is (= ["│ quoted text" "│ " "│ • item" "" "──────────────"]
         (shown "> quoted\n> text\n>\n> - item\n\n---" 14))))

(deftest markdown-tables
  (let [table "| Key | Means |\n|---|:--:|\n| `a\\|b` | one two three four |\n| c |"]
    (is (= ["Key │ Means             " "────┼───────────────────" "a|b │ one two three four" "c   │                   "]
           (shown table 40)))
    (testing "a narrow column wraps inside the grid"
      (is (= ["Key │ Means       " "────┼─────────────" "a|b │ one two     " "    │ three four  "]
             (take 4 (shown table 18)))))
    (testing "too narrow for a grid, each row is listed by its headings"
      (is (= ["Key: a|b" "  Means: one" "  two three" "  four" "Key: c" "  Means:"] (shown table 12))))))

(deftest every-readme-fits-the-panel-and-keeps-its-text
  (let [files (->> (fs/glob "." "**README.md")
                   (map str)
                   (remove #(str/starts-with? % ".")))
        words #(re-seq #"[\p{L}\p{N}]+" %)
        letters #(frequencies (filter (fn [c] (Character/isLetterOrDigit (char c))) %))
        text #(str/join "\n" (shown % %2))]
    (is (< 20 (count files)))
    (doseq [file files
            :let [source (slurp file)
                  whole (text source 2000)]]
      (testing file
        (is (empty? (remove #(str/includes? whole %) (words (str/replace source #"(?m)^\s*(```|~~~).*$" "")))))
        (doseq [width [20 33 60 100]
                :let [out (text source width)]]
          (is (>= width (widest (str/split-lines out))) width)
          (is (empty? (for [[c n] (letters whole) :when (< (get (letters out) c 0) n)] c)) width))))))

(defn- documented
  "A wide screen on module a, with its README loaded."
  [e]
  (effects/with-readme e (-> (opened)
                             (state/update-state {:type :options :modules ["b" "a"]
                                                  :options [{:id "sshd" :module "a" :text "Serve?" :default false}]})
                             (assoc :width 120 :height 24))))

(defn- shown
  "The rendered README as the text of its lines."
  [markdown width]
  (mapv #(str/join (map :text %)) (markdown/render markdown width)))

(defn- styled
  "The pieces of a one line rendering with their styles, unstyled neighbours joined."
  [markdown]
  (->> (first (markdown/render markdown 80))
       (partition-by :style)
       (mapv (fn [run] [(str/join (map :text run)) (:style (first run))]))))
