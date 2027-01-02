(ns dot.tui.view.popup
  "The popup being asked, as a centred box with its buttons. The password is masked. Pure."
  (:require [dot.tui.boxes :as boxes]
            [dot.tui.popup :as popup]))

(defn lines [{:keys [popup width] :as screen}]
  (let [{:keys [kind value retry?]} popup
        {:keys [text module]} (when (= kind :form) (popup/question popup))
        title (if (= kind :password) "Admin password (sudo)" (str text " (" module ")"))
        shown (if (= kind :password) (apply str (repeat (count value) "•")) value)
        height (boxes/body-height screen)
        boxed? (boxes/boxed? height)
        wide (min width 60)
        tail (subs shown (max 0 (- (count shown) (max 1 (- wide 8)))))
        content [[(boxes/seg (if retry? "Wrong password; try again." "") :error)]
                 [(boxes/seg "> " :key) (boxes/seg (str tail "_") :bold)]
                 []
                 (vec (concat (boxes/pill screen :button "OK" [:button :ok])
                              [(boxes/seg "  ")]
                              (boxes/pill screen :button "Cancel" [:button :cancel])))]]
    (if boxed?
      (boxes/centred width height (boxes/box screen {:title title :width wide :height (min height 8) :active? true}
                                             (if (>= height 8) (cons [] content) content)))
      (into [[(boxes/seg title :bold)]] (remove empty? (rest content))))))
