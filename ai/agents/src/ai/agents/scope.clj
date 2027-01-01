(ns ai.agents.scope
  "Path matching shared by the permission gate and task scope reports."
  (:require [clojure.string :as str]))

(declare glob-pattern)

(defn within
  "True when path is under root (trailing slashes normalized) without any /../ hop."
  [path root]
  (let [norm-path (str (str/replace path #"/+$" "") "/")
        norm-root (str (str/replace root #"/+$" "") "/")]
    (and (str/starts-with? norm-path norm-root)
         (not (str/includes? norm-path "/../")))))

(defn glob-match
  "Full-match text against a glob pattern (*, ?, **, **/, [abc], [!abc])."
  [text pattern]
  (try
    (let [p (re-pattern (glob-pattern pattern))
          m (re-matcher p text)]
      (.matches m))
    (catch java.util.regex.PatternSyntaxException _
      ;; Invalid ranges match nothing.
      false)))

(defn in-spec-scope
  "True when path matches one of allowed-paths under workspace or base.

  Relative patterns are tested against both roots (workspace first); absolute
  patterns are matched directly. A leading ./ and trailing / are stripped."
  [path allowed-paths workspace base]
  (let [roots (if (not= base workspace) [workspace base] [workspace])]
    (boolean
     (some
      (fn [allowed]
        (let [clean (if (str/starts-with? allowed "./") (subs allowed 2) allowed)
              pattern (str/replace clean #"/+$" "")
              use-glob? (some #(str/includes? pattern %) ["*" "?" "["])]
          (if (str/starts-with? clean "/")
            (if use-glob?
              (glob-match path pattern)
              (within path pattern))
            (some
             (fn [root]
               (let [prefix (str (str/replace root #"/+$" "") "/")]
                 (if use-glob?
                   (and (str/starts-with? path prefix)
                        (glob-match (subs path (count prefix)) pattern))
                   (within path (str prefix pattern)))))
             roots))))
      allowed-paths))))

(defn out-of-scope?
  "Inverse of in-spec-scope: path is not allowed by the spec."
  [path allowed-paths workspace base]
  (not (in-spec-scope path allowed-paths workspace base)))

(defn- class-char ^String [c]
  ;; Escape literal metacharacters inside Java character classes.
  (case c
    (\\ \] \[ \^ \&) (str "\\" (char c))
    \newline "\\n"
    \return "\\r"
    \tab "\\t"
    \formfeed "\\f"
    \u000b "\\x0b"
    (str (char c))))

(defn- class-chars [^String chars]
  (apply str (map class-char chars)))

(defn- glob-pattern
  "Translate a glob into a Java regex without final anchors (use Matcher.matches)."
  [^String pattern]
  (let [n (count pattern)
        sb (StringBuilder. "(?s)")]
    (loop [i 0]
      (if (>= i n)
        (str sb)
        (let [c (.charAt pattern i)]
          (cond
            (and (= c \*) (< (inc i) n) (= \* (.charAt pattern (inc i))))
            (if (and (< (+ i 2) n) (= \/ (.charAt pattern (+ i 2))))
              (do (.append sb "(.*/)?") (recur (+ i 3)))
              (do (.append sb ".*") (recur (+ i 2))))

            (= c \*) (do (.append sb "[^/]*") (recur (inc i)))
            (= c \?) (do (.append sb "[^/]") (recur (inc i)))

            (= c \[)
            (let [start (inc i)
                  negated (and (< start n) (= \! (.charAt pattern start)))
                  start (if negated (inc start) start)
                  end (.indexOf pattern "]" (inc start))]
              (if (neg? end)
                (do (.append sb "\\[") (recur (inc i)))
                (do (.append sb "(?!/)[")
                    (when negated (.append sb "^"))
                    (.append sb (class-chars (subs pattern start end)))
                    (.append sb "]")
                    (recur (inc end)))))

            :else
            (do (.append sb (java.util.regex.Pattern/quote (str c)))
                (recur (inc i)))))))))
