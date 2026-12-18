(ns tech.thomascothran.solon.core.selector
  "Pure gitignore-style path selector, ignore matching, and namespace/var glob
   pattern matching. Portable across Babashka, Clojure, and ClojureScript/Squint."
  (:require [clojure.string :as str]))

(defn normalize-path
  "Normalize a relative file path to POSIX forward slashes with no leading ./ or /."
  [path]
  (-> (str path)
      (str/replace #"\\" "/")
      (str/replace #"^\./" "")
      (str/replace #"^/+" "")
      (str/replace #"/+$" "")))

(defn parse-gitignore-lines
  "Parse raw .gitignore text into an ordered vector of pattern strings,
   stripping comments and blank lines."
  [text]
  (if (or (nil? text) (str/blank? text))
    []
    (->> (str/split-lines text)
         (map str/trim)
         (remove (fn [line]
                   (or (str/blank? line)
                       (str/starts-with? line "#"))))
         vec)))

(defn- escape-regex-char
  [ch]
  (if (contains? #{\. \+ \( \) \| \^ \$ \{ \} \[ \] \\} ch)
    (str "\\" ch)
    (str ch)))

(defn- glob->regex-fragment
  "Convert a gitignore-style glob string (no leading ! or /) into a regex fragment."
  [glob]
  (let [n (count glob)]
    (loop [i 0
           sb ""]
      (if (>= i n)
        sb
        (let [ch (nth glob i)]
          (cond
            ;; Leading or interior "**/" matches zero or more directories
            (and (= ch \*)
                 (< (+ i 2) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \/))
            (recur (+ i 3) (str sb "(?:.*/)?"))

            ;; Trailing "/**" matches anything inside the directory
            (and (= ch \/)
                 (= (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*))
            (recur (+ i 3) (str sb "/.*"))

            ;; Interior "/**/" matches "/" or "/.../"
            (and (= ch \/)
                 (< (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*)
                 (= (nth glob (+ i 3)) \/))
            (recur (+ i 4) (str sb "(?:/|/.+/)"))

            ;; Double star "**" (e.g. "**.clj") matches anything including "/"
            (and (= ch \*)
                 (< (inc i) n)
                 (= (nth glob (inc i)) \*))
            (recur (+ i 2) (str sb ".*"))

            ;; Single star "*" matches within a single path segment
            (= ch \*)
            (recur (inc i) (str sb "[^/]*"))

            ;; Single "?" matches one non-slash char
            (= ch \?)
            (recur (inc i) (str sb "[^/]"))

            :else
            (recur (inc i) (str sb (escape-regex-char ch)))))))))

(defn compile-pattern
  "Compile a single gitignore-style pattern string into a matcher map.
   When :directory-prefix? is true (used for ignore rules), matching a directory
   name also matches all files underneath it."
  ([raw-pattern] (compile-pattern raw-pattern {}))
  ([raw-pattern {:keys [directory-prefix?] :or {directory-prefix? false}}]
   (let [trimmed (str/trim (str raw-pattern))
         negated? (str/starts-with? trimmed "!")
         body (if negated? (subs trimmed 1) trimmed)
         dir-only? (str/ends-with? body "/")
         body-no-trailing (if dir-only?
                            (str/replace body #"/+$" "")
                            body)
         leading-slash? (str/starts-with? body-no-trailing "/")
         clean (if leading-slash?
                 (subs body-no-trailing 1)
                 body-no-trailing)
         anchored? (or leading-slash? (str/includes? clean "/"))
         frag (glob->regex-fragment clean)
         prefix (if anchored? "^" "(?:^|/)")
         suffix (if (or dir-only? directory-prefix?)
                  "(?:/.*)?$"
                  "$")]
     {:raw raw-pattern
      :negated? negated?
      :anchored? anchored?
      :dir-only? dir-only?
      :regex (re-pattern (str prefix frag suffix))})))

(defn compile-patterns
  "Compile an ordered sequence of gitignore-style pattern strings."
  ([patterns] (compile-patterns patterns {}))
  ([patterns opts]
   (mapv #(compile-pattern % opts)
         (remove str/blank? patterns))))

(defn matches-compiled?
  "Evaluate ordered compiled patterns against a relative path. Last match wins."
  [compiled-patterns path]
  (let [norm (normalize-path path)]
    (reduce (fn [matched? {:keys [negated? regex]}]
              (if (re-find regex norm)
                (not negated?)
                matched?))
            false
            compiled-patterns)))

(defn matches?
  "Return true if relative path matches the ordered gitignore-style patterns."
  ([patterns path] (matches? patterns path {}))
  ([patterns path opts]
   (matches-compiled? (compile-patterns patterns opts) path)))

(defn ignored?
  "Return true if relative path is ignored by the ordered ignore patterns
   (e.g. .gitignore lines followed by solon.edn :ignore patterns)."
  [ignore-patterns path]
  (matches? ignore-patterns path {:directory-prefix? true}))

(defn select-files
  "Filter a collection of relative paths using ordered gitignore-style :files patterns."
  [patterns paths]
  (let [compiled (compile-patterns patterns {:directory-prefix? false})]
    (into []
          (filter #(matches-compiled? compiled %))
          paths)))

;; ---------------------------------------------------------------------------
;; Namespace and qualified var glob matching
;; ---------------------------------------------------------------------------

(defn- segment-glob->regex
  "Convert a single-segment wildcard string (* and ?) into a compiled anchored regex."
  [pat]
  (let [n (count pat)]
    (loop [i 0
           sb "^"]
      (if (>= i n)
        (re-pattern (str sb "$"))
        (let [ch (nth pat i)]
          (case ch
            \* (recur (inc i) (str sb ".*"))
            \? (recur (inc i) (str sb "."))
            (recur (inc i) (str sb (escape-regex-char ch)))))))))

(defn- segment-matches?
  [seg pat]
  (cond
    (= pat "*") true
    (not (or (str/includes? pat "*") (str/includes? pat "?"))) (= seg pat)
    :else (boolean (re-matches (segment-glob->regex pat) seg))))

(defn- match-segments?
  "Match vector of string segments against pattern segments where '**' matches
   zero or more segments."
  [segs pats]
  (let [n (count segs)
        m (count pats)]
    (letfn [(step [i j]
              (cond
                (and (= i n) (= j m)) true
                (= j m) false
                (= "**" (nth pats j))
                (or (step i (inc j))
                    (and (< i n) (step (inc i) j)))
                (= i n) false
                (segment-matches? (nth segs i) (nth pats j))
                (step (inc i) (inc j))
                :else false))]
      (step 0 0))))

(defn ns-matches-pattern?
  "Return true when namespace string NS-STR matches dot-delimited glob PATTERN.
   Supports '*' (single segment / intra-segment wildcard) and '**' (zero or
   more dot segments)."
  [ns-str pattern]
  (when (and (string? ns-str) (string? pattern)
             (not (str/blank? ns-str)) (not (str/blank? pattern)))
    (match-segments? (str/split ns-str #"\.")
                     (str/split (str/trim pattern) #"\."))))

(defn var-matches-pattern?
  "Return true when qualified var string 'ns/name' matches PATTERN.
   If PATTERN contains '/', matches ns via ns-matches-pattern? and var name
   via segment glob; otherwise matches the namespace portion via ns-matches-pattern?."
  [var-str pattern]
  (when (and (string? var-str) (string? pattern)
             (not (str/blank? var-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)
          slash-v (str/index-of var-str "/")
          v-ns (if slash-v (subs var-str 0 slash-v) var-str)
          v-name (when slash-v (subs var-str (inc slash-v)))
          slash-p (str/index-of trimmed "/")]
      (if slash-p
        (let [p-ns (subs trimmed 0 slash-p)
              p-name (subs trimmed (inc slash-p))]
          (and (ns-matches-pattern? v-ns p-ns)
               (some? v-name)
               (or (= p-name "**")
                   (segment-matches? v-name p-name))))
        (ns-matches-pattern? v-ns trimmed)))))

(defn symbol-matches-name-pattern?
  "Return true when qualified symbol string 'ns/name' (or bare 'name') matches
   PATTERN.
   If PATTERN contains '/', matches ns via ns-matches-pattern? and var name via
   segment glob (e.g. '**/make-bthreads', 'app.io/*-handler*').
   If PATTERN has no '/', matches the var name directly via segment glob
   (e.g. 'make-bthreads', '*-handler*')."
  [sym-str pattern]
  (when (and (string? sym-str) (string? pattern)
             (not (str/blank? sym-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)]
      (if (str/includes? trimmed "/")
        (var-matches-pattern? sym-str trimmed)
        (let [slash-v (str/index-of sym-str "/")
              v-name (if slash-v (subs sym-str (inc slash-v)) sym-str)]
          (and (not (str/blank? v-name))
               (or (= trimmed "**")
                   (segment-matches? v-name trimmed))))))))
