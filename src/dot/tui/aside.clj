(ns dot.tui.aside
  "Runs work on the plain terminal, where it can prompt. A scroll region keeps a title on the first
   row and hints on the last, and the output is also kept for the Log tab."
  (:require [dot.tui.state :as state]
            [dot.tui.view :as view]))

(declare logged open! close!)

(def ^:private hints "answer prompts here · Ctrl-C aborts and quits · Enter returns when done")

(defn run
  "Call f, which returns an exit status, then wait for Enter. Returns {:exit status :log lines}.
   The terminal is restored on errors and on Ctrl-C."
  [screen title f]
  (let [restore (Thread. ^Runnable (fn [] (close! screen)))]
    (.addShutdownHook (Runtime/getRuntime) restore)
    (try
      (open! screen title)
      (let [result (logged f)]
        (print "\n[i] Press Enter to return to dotsh. ")
        (flush)
        (read-line)
        result)
      (finally
        (close! screen)
        (.removeShutdownHook (Runtime/getRuntime) restore)))))

(defn- tee
  "A writer that prints to stream and keeps a copy of the bytes in log."
  [^java.io.PrintStream stream ^java.io.ByteArrayOutputStream log]
  (let [both (proxy [java.io.OutputStream] []
               (write
                 ([data]
                  (if (int? data)
                    (do (.write log (int data)) (.write stream (int data)))
                    (do (.write log ^bytes data) (.write stream ^bytes data)))
                  (.flush stream))
                 ([data offset length]
                  (.write log ^bytes data (int offset) (int length))
                  (.write stream ^bytes data (int offset) (int length))
                  (.flush stream))))]
    (java.io.PrintWriter. (java.io.OutputStreamWriter. both "UTF-8") true)))

(defn- logged [f]
  (let [log (java.io.ByteArrayOutputStream.)
        out (tee System/out log)
        err (tee System/err log)
        exit (binding [*out* out
                       *err* err]
               (try
                 (f)
                 (catch Exception e
                   (binding [*out* *err*] (println "[!]" (ex-message e)))
                   1)
                 (finally (.flush out) (.flush err))))]
    {:exit exit :log (state/clean-lines (.toString log "UTF-8"))}))

(defn- open!
  "Clear, draw the title and hints, and scroll only the rows between them."
  [{:keys [height] :as screen} title]
  (print (str "\u001b[2J"
              "\u001b[1;1H\u001b[7m" (view/fit screen title) "\u001b[0m"
              "\u001b[" height ";1H\u001b[7m" (view/fit screen hints) "\u001b[0m"
              "\u001b[2;" (dec height) "r"
              "\u001b[2;1H"))
  (flush))

(defn- close!
  "Give the whole screen back and leave the cursor at the bottom."
  [{:keys [height]}]
  (.print System/out (str "\u001b[r\u001b[" height ";1H\n"))
  (.flush System/out))
