(ns dot.tui.popup
  "The popups: text questions asked one after another, and the admin password. Pure. A key or click
   gives back {:popup p} to keep going, {:cancel true}, {:answers m} or {:secret f}.")

(declare submit)

(defn form
  "Ask the text questions in order, starting from their defaults."
  [questions]
  {:kind :form :questions (vec questions) :index 0 :value (:default (first questions)) :answers {}})

(defn edit
  "Change one text answer, starting from its value."
  [question value]
  (assoc (form [(assoc question :default value)]) :edit? true))

(defn password [retry?]
  {:kind :password :value "" :retry? retry?})

(defn question
  "The question a form is asking."
  [{:keys [questions index]}]
  (nth questions index))

(defn press [popup {:keys [key ctrl alt]}]
  (cond
    (= key :escape) {:cancel true}
    (= key :enter) (submit popup)
    (and ctrl (= key "u")) {:popup (assoc popup :value "")}
    (or ctrl alt) {:popup popup}
    (= key :backspace) {:popup (update popup :value #(subs % 0 (max 0 (dec (count %)))))}
    (= key :space) {:popup (update popup :value str " ")}
    (string? key) {:popup (update popup :value str key)}
    :else {:popup popup}))

(defn click [popup button]
  (case button
    :ok (submit popup)
    :cancel {:cancel true}
    {:popup popup}))

(defn- submit
  "An empty field stays. The password leaves as a function, so that printing the screen's data
   cannot show it."
  [{:keys [kind value index questions answers] :as popup}]
  (cond
    (= value "") {:popup popup}
    (= kind :password) {:secret (constantly value)}
    :else (let [answers (assoc answers (:id (question popup)) value)
                index (inc index)]
            (if (< index (count questions))
              {:popup (assoc popup :index index :answers answers :value (:default (nth questions index)))}
              {:answers answers}))))
