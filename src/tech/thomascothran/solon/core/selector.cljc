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
   (e.g. .gitignore lines followed by config :ignore patterns)."
  [ignore-patterns path]
  (matches? ignore-patterns path {:directory-prefix? true}))

(defn select-files
  "Filter a collection of relative paths using ordered gitignore-style :files patterns."
  [patterns paths]
  (let [compiled (compile-patterns patterns {:directory-prefix? false})]
    (into []
          (filter #(matches-compiled? compiled %))
          paths)))

(defn select-rule-files
  "Return the PATHS that RULE starts from: those matching its :files, except any
   its own config file ignores. :solon/ignore is set on rules from included configs."
  [rule paths]
  (let [selected (select-files (:files rule) paths)]
    (if-let [ignore (seq (:solon/ignore rule))]
      (let [compiled (compile-patterns ignore {:directory-prefix? true})]
        (into [] (remove #(matches-compiled? compiled %)) selected))
      selected)))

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

(defn split-qualified-symbol
  "Split a qualified symbol string into {:module <str> :name <str-or-nil> :sep :# | :/ | nil}.
   Uses '#' first (JS/TS module#member, e.g. 'src/db.ts#execute', '@prisma/client#PrismaClient',
   'src/svc.ts#OrderService.#secret') and falls back to '/' (Clojure ns/var)."
  [sym-str]
  (when (string? sym-str)
    (if-let [hash-idx (str/index-of sym-str "#")]
      {:module (subs sym-str 0 hash-idx)
       :name (subs sym-str (inc hash-idx))
       :sep :#}
      (if-let [slash-idx (str/index-of sym-str "/")]
        {:module (subs sym-str 0 slash-idx)
         :name (subs sym-str (inc slash-idx))
         :sep :/}
        {:module sym-str
         :name nil
         :sep nil}))))

(defn- path-like-module?
  [s]
  (or (str/includes? s "/")
      (str/includes? s ":")
      (str/starts-with? s "@")))

(defn ns-matches-pattern?
  "Return true when namespace or module string NS-STR matches glob PATTERN.
   - Clojure namespaces (dot-delimited, no '/', ':', or leading '@'):
     supports '*' (single segment / intra-segment wildcard) and '**' (zero or
     more dot segments).
   - Path/package/built-in module IDs (containing '/', ':', or leading '@',
     e.g. 'src/infra/db.ts', '@prisma/client', 'node:fs/promises'):
     uses '/' path-segment globbing with '*' and '**' (plus 'prefix:**' for
     protocol-prefixed built-ins such as 'node:**')."
  [ns-str pattern]
  (when (and (string? ns-str) (string? pattern)
             (not (str/blank? ns-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)]
      (cond
        (or (= trimmed "**") (= trimmed ns-str))
        true

        (str/ends-with? trimmed ":**")
        (let [prefix (subs trimmed 0 (- (count trimmed) 2))]
          (str/starts-with? ns-str prefix))

        (or (path-like-module? ns-str) (path-like-module? trimmed))
        (match-segments? (str/split ns-str #"/")
                         (str/split trimmed #"/"))

        :else
        (match-segments? (str/split ns-str #"\.")
                         (str/split trimmed #"\."))))))

(defn var-matches-pattern?
  "Return true when qualified symbol string ('ns/name' for Clojure or
   'module#member' for JS/TS) matches PATTERN.
   - If PATTERN contains '#', splits PATTERN on '#' and matches module via
     ns-matches-pattern? and member via segment glob.
   - Else if PATTERN contains '/' and VAR-STR is not '#'-qualified, splits
     PATTERN on '/' (Clojure 'ns/name' semantics).
   - Otherwise matches the module/namespace portion via ns-matches-pattern?."
  [var-str pattern]
  (when (and (string? var-str) (string? pattern)
             (not (str/blank? var-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)
          {:keys [module name sep]} (split-qualified-symbol var-str)
          hash-p (str/index-of trimmed "#")
          slash-p (when-not hash-p (str/index-of trimmed "/"))]
      (cond
        hash-p
        (let [p-mod (subs trimmed 0 hash-p)
              p-name (subs trimmed (inc hash-p))]
          (and (ns-matches-pattern? module p-mod)
               (some? name)
               (or (= p-name "**")
                   (segment-matches? name p-name))))

        (and slash-p (not= sep :#))
        (let [p-ns (subs trimmed 0 slash-p)
              p-name (subs trimmed (inc slash-p))]
          (and (ns-matches-pattern? module p-ns)
               (some? name)
               (or (= p-name "**")
                   (segment-matches? name p-name))))

        :else
        (ns-matches-pattern? module trimmed)))))

(defn symbol-matches-name-pattern?
  "Return true when qualified symbol string ('ns/name', 'module#member', or
   bare 'name') matches PATTERN.
   - If PATTERN contains '#' or '/', delegates to var-matches-pattern?
     (e.g. '**/make-bthreads', 'app.io/*-handler*', 'src/handlers/**#*Handler').
   - Otherwise matches the bare symbol/member name directly via segment glob
     (e.g. 'make-bthreads', '*-handler*', '*.placeOrder')."
  [sym-str pattern]
  (when (and (string? sym-str) (string? pattern)
             (not (str/blank? sym-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)]
      (if (or (str/includes? trimmed "#")
              (str/includes? trimmed "/"))
        (var-matches-pattern? sym-str trimmed)
        (let [{:keys [module name sep]} (split-qualified-symbol sym-str)
              v-name (if sep name module)]
          (and (not (str/blank? v-name))
               (or (= trimmed "**")
                   (segment-matches? v-name trimmed))))))))
