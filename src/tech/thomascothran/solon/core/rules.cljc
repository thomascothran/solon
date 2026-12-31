(ns tech.thomascothran.solon.core.rules
  "Pure, portable evaluation of deterministic architecture rules
   (:forbid-requires, :module-encapsulation, :forbid-var-usages,
   :forbid-closed-over-locals, :forbid-patterns) and hybrid transitive graph rule planning + deterministic reachability propagation."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.graph :as graph]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

;; ---------------------------------------------------------------------------
;; Namespace, var, and module-path pattern matching
;; ---------------------------------------------------------------------------

(defn- escape-regex-char
  [ch]
  (if (contains? #{\. \+ \( \) \| \^ \$ \{ \} \[ \] \\} ch)
    (str "\\" ch)
    (str ch)))

(defn ns-matches-pattern?
  "Return true when namespace string NS-STR matches dot-delimited glob PATTERN.
   Delegates to core.selector/ns-matches-pattern?."
  [ns-str pattern]
  (selector/ns-matches-pattern? ns-str pattern))

(defn var-matches-pattern?
  "Return true when qualified var string 'ns/name' matches PATTERN.
   Delegates to core.selector/var-matches-pattern?."
  [var-str pattern]
  (selector/var-matches-pattern? var-str pattern))

(defn- path-prefix-glob->regex
  "Convert a normalized directory prefix glob (e.g. 'src/**/domain') to a regex fragment."
  [glob]
  (let [n (count glob)]
    (loop [i 0
           sb ""]
      (if (>= i n)
        sb
        (let [ch (nth glob i)]
          (cond
            (and (= ch \*)
                 (< (+ i 2) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \/))
            (recur (+ i 3) (str sb "(?:.*/)?"))

            (and (= ch \/)
                 (< (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*)
                 (= (nth glob (+ i 3)) \/))
            (recur (+ i 4) (str sb "(?:/|/.+/)"))

            (and (= ch \/)
                 (= (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*))
            (recur (+ i 3) (str sb "/.*"))

            (and (= ch \*)
                 (< (inc i) n)
                 (= (nth glob (inc i)) \*))
            (recur (+ i 2) (str sb ".*"))

            (= ch \*)
            (recur (inc i) (str sb "[^/]*"))

            (= ch \?)
            (recur (inc i) (str sb "[^/]"))

            :else
            (recur (inc i) (str sb (escape-regex-char ch)))))))))

(defn parse-module-path
  "Given a :module-pattern ending with '/*' (e.g. 'src/**/domain/*') and a
   repo-relative file PATH, return {:module <name> :subpath <rel-or-nil> :facade? <bool>}
   or nil if PATH is not part of any module under MODULE-PATTERN.
   Recognizes all extensions registered in core.lang and treats registered
   top-level barrel facade files (e.g. '<module>/index.ts') as module facades."
  [module-pattern path]
  (when (and (string? module-pattern) (string? path))
    (let [norm-pat (selector/normalize-path module-pattern)
          norm-path (selector/normalize-path path)]
      (when (str/ends-with? norm-pat "/*")
        (let [prefix (subs norm-pat 0 (- (count norm-pat) 2))
              prefix-re (if (str/blank? prefix)
                          ""
                          (str (path-prefix-glob->regex prefix) "/"))
              ext-alt (lang/extension-regex-alternation)
              re (re-pattern (str "^" prefix-re "([^/]+)(?:/(.*)|\\.(?:" ext-alt "))$"))]
          (when-let [m (re-matches re norm-path)]
            (let [mod-name (nth m 1)
                  subpath (nth m 2)
                  barrel-facade? (boolean (lang/barrel-subpath? subpath))]
              {:module mod-name
               :subpath subpath
               :facade? (or (nil? subpath) barrel-facade?)})))))))

;; ---------------------------------------------------------------------------
;; Deterministic Rules
;; ---------------------------------------------------------------------------

(defn deterministic-rule?
  [rule]
  (or (= :deterministic (:kind rule))
      (some? (:check rule))))

(defn graph-rule?
  [rule]
  (or (= :graph (:kind rule))
      (some? (:graph rule))))

(defn- build-ns->paths
  [clojure-facts]
  (reduce (fn [acc {:keys [ns path]}]
            (if (and ns path)
              (update acc ns (fnil conj []) (selector/normalize-path path))
              acc))
          {}
          (:namespaces clojure-facts)))

(defn- matches-any-file-patterns?
  [patterns path]
  (when (seq patterns)
    (selector/matches-compiled? (selector/compile-patterns patterns) path)))

(defn- evaluate-forbid-requires
  [rule clojure-facts matched-paths ns->paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        forbid-ns (:forbid-ns check)
        allow-ns (:allow-ns check)
        forbid-files (:forbid-files check)
        allow-files (:allow-files check)
        matched-set (set matched-paths)]
    (->> (:requires clojure-facts)
         (filter #(contains? matched-set (:path %)))
         (keep (fn [{:keys [path from to location]}]
                 (let [target-paths (get ns->paths to [])
                       ns-forbidden? (and (seq forbid-ns)
                                          (some #(ns-matches-pattern? to %) forbid-ns))
                       ns-allowed? (and (seq allow-ns)
                                        (some #(ns-matches-pattern? to %) allow-ns))
                       forbidden-target-path (when (seq forbid-files)
                                               (first (filter #(and (matches-any-file-patterns? forbid-files %)
                                                                    (not (matches-any-file-patterns? allow-files %)))
                                                              target-paths)))
                       violated? (or (and ns-forbidden? (not ns-allowed?))
                                     (some? forbidden-target-path))]
                   (when violated?
                     {:rule-id rule-id
                      :question-id nil
                      :check-type :forbid-requires
                      :target (cond-> {:path path
                                       :scope :file
                                       :location location}
                                from (assoc :symbol from))
                      :severity severity
                      :predicate check
                      :evidence (cond-> {:from from :to to}
                                  forbidden-target-path (assoc :to-path forbidden-target-path))
                      :message (or (:message rule)
                                   (str "Forbidden require: " (or from path) " requires " to "."))}))))
         vec)))

(defn- evaluate-module-encapsulation
  [rule clojure-facts caller-paths ns->paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        mod-pattern (:module-pattern check)
        public-patterns (:public check)
        allow-facade? (if (contains? check :allow-facade) (:allow-facade check) true)
        allow-same-module? (if (contains? check :allow-same-module) (:allow-same-module check) true)
        allow-from (:allow-from check)
        allow-ns (:allow-ns check)
        caller-set (set caller-paths)]
    (->> (:requires clojure-facts)
         (filter #(contains? caller-set (:path %)))
         (remove #(matches-any-file-patterns? allow-from (:path %)))
         (mapcat
          (fn [{:keys [path from to location]}]
            (let [caller-mod (:module (parse-module-path mod-pattern path))
                  target-paths (get ns->paths to [])]
              (keep
               (fn [target-path]
                 (when-let [{:keys [module subpath facade?]} (parse-module-path mod-pattern target-path)]
                   (let [public? (or (and allow-facade? facade?)
                                     (and subpath (matches-any-file-patterns? public-patterns subpath))
                                     (and (seq allow-ns) (some #(ns-matches-pattern? to %) allow-ns)))
                         same-mod? (and allow-same-module? (= caller-mod module))]
                     (when (and (not public?) (not same-mod?))
                       {:rule-id rule-id
                        :question-id nil
                        :check-type :module-encapsulation
                        :target (cond-> {:path path
                                         :scope :file
                                         :location location}
                                  from (assoc :symbol from))
                        :severity severity
                        :predicate check
                        :evidence {:from from
                                   :to to
                                   :to-path target-path
                                   :module module
                                   :caller-module caller-mod}
                        :message (or (:message rule)
                                     (str "Module encapsulation violation: "
                                          (or from path) " requires private namespace "
                                          to " inside module '" module "'."))}))))
               target-paths))))
         vec)))

(defn- evaluate-forbid-var-usages
  [rule clojure-facts matched-paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        forbid (:forbid check)
        allow (:allow check)
        matched-set (set matched-paths)]
    (->> (:var-usages clojure-facts)
         (filter #(contains? matched-set (:path %)))
         (keep (fn [{:keys [path from-ns from-var to-ns to-var langs location]}]
                 (when (and to-ns to-var)
                   (let [lang-hint (or langs path)
                         target-var (facts/qualified-symbol to-ns to-var lang-hint)
                         caller-sym (cond
                                      (and from-ns from-var) (facts/qualified-symbol from-ns from-var lang-hint)
                                      from-ns from-ns
                                      :else nil)
                         forbidden? (some #(var-matches-pattern? target-var %) forbid)
                         allowed? (and (seq allow) (some #(var-matches-pattern? target-var %) allow))]
                     (when (and forbidden? (not allowed?))
                       {:rule-id rule-id
                        :question-id nil
                        :check-type :forbid-var-usages
                        :target (cond-> {:path path
                                         :scope :file
                                         :location location}
                                  caller-sym (assoc :symbol caller-sym))
                        :severity severity
                        :predicate check
                        :evidence (cond-> {:to target-var}
                                    caller-sym (assoc :from caller-sym))
                        :message (or (:message rule)
                                     (str "Forbidden var usage: "
                                          (or caller-sym path) " calls " target-var "."))})))))
         vec)))

(defn- within?
  "Whether `location` starts inside `region`."
  [region location]
  (let [start (juxt :line :col)]
    (and (not (neg? (compare (start location) (start region))))
         (neg? (compare (start location) [(:end-line region) (:end-col region)])))))

(defn- evaluate-forbid-closed-over-locals
  "A matching var may only be called directly. Argument :arg to each call must
   be written as a vector literal, and each of its items may only use locals
   bound inside that item."
  [rule clojure-facts matched-paths]
  (let [{:keys [calls arg] :as check} (:check rule)
        matched-set (set matched-paths)
        usages-by-path (group-by :path (:local-usages clojure-facts))
        finding
        (fn [{:keys [path to from]} location evidence message]
          {:rule-id (:id rule)
           :question-id nil
           :check-type :forbid-closed-over-locals
           :target (cond-> {:path path
                            :scope :file
                            :location location}
                     from (assoc :symbol from))
           :severity (or (:severity rule) :fail)
           :predicate check
           :evidence (assoc evidence :call to)
           :message (or (:message rule) message)})
        matches?
        (fn [{:keys [path to]}]
          (and (contains? matched-set path)
               (some #(var-matches-pattern? to %) calls)))
        reference-finding
        (fn [{:keys [to location] :as reference}]
          (finding reference location
                   {:problem :not-called-directly}
                   (str to " is used without being called directly, "
                        "so what is passed to it cannot be checked.")))
        call-findings
        (fn [{:keys [path to args] :as call}]
          (let [{:keys [items location]} (nth args arg)]
            (if-not items
              [(finding call (or location (:location call))
                        {:arg arg :problem :not-a-vector-literal}
                        (str "Argument " arg " of " to " is not a vector written in the call, "
                             "so the locals its items use cannot be checked."))]
              (for [item items
                    {:keys [location bound-at] local :name} (get usages-by-path path)
                    :when (and (within? item location)
                               (not (within? item bound-at)))]
                (finding call location
                         {:local local :bound-at bound-at}
                         (str "Closed-over local: `" local "` is bound outside this item of the vector passed to "
                              to "."))))))]
    ;; One place can be reported twice: a use in a call nested in an item of
    ;; another, or (map f xs), which clj-kondo sees as a reference and a call.
    (->> (concat (->> (:references clojure-facts)
                      (filter matches?)
                      (map reference-finding))
                 (->> (:calls clojure-facts)
                      (filter #(and (matches? %) (< arg (count (:args %)))))
                      (mapcat call-findings)))
         (reduce (fn [[seen kept] finding]
                   (let [k ((juxt :path :location) (:target finding))]
                     (if (contains? seen k)
                       [seen kept]
                       [(conj seen k) (conj kept finding)])))
                 [#{} []])
         second)))

(defn- line-starts-of
  "Return a vector of 0-based character indices where each line begins in S."
  [s]
  (let [n (count s)]
    (loop [i 0
           acc (transient [0])]
      (if (>= i n)
        (persistent! acc)
        (if (= \newline (nth s i))
          (recur (inc i) (conj! acc (inc i)))
          (recur (inc i) acc))))))

(defn- index->line-idx
  [line-starts idx]
  (loop [lo 0
         hi (dec (count line-starts))]
    (if (= lo hi)
      lo
      (let [mid (quot (+ lo hi 1) 2)]
        (if (<= (nth line-starts mid) idx)
          (recur mid hi)
          (recur lo (dec mid)))))))

(defn- enclosing-lines-slice
  [s line-starts start end]
  (let [n (count s)
        start-li (index->line-idx line-starts start)
        end-char-idx (if (> end start) (dec end) start)
        end-li (index->line-idx line-starts (min end-char-idx (max 0 (dec n))))
        slice-start (nth line-starts start-li)
        raw-slice-end (if (< (inc end-li) (count line-starts))
                        (dec (nth line-starts (inc end-li)))
                        n)
        slice-end (if (and (> raw-slice-end slice-start)
                           (= \return (nth s (dec raw-slice-end))))
                    (dec raw-slice-end)
                    raw-slice-end)]
    (subs s slice-start slice-end)))

(defn- find-regex-matches
  [re s]
  #?(:clj
     (let [m (re-matcher re s)]
       (loop [acc (transient [])]
         (if (.find m)
           (recur (conj! acc {:start (.start m)
                              :end (.end m)
                              :match (.group m)}))
           (persistent! acc))))
     :cljs
     (let [flags (let [f (.-flags re)]
                   (if (str/includes? f "g") f (str f "g")))
           gre (js/RegExp. (.-source re) flags)]
       (loop [acc (transient [])]
         (if-let [m (.exec gre s)]
           (let [start (.-index m)
                 matched (aget m 0)
                 end (+ start (count matched))]
             (when (= start end)
               (set! (.-lastIndex gre) (inc end)))
             (if (> (.-lastIndex gre) (count s))
               (persistent! (conj! acc {:start start :end end :match matched}))
               (recur (conj! acc {:start start :end end :match matched}))))
           (persistent! acc))))))

(defn- compute-match-location
  [base-loc docstring-col-offset line-starts start end]
  (let [base-line (or (:line base-loc) 1)
        base-col (or (:col base-loc) 1)
        first-line-col-offset (+ base-col (or docstring-col-offset 0))
        start-li (index->line-idx line-starts start)
        start-ls (nth line-starts start-li)
        abs-line (+ base-line start-li)
        abs-col (if (zero? start-li)
                  (+ first-line-col-offset (- start start-ls))
                  (+ 1 (- start start-ls)))]
    (if (= start end)
      {:line abs-line :col abs-col :end-line abs-line :end-col abs-col}
      (let [end-li (index->line-idx line-starts (dec end))
            end-ls (nth line-starts end-li)
            abs-end-line (+ base-line end-li)
            abs-end-col (if (zero? end-li)
                          (+ first-line-col-offset (- end end-ls))
                          (+ 1 (- end end-ls)))]
        {:line abs-line
         :col abs-col
         :end-line abs-end-line
         :end-col abs-end-col}))))

(defn- truncate-match
  [s max-len]
  (if (> (count s) max-len)
    (str (subs s 0 (- max-len 3)) "...")
    s))

(defn- evaluate-forbid-patterns-units
  [rule facts]
  (let [rule-id (:id rule)
        check (:check rule)
        severity (or (:severity rule) :fail)
        compiled-forbid (mapv (fn [p] {:raw p :re (re-pattern p)}) (:forbid check))
        compiled-allow (mapv re-pattern (:allow check))
        units (facts/resolve-rule-scoped-targets rule facts)]
    (mapv
     (fn [u]
       (if (:extraction-error u)
         (-> u
             (dissoc :doc-location)
             (assoc :deterministic? true))
         (let [target (:target u)
               content (:content u)
               scope (:scope target)
               doc-loc (:doc-location u)
               skip-match? (or (not (string? content))
                               (true? (:missing-docstring? target)))
               findings
               (if skip-match?
                 []
                 (let [line-starts (line-starts-of content)
                       use-offset? (or (= scope :file)
                                       (contains? #{:fn :public-fn} scope)
                                       (some? doc-loc))
                       base-loc (cond
                                  (= scope :file) {:line 1 :col 1}
                                  (= scope :docstring) doc-loc
                                  :else (:location target))
                       doc-col-offset (if (and (= scope :docstring)
                                               (some? doc-loc))
                                        (lang/docstring-col-offset (:path target))
                                        0)]
                   (->> compiled-forbid
                        (mapcat
                         (fn [{:keys [raw re]}]
                           (keep
                            (fn [{:keys [start end match]}]
                              (let [enclosing (enclosing-lines-slice content line-starts start end)
                                    allowed? (and (seq compiled-allow)
                                                  (boolean (some #(re-find % enclosing) compiled-allow)))]
                                (when-not allowed?
                                  (let [loc (if use-offset?
                                              (compute-match-location base-loc doc-col-offset line-starts start end)
                                              (:location target))
                                        display-match (truncate-match match 120)
                                        finding-target (cond-> (dissoc target :missing-docstring?)
                                                         loc (assoc :location loc))]
                                    {:rule-id rule-id
                                     :question-id nil
                                     :check-type :forbid-patterns
                                     :target finding-target
                                     :severity severity
                                     :predicate check
                                     :evidence {:pattern raw
                                                :match display-match}
                                     :message (or (:message rule)
                                                  (str "Forbidden pattern " (pr-str raw)
                                                       " matched " (pr-str display-match) "."))}))))
                            (find-regex-matches re content))))
                        (sort-by (fn [f]
                                   [(get-in f [:target :location :line] 0)
                                    (get-in f [:target :location :col] 0)
                                    (get-in f [:evidence :pattern] "")]))
                        vec)))]
           {:unit-id (:unit-id u)
            :rule rule
            :target target
            :deterministic? true
            :findings findings})))
     units)))

(defn evaluate-deterministic-rule
  "Evaluate a single deterministic rule purely against normalized FACTS
   ({:files :all-files :code/:clojure :changed-lines}). Returns evaluation unit specs
   ready to be emitted by deterministic unit bthreads (zero decision-model calls)."
  [rule {:keys [files all-files] :as facts}]
  (let [rule-id (:id rule)
        check (:check rule)
        cf (facts/code-facts facts)]
    (if (= :forbid-patterns (:type check))
      (evaluate-forbid-patterns-units rule facts)
      (let [affected-paths (->> files (map (comp selector/normalize-path :path)) distinct sort vec)
            full-paths (if (seq all-files)
                         (->> all-files (map (comp selector/normalize-path :path)) distinct sort vec)
                         affected-paths)
            matched-affected (vec (facts/rule-code-paths rule affected-paths))
            ns->paths (build-ns->paths cf)
            ;; For :module-encapsulation in Git diff mode, also inspect callers in full-paths
            ;; that require a namespace/module defined in an affected file (catches moving a file private).
            extra-encap-callers
            (when (and (= :module-encapsulation (:type check))
                       (seq all-files)
                       (not= affected-paths full-paths))
              (let [affected-set (set affected-paths)
                    affected-ns (set (keep (fn [{:keys [path ns]}]
                                             (when (contains? affected-set path) ns))
                                           (:namespaces cf)))
                    matched-all-set (set (filter facts/supported-code-file?
                                                 (selector/select-rule-files rule full-paths)))]
                (->> (:requires cf)
                     (keep (fn [{:keys [path to]}]
                             (when (and (contains? affected-ns to)
                                        (contains? matched-all-set path))
                               path)))
                     distinct)))
            target-paths (vec (sort (distinct (concat matched-affected extra-encap-callers))))
            errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors cf))
            valid-paths (vec (remove #(contains? errors-by-path %) target-paths))
            findings (case (:type check)
                       :forbid-requires
                       (evaluate-forbid-requires rule cf valid-paths ns->paths)

                       :module-encapsulation
                       (evaluate-module-encapsulation rule cf valid-paths ns->paths)

                       :forbid-var-usages
                       (evaluate-forbid-var-usages rule cf valid-paths)

                       :forbid-closed-over-locals
                       (evaluate-forbid-closed-over-locals rule cf valid-paths)

                       [])
            findings-by-path (group-by #(get-in % [:target :path]) findings)]
        (vec
         (for [p target-paths]
           (if-let [err (get errors-by-path p)]
             (let [target (cond-> {:path p :scope :file}
                            (:location err) (assoc :location (:location err)))]
               {:unit-id [rule-id p]
                :rule rule
                :target target
                :deterministic? true
                :extraction-error (assoc err :rule-id rule-id :target target)})
             {:unit-id [rule-id p]
              :rule rule
              :target {:path p :scope :file}
              :deterministic? true
              :findings (vec (get findings-by-path p []))})))))))

(defn resolve-deterministic-units
  "Expand all deterministic rules in RULES against normalized FACTS."
  [rules facts]
  (vec (mapcat #(evaluate-deterministic-rule % facts)
               (filter deterministic-rule? rules))))

;; ---------------------------------------------------------------------------
;; Hybrid Transitive Graph Rules (Graph Construction, Planning & Propagation)
;; ---------------------------------------------------------------------------

(defn build-require-graph
  "Build directed namespace/file require graph from normalized :clojure facts
   and source file maps."
  [clojure-facts source-files]
  (let [content-by-path (into {}
                              (map (fn [f] [(selector/normalize-path (:path f)) (:content f)]))
                              source-files)
        ns-by-path (reduce (fn [acc {:keys [path ns location]}]
                             (let [p (selector/normalize-path path)]
                               (if (contains? acc p)
                                 acc
                                 (assoc acc p {:ns ns :location location}))))
                           {}
                           (:namespaces clojure-facts))
        ns->paths (build-ns->paths clojure-facts)
        nodes (reduce (fn [acc [p content]]
                        (if (facts/supported-code-file? p)
                          (let [{:keys [ns location]} (get ns-by-path p)]
                            (assoc acc p (cond-> {:node-id p
                                                  :path p
                                                  :scope :file
                                                  :content content}
                                           ns (assoc :ns ns :symbol ns)
                                           location (assoc :location location))))
                          acc))
                      {}
                      content-by-path)
        adj (reduce (fn [acc {:keys [path from to location]}]
                      (let [from-path (selector/normalize-path path)
                            to-paths (get ns->paths to [])]
                        (if-not (contains? nodes from-path)
                          acc
                          (reduce (fn [a to-path]
                                    (if (and (contains? nodes to-path)
                                             (not= from-path to-path))
                                      (update a from-path (fnil conj [])
                                              {:to to-path
                                               :from-ns from
                                               :to-ns to
                                               :location location})
                                      a))
                                  acc
                                  to-paths))))
                    {}
                    (:requires clojure-facts))
        sorted-adj (into {}
                         (map (fn [[k edges]]
                                [k (->> edges
                                        (sort-by (fn [e] [(:to e)
                                                          (get-in e [:location :line] 0)
                                                          (get-in e [:location :col] 0)]))
                                        vec)]))
                         adj)]
    {:edges-kind :require
     :nodes nodes
     :adj sorted-adj}))

(defn- node-label
  [nodes node-id]
  (let [n (get nodes node-id)]
    (or (:symbol n) (:ns n) (:path n) (str node-id))))

(defn- node->target
  [node scope]
  (cond-> {:path (:path node)
           :scope scope}
    (:symbol node)   (assoc :symbol (:symbol node))
    ;; Only call-graph nodes are functions; :require nodes are whole files.
    (contains? node :private?) (assoc :private? (boolean (:private? node)))
    (:kind node)     (assoc :kind (:kind node))
    (:arglists node) (assoc :arglists (:arglists node))
    (:location node) (assoc :location (:location node))))

(defn- barrier-node-ids
  "The NODES matching every pattern of BARRIER. Its :question, if any, is not
   considered, so these are then only candidates."
  [{:keys [calls names ns files]} nodes code]
  (let [calling (when calls (facts/symbols-calling code calls))
        node-ns (fn [node]
                  (or (:ns node)
                      (:module (selector/split-qualified-symbol (:symbol node)))))
        matches? (fn [[_ node]]
                   (and (or (nil? calls) (contains? calling (:symbol node)))
                        (or (nil? names)
                            (some #(selector/symbol-matches-name-pattern? (:symbol node) %) names))
                        (or (nil? ns)
                            (some #(selector/ns-matches-pattern? (node-ns node) %) ns))
                        (or (nil? files)
                            (matches-any-file-patterns? files (:path node)))))]
    (into #{} (comp (filter matches?) (map key)) nodes)))

(defn- without-edges-through
  "Remove every edge of ADJ into or out of BLOCKED nodes."
  [adj blocked]
  (if (empty? blocked)
    adj
    (into {}
          (keep (fn [[from edges]]
                  (when-not (contains? blocked from)
                    [from (into [] (remove #(contains? blocked (:to %))) edges)])))
          adj)))

(defn- node-unit
  "A unit asking RULE's questions about NODE. Its findings are only an input to
   propagation, so they are not reported."
  [rule unit-id node documents context-facts]
  (facts/attach-context {:unit-id unit-id
                         :rule rule
                         :target (node->target node (:scope rule))
                         :content (or (:content node) "")
                         :suppress-findings? true}
                        documents
                        context-facts))

(defn plan-graph-rule
  "Plan a hybrid transitive :graph rule against normalized FACTS
   ({:files :all-files :contexts :code/:clojure :changed-lines}).

   Returns a plan map with:
   - :rule, :graph, :roots (in-scope protected root node-ids)
   - :leaf-units (declarative units for leaf classification with :suppress-findings? true)
   - :error-units (fail-closed parse-error units for broken files)
   - :summary-unit-id ([rule-id :graph-propagation])
   - :barrier-check (what barrier-units needs), when the :barrier has a :question

   A :barrier without a :question is applied here: its nodes are cut out of the
   graph, so nothing reachable only through them is classified."
  [rule {:keys [files all-files contexts changed-lines] :as facts}]
  (let [cf (facts/code-facts facts)
        rule-id (:id rule)
        graph-spec (:graph rule)
        edges-kind (or (:edges graph-spec) :require)
        include-self? (if (contains? graph-spec :include-self) (:include-self graph-spec) true)
        max-depth (:max-depth graph-spec)
        leaves-patterns (:leaves graph-spec)
        source-files (if (seq all-files) all-files files)
        graph (if (= edges-kind :call)
                (graph/build-call-graph cf)
                (build-require-graph cf source-files))
        nodes (:nodes graph)
        barrier (:barrier graph-spec)
        barrier-ids (if barrier (barrier-node-ids barrier nodes cf) #{})
        blocked (if (:question barrier) #{} barrier-ids)
        adj (without-edges-through (:adj graph) blocked)
        all-paths (->> source-files (map (comp selector/normalize-path :path)) distinct sort vec)
        affected-paths (->> files (map (comp selector/normalize-path :path)) distinct sort vec)
        git-scoped? (or (some? changed-lines)
                        (and (seq all-files) (not= affected-paths all-paths)))
        changed-by-path (when (map? changed-lines)
                          (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
        matched-root-paths (set (filter facts/supported-code-file?
                                        (selector/select-rule-files rule all-paths)))
        all-root-ids
        (if (= edges-kind :call)
          (->> (vals nodes)
               (filter #(contains? matched-root-paths (:path %)))
               (filter #(or (= :fn (:scope rule)) (not (:private? %))))
               (map :node-id)
               sort
               vec)
          (->> matched-root-paths
               (filter #(contains? nodes %))
               sort
               vec))
        changed-node-ids
        (when git-scoped?
          (let [affected-set (set affected-paths)]
            (if (= edges-kind :call)
              (set (keep (fn [[nid n]]
                           (when (and (contains? affected-set (:path n))
                                      (facts/location-overlaps-changed-lines?
                                       (:location n)
                                       (when changed-by-path (get changed-by-path (:path n)))))
                             nid))
                         nodes))
              (set (filter #(contains? nodes %) affected-paths)))))
        open-root-ids (into [] (remove blocked) all-root-ids)
        in-scope-roots
        (if-not git-scoped?
          open-root-ids
          (->> open-root-ids
               (filter (fn [root-id]
                         (or (contains? changed-node-ids root-id)
                             (let [reach (graph/bfs-reachable adj [root-id] max-depth)]
                               (boolean (some #(contains? changed-node-ids %) (keys reach)))))))
               vec))
        ;; Collect union of reachable nodes across all in-scope roots
        reachable-entries
        (reduce (fn [acc root-id]
                  (let [reach (graph/bfs-reachable adj [root-id] max-depth)]
                    (reduce-kv (fn [a nid {:keys [depth]}]
                                 (if (and (zero? depth) (not include-self?))
                                   a
                                   (conj a nid)))
                               acc
                               reach)))
                #{}
                in-scope-roots)
        leaf-node-ids
        (->> reachable-entries
             (filter (fn [nid]
                       (let [p (:path (get nodes nid))]
                         (or (empty? leaves-patterns)
                             (matches-any-file-patterns? leaves-patterns p)))))
             sort
             vec)
        rule-context (when (seq leaf-node-ids)
                       (config/resolve-rule-context rule (or contexts {})))
        context-facts (facts/context-input facts)
        leaf-scope (if (= edges-kind :call) :fn :file)
        leaf-rule (assoc rule :scope leaf-scope)
        leaf-units
        (vec
         (for [nid leaf-node-ids]
           (assoc (node-unit leaf-rule [rule-id :leaf nid] (get nodes nid) rule-context context-facts)
                  :leaf-node-id nid)))
        ;; Fail closed on parse errors in matched roots or affected source files
        errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors cf))
        error-paths (sort (distinct (filter #(contains? errors-by-path %)
                                            (concat matched-root-paths affected-paths))))
        error-units
        (vec
         (for [p error-paths
               :let [err (get errors-by-path p)
                     target (cond-> {:path p :scope (:scope rule)}
                              (:location err) (assoc :location (:location err)))]]
           {:unit-id [rule-id :parse-error p]
            :rule rule
            :target target
            :extraction-error (assoc err :rule-id rule-id :target target)}))]
    (cond-> {:rule rule
             :graph (assoc graph :adj adj)
             :roots in-scope-roots
             :leaf-units leaf-units
             :error-units error-units
             :summary-unit-id [rule-id :graph-propagation]}
      (:question barrier)
      (assoc :barrier-check {:candidates barrier-ids
                             :rule (assoc (select-keys rule [:id :model :context])
                                          :scope leaf-scope
                                          :questions {:barrier (-> (:question barrier)
                                                                   (assoc :fail (:when (:question barrier)))
                                                                   (dissoc :when))})
                             :documents rule-context
                             :context-facts context-facts}))))

(defn- trace-steps
  "Locate each node on PATH: where it calls or requires the next node, and for the
   last node its own definition."
  [nodes adj path]
  (mapv (fn [node-id next-id]
          (let [node (get nodes node-id)
                edge (first (filter #(= next-id (:to %)) (get adj node-id)))
                location (or (:location edge) (:location node))]
            (cond-> {:label (node-label nodes node-id)
                     :path (:path node)}
              location (assoc :location location))))
        path
        (concat (rest path) [nil])))

(defn- worst-severity
  [findings propagate-mode]
  (let [sevs (set (map :severity findings))]
    (cond
      (contains? sevs :fail) :fail
      (and (= :all propagate-mode) (contains? sevs :warn)) :warn
      :else nil)))

(defn- tainted-leaves
  "The LEAF-RESULTS that violate RULE, as {node-id {:severity :findings :answers}}."
  [rule leaf-results]
  (let [propagate-mode (or (get-in rule [:graph :propagate]) :all)]
    (reduce-kv
     (fn [acc nid {:keys [findings answers]}]
       (if-let [sev (worst-severity findings propagate-mode)]
         (assoc acc nid {:severity sev
                         :findings findings
                         :answers answers})
         acc))
     {}
     leaf-results)))

(defn- reverse-adj
  [adj]
  (reduce (fn [acc [from to]] (update acc to (fnil conj []) {:to from}))
          {}
          (sort (distinct (for [[from edges] adj, {:keys [to]} edges] [from to])))))

(defn barrier-units
  "The units asking PLAN's :barrier :question, given its LEAF-RESULTS. Asks only
   about nodes on a path from a root to a violating leaf, both ends included."
  [{:keys [rule graph roots barrier-check]} leaf-results]
  (let [leaf-ids (keys (tainted-leaves rule leaf-results))]
    (if (or (nil? barrier-check) (empty? leaf-ids))
      []
      (let [{:keys [candidates documents context-facts]} barrier-check
            {:keys [nodes adj]} graph
            max-depth (get-in rule [:graph :max-depth])
            from-roots (graph/bfs-reachable adj roots max-depth)
            to-leaves (graph/bfs-reachable (reverse-adj adj) leaf-ids max-depth)
            on-path? (fn [nid]
                       (let [before (get-in from-roots [nid :depth])
                             after (get-in to-leaves [nid :depth])]
                         (and before after
                              (or (nil? max-depth) (<= (+ before after) max-depth)))))]
        (into []
              (comp (filter on-path?)
                    (map (fn [nid]
                           (assoc (node-unit (:rule barrier-check) [(:id rule) :barrier nid]
                                             (get nodes nid) documents context-facts)
                                  :barrier-node-id nid))))
              (sort candidates))))))

(defn- barrier-ids
  "The nodes whose BARRIER-RESULTS, {node-id {:findings [...]}}, make them barriers.
   A node whose question was skipped or failed has no result, so it is not one."
  [barrier-results]
  (into #{} (keep (fn [[nid {:keys [findings]}]] (when (seq findings) nid))) barrier-results))

(defn- barrier-report
  "Why no node on PATH was a barrier: the :predicate their answers had to satisfy,
   and each node :asked about, in path order. A node whose question was skipped or
   failed has no :answer. Nil when no node on PATH was asked about."
  [{:keys [graph barrier-check]} barrier-results path]
  (when-let [asked (seq (filter (:candidates barrier-check #{}) path))]
    {:predicate (get-in barrier-check [:rule :questions :barrier :fail])
     :asked (mapv (fn [nid]
                    (let [answer (get-in barrier-results [nid :answers :barrier])]
                      (cond-> {:label (node-label (:nodes graph) nid)}
                        answer (assoc :answer answer))))
                  asked)}))

(defn propagate-graph-rule
  "Deterministically propagate tainted leaf classifications through the planned
   dependency graph back to in-scope protected roots, along the shortest path that
   avoids every barrier.
   LEAF-RESULTS is {leaf-node-id -> {:findings [...] :answers {...}}}, and
   BARRIER-RESULTS is the same for the units of barrier-units."
  ([plan leaf-results] (propagate-graph-rule plan leaf-results {}))
  ([{:keys [rule graph roots] :as plan} leaf-results barrier-results]
   (let [rule-id (:id rule)
         blocked (barrier-ids barrier-results)
         graph-spec (:graph rule)
         include-self? (if (contains? graph-spec :include-self) (:include-self graph-spec) true)
         max-depth (:max-depth graph-spec)
         nodes (:nodes graph)
         adj (without-edges-through (:adj graph) blocked)
         tainted (tainted-leaves rule leaf-results)
         findings
         (mapcat
          (fn [root-id]
            (let [root-node (get nodes root-id)
                  reach (graph/bfs-reachable adj [root-id] max-depth)]
              (->> reach
                   (keep (fn [[target-nid {:keys [depth path first-edge]}]]
                           (when-let [taint (get tainted target-nid)]
                             (when (or include-self? (pos? depth))
                               (let [trace (mapv #(node-label nodes %) path)
                                     leaf-node (get nodes target-nid)
                                     base-target (node->target root-node (:scope rule))
                                     eff-loc (or (when (pos? depth) (:location first-edge))
                                                 (:location root-node))
                                     target (cond-> base-target
                                              eff-loc (assoc :location eff-loc))
                                     barrier (barrier-report plan barrier-results path)
                                     leaf-finding (first (sort-by #(if (= :fail (:severity %)) 0 1)
                                                                  (:findings taint)))
                                     sev (:severity taint)]
                                 (cond-> {:rule-id rule-id
                                          :question-id nil
                                          :graph-rule? true
                                          :target target
                                          :severity sev
                                          :trace trace
                                          :trace-steps (trace-steps nodes adj path)
                                          :predicate (or (:predicate leaf-finding) graph-spec)
                                          :answers (:answers taint)
                                          :leaf (cond-> {:path (:path leaf-node)
                                                         :node-id target-nid
                                                         :severity sev}
                                                  (:symbol leaf-node) (assoc :symbol (:symbol leaf-node)))
                                          :message (or (:message rule)
                                                       (str "Transitive dependency violation ("
                                                            (str/join " -> " trace) ")."))}
                                   barrier (assoc :barrier barrier)))))))
                   (sort-by (fn [f]
                              [(if (= :fail (:severity f)) 0 1)
                               (count (:trace f))
                               (:trace f)])))))
          (remove blocked roots))]
     (vec findings))))
