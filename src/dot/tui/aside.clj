(ns dot.tui.aside
  "Lends the plain terminal to a running install, where it can prompt. A scroll region keeps a title
   on the first row and hints on the last."
  (:require [dot.tui.theme :as theme]
            [dot.tui.view :as view]))

(declare open! close!)

(def ^:private hints "answer prompts here · Ctrl-C stops the install · dotsh returns by itself")

(defn hand-over
  "Open the terminal, answer the job's request for it, and wait until the job gives it back. Waits
   for Enter only when something failed. The terminal is restored on errors and on Ctrl-C."
  [screen {:keys [ready returned]}]
  (let [restore (Thread. ^Runnable (fn [] (close! screen)))]
    (.addShutdownHook (Runtime/getRuntime) restore)
    (try
      (open! screen "dotsh · install")
      (deliver ready true)
      (when (:failed? @returned)
        (print "\n[i] Press Enter to return to dotsh. ")
        (flush)
        (read-line))
      (finally
        (close! screen)
        (.removeShutdownHook (Runtime/getRuntime) restore)))))

(defn- open!
  "Clear, draw the title and hints, and scroll only the rows between them."
  [{:keys [height] :as screen} title]
  (print (str "\u001b[2J"
              "\u001b[1;1H" (theme/bar (view/fit screen title))
              "\u001b[" height ";1H" (theme/bar (view/fit screen hints))
              "\u001b[2;" (dec height) "r"
              "\u001b[2;1H"))
  (flush))

(defn- close!
  "Give the whole screen back and leave the cursor at the bottom."
  [{:keys [height]}]
  (.print System/out (str "\u001b[r\u001b[" height ";1H\n"))
  (.flush System/out))
