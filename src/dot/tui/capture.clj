(ns dot.tui.capture
  "Keeps everything a run prints as log lines. While the run has the real terminal, it is shown too."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [dot.tui.ansi :as ansi]))

(declare add-byte! append! redirect recordable? recorded quoted)

(def ^:private max-lines 5000)

(defn sink
  "A log. :stream takes bytes; while :live? is true they also go to the terminal."
  []
  (let [text (atom {:lines [] :pending (java.io.ByteArrayOutputStream.) :returned? false})
        live? (atom false)
        terminal System/out
        stream (proxy [java.io.OutputStream] []
                 (write
                   ([data]
                    (let [bytes (if (int? data) (byte-array [(unchecked-byte data)]) data)]
                      (when @live? (.write terminal ^bytes bytes) (.flush terminal))
                      (append! text bytes 0 (count bytes))))
                   ([data offset length]
                    (when @live?
                      (.write terminal ^bytes data (int offset) (int length))
                      (.flush terminal))
                    (append! text data offset length))))]
    {:text text :live? live? :stream stream}))

(defn lines
  "The log so far, the unfinished line included."
  [{:keys [text]}]
  (locking text
    (let [{:keys [lines sgr ^java.io.ByteArrayOutputStream pending]} @text]
      (if (pos? (.size pending))
        (conj lines (first (ansi/sanitise sgr (.toString pending "UTF-8"))))
        lines))))

(defn capturing
  "Call f with *out*, *err* and the inherited output of every command it starts going to the sink.
   Every started process is added to the processes atom."
  [{:keys [stream] :as sink} processes f]
  (let [writer (java.io.PrintWriter. (java.io.OutputStreamWriter. ^java.io.OutputStream stream "UTF-8") true)
        start proc/process]
    (with-redefs [proc/process (fn [& [opts :as args]]
                                 (let [started (cond
                                                 (not (map? opts)) (apply start args)
                                                 (recordable? sink opts) (recorded sink start opts)
                                                 :else (start (redirect sink opts)))]
                                   (swap! processes conj started)
                                   started))]
      (binding [*out* writer
                *err* writer]
        (try (f)
             (finally (.flush writer)))))))

(defn- append! [text ^bytes data offset length]
  (locking text
    (dotimes [n length]
      (add-byte! text (aget data (+ offset n))))))

(defn- add-byte!
  "Add a byte. A newline ends a line; a carriage return starts it over, as progress bars do."
  [text b]
  (let [{:keys [^java.io.ByteArrayOutputStream pending returned?]} @text]
    (case (int b)
      10 (let [[line sgr] (ansi/sanitise (:sgr @text) (.toString pending "UTF-8"))]
           (.reset pending)
           (swap! text (fn [{:keys [lines] :as log}]
                         (let [all (conj lines line)]
                           (assoc log :returned? false :sgr sgr :lines (subvec all (max 0 (- (count all) max-lines))))))))
      13 (swap! text assoc :returned? true)
      (do (when returned?
            (.reset pending)
            (swap! text assoc :returned? false))
          (.write pending (int b))))))

(defn- redirect
  "The command with the output it would write to the terminal sent to the sink."
  [{:keys [stream]} {:keys [inherit] :as opts}]
  (let [opts (cond-> opts inherit (-> (dissoc :inherit) (assoc :in :inherit :out :inherit :err :inherit)))]
    (cond-> opts
      (= :inherit (:out opts)) (assoc :out stream)
      (= :inherit (:err opts)) (assoc :err stream))))

(defn- recordable?
  "An interactive program needs a terminal for its output, so it is recorded through script. sudo
   is not: on the terminal script makes, it would ask for the password again."
  [{:keys [live?]} {:keys [cmd in out inherit]}]
  (boolean (and @live?
                (or inherit (and (= :inherit in) (= :inherit out)))
                (not= "sudo" (first cmd))
                (fs/which "script"))))

(defn- recorded
  "Run the command to its end on a terminal of its own, then add what it showed to the log."
  [{:keys [stream live?]} start {:keys [cmd] :as opts}]
  (let [file (str (fs/create-temp-file {:prefix "dotsh-"}))]
    (try
      (let [wrapped (if (str/starts-with? (System/getProperty "os.name") "Mac")
                      (into ["script" "-q" file] cmd)
                      ["script" "-qfec" (str/join " " (map quoted cmd)) file])
            started (start (assoc (dissoc opts :inherit) :cmd wrapped :in :inherit :out :inherit :err :inherit))]
        @started
        ;; The terminal has shown all of it already.
        (reset! live? false)
        (doseq [line (str/split-lines (slurp file))
                :when (not (re-find #"^Script (started|done) on " line))]
          (.write ^java.io.OutputStream stream (.getBytes (str line "\n") "UTF-8")))
        (reset! live? true)
        started)
      (finally (fs/delete-if-exists file)))))

(defn- quoted [arg]
  (str "'" (str/replace arg "'" "'\\''") "'"))
