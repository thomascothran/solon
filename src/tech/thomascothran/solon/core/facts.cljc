(ns tech.thomascothran.solon.core.facts
  "Pure, portable codebase fact model, extractor capability derivation,
   multi-language fact merging, source slicing, and rule-to-unit expansion.

   What it owns:
     - Deriving required extractor capabilities from resolved config
       (so pure :file configs never invoke language analyzers).
     - Partitioning matched files across registered languages (via core.lang).
     - Merging normalized per-language code facts into one deterministic map.
     - Expanding declarative rules (:file, :public-fn, :fn, :docstring) against
       normalized facts into evaluation units (and fail-closed parse-error units).

   Per-language analysis normalizers live in tech.thomascothran.solon.core.facts.*
   and are re-exported here for backwards compatibility."
  (:require [clojure.walk :as walk]
            [tech.thomascothran.solon.context :as context]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.facts.clojure :as facts-clj]
            [tech.thomascothran.solon.core.facts.common :as common]
            [tech.thomascothran.solon.core.facts.java :as facts-java]
            [tech.thomascothran.solon.core.facts.typescript :as facts-ts]
            [tech.thomascothran.solon.core.graph :as graph]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

;; ---------------------------------------------------------------------------
;; Language metadata aliases (delegating to core.lang)
;; ---------------------------------------------------------------------------

(def clojure-extensions
  (:extensions (lang/language-for-id :clojure)))

(def js-ts-extensions
  (:extensions (lang/language-for-id :js-ts)))

(def js-ts-langs
  (:langs (lang/language-for-id :js-ts)))

(def java-extensions
  (:extensions (lang/language-for-id :java)))

(def symbol-scopes
  #{:public-fn :fn :docstring})

(def supported-scopes
  #{:file :public-fn :fn :docstring})

(def clojure-capabilities
  #{:clojure/symbols :clojure/requires :clojure/var-usages :clojure/locals :clojure/graph})

(defn clojure-file?
  "Return true when PATH has a recognized Clojure source extension."
  [path]
  (lang/lang-file? :clojure path))

(defn js-ts-file?
  "Return true when PATH has a recognized JavaScript or TypeScript source extension."
  [path]
  (lang/lang-file? :js-ts path))

(defn java-file?
  "Return true when PATH has a recognized Java source extension."
  [path]
  (lang/lang-file? :java path))

(defn supported-code-file?
  "Return true when PATH has a source extension supported by a Solon language extractor."
  [path]
  (lang/supported-code-file? path))

(defn default-lang-for-path
  "Infer default dialect keyword from a Clojure file path."
  [path]
  (or (when (lang/lang-file? :clojure path)
        (lang/default-dialect-for-path path))
      :clj))

(defn default-js-ts-lang-for-path
  "Infer default dialect keyword from a JavaScript or TypeScript file path."
  [path]
  (or (when (lang/lang-file? :js-ts path)
        (lang/default-dialect-for-path path))
      :js))

(defn qualified-symbol
  "Format a qualified symbol string from MODULE-OR-NS and NAME-STR using the
   separator defined by the language descriptor for LANGS-OR-PATH."
  [module-or-ns name-str langs-or-path]
  (lang/qualified-symbol module-or-ns name-str langs-or-path))

;; ---------------------------------------------------------------------------
;; Capability derivation
;; ---------------------------------------------------------------------------

(defn- code-contexts
  "The [name spec] entries of RULE's :context that are built from code."
  [rule]
  (filter (comp config/code-context? val) (:context rule)))

(defn- context-capabilities
  [rule]
  (into #{} (mapcat (comp context/required-capabilities val)) (code-contexts rule)))

(defn rule-capabilities
  "Return the set of extractor capabilities required by a single RULE."
  [rule]
  (let [scope (:scope rule)
        explicit (:capabilities rule)
        check (:check rule)
        graph (:graph rule)]
    (cond-> (conj (context-capabilities rule) :file/contents)
      (or (contains? symbol-scopes scope)
          (seq (:names rule)))
      (conj :clojure/symbols)

      (seq (:calls rule))
      (into #{:clojure/symbols :clojure/var-usages})

      (= :forbid-requires (:type check))
      (-> (conj :clojure/requires)
          (cond-> (or (seq (:forbid-files check)) (seq (:allow-files check)))
            (conj :clojure/graph)))

      (= :module-encapsulation (:type check))
      (into #{:clojure/requires :clojure/graph})

      (= :forbid-var-usages (:type check))
      (conj :clojure/var-usages)

      (= :forbid-closed-over-locals (:type check))
      (into #{:clojure/var-usages :clojure/locals})

      (some? graph)
      (-> (conj :clojure/graph)
          (into (if (= :call (:edges graph))
                  #{:clojure/symbols :clojure/var-usages}
                  #{:clojure/requires})))

      (seq explicit)
      (into explicit))))

(defn required-capabilities
  "Derive the full set of extractor capabilities needed for a resolved CONFIG
   (aggregating across :rules and :plugins). When every rule targets :file and
   no deterministic/graph rules or plugin capabilities request code analysis,
   returns #{:file/contents} so language analyzers are skipped completely."
  [resolved-config]
  (let [from-rules (reduce (fn [acc rule]
                             (into acc (rule-capabilities rule)))
                           #{:file/contents}
                           (:rules resolved-config))]
    (reduce (fn [acc plugin]
              (if (seq (:capabilities plugin))
                (into acc (:capabilities plugin))
                acc))
            from-rules
            (:plugins resolved-config))))

(defn clojure-capabilities?
  "Return true if CAPABILITIES requires any :clojure/* extraction."
  [capabilities]
  (boolean (some #(= "clojure" (namespace %)) capabilities)))

(defn code-capabilities?
  "Return true if CAPABILITIES requires language-level code extraction
   (:clojure/*, :code/*, :typescript/*, or :js/*)."
  [capabilities]
  (boolean (some #(contains? #{"clojure" "code" "typescript" "js"} (namespace %)) capabilities)))

(defn graph-capabilities?
  "Return true if CAPABILITIES requires full codebase graph context."
  [capabilities]
  (boolean (some #{:clojure/graph :code/graph :typescript/graph :js/graph} capabilities)))

(defn empty-code-facts
  "Return an empty canonical code facts map."
  []
  (common/empty-code-facts))

(defn code-facts
  "Retrieve the normalized multi-language code facts map from FACTS,
   preferring :code when present and falling back to :clojure."
  [facts]
  (or (:code facts) (:clojure facts)))

;; ---------------------------------------------------------------------------
;; Changed-line overlap & language-partitioned file selection
;; ---------------------------------------------------------------------------

(defn location-overlaps-changed-lines?
  "Return true when 1-based LOCATION ({:line :end-line}) overlaps CHANGED-RANGES.
   CHANGED-RANGES may be nil, :all (no filtering / new file), or a sequence of
   inclusive [start-line end-line] pairs."
  [location changed-ranges]
  (cond
    (or (nil? changed-ranges) (= :all changed-ranges))
    true

    (empty? changed-ranges)
    false

    :else
    (let [start-line (or (:line location) 0)
          end-line (or (:end-line location) start-line)]
      (boolean
       (some (fn [[r-start r-end]]
               (and (<= r-start end-line)
                    (>= r-end start-line)))
             changed-ranges)))))

(defn rule-code-paths
  "Return the PATHS matched by RULE's :files that RULE can analyze: Clojure files
   for :forbid-closed-over-locals, otherwise files of any registered language."
  [rule paths]
  (filter (if (= :forbid-closed-over-locals (get-in rule [:check :type]))
            clojure-file?
            lang/supported-code-file?)
          (selector/select-rule-files rule paths)))

(defn target-paths-for-lang
  "Return the sorted vector of normalized file paths for LANG-ID to analyze.
   When any rule requires graph capabilities (or :include-all? is true), returns
   all LANG-ID files in FILES so cross-file graphs are complete; otherwise
   returns only LANG-ID files matched by rules requiring code capabilities."
  ([lang-id rules files]
   (target-paths-for-lang lang-id rules files {}))
  ([lang-id rules files {:keys [include-all?]}]
   (let [all-paths (vec (sort (map (comp selector/normalize-path :path) files)))
         needs-graph? (boolean (some #(graph-capabilities? (rule-capabilities %)) rules))]
     (if (or include-all? needs-graph?)
       (vec (filter #(lang/lang-file? lang-id %) all-paths))
       (let [code-rules (filter #(code-capabilities? (rule-capabilities %)) rules)]
         (->> code-rules
              (mapcat #(rule-code-paths % all-paths))
              (filter #(lang/lang-file? lang-id %))
              distinct
              sort
              vec))))))

(defn select-files-for-lang
  "Filter FILES to normalized file maps belonging to LANG-ID matched by at least
   one rule in RULES requiring code analysis capabilities."
  ([lang-id rules files]
   (select-files-for-lang lang-id rules files {}))
  ([lang-id rules files opts]
   (let [target-paths (set (target-paths-for-lang lang-id rules files opts))]
     (into []
           (keep (fn [f]
                   (let [norm (selector/normalize-path (:path f))]
                     (when (contains? target-paths norm)
                       (assoc f :path norm)))))
           files))))

(defn select-files-by-lang
  "Partition FILES into a map of {lang-id [file-maps...]} containing only
   registered languages with at least one targeted file.
   When :include-all? is true (or any rule requires graph capabilities),
   includes every supported code file grouped by its registered :lang-id;
   otherwise includes only files matched by rules requiring code capabilities."
  ([rules files]
   (select-files-by-lang rules files {}))
  ([rules files {:keys [include-all?]}]
   (let [norm-files (mapv #(update % :path selector/normalize-path) files)
         all-paths (vec (sort (map :path norm-files)))
         needs-graph? (boolean (some #(graph-capabilities? (rule-capabilities %)) rules))
         target-paths (if (or include-all? needs-graph?)
                        (set (filter lang/supported-code-file? all-paths))
                        (let [code-rules (filter #(code-capabilities? (rule-capabilities %)) rules)]
                          (->> code-rules
                               (mapcat #(rule-code-paths % all-paths))
                               set)))]
     (->> norm-files
          (filter #(contains? target-paths (:path %)))
          (group-by #(-> % :path lang/language-for-path :id))
          (into {}
                (keep (fn [[lang-id fs]]
                        (when (and lang-id (seq fs))
                          [lang-id (vec fs)]))))))))

(defn clojure-target-paths
  "Return the sorted vector of normalized Clojure file paths to analyze."
  [rules files]
  (target-paths-for-lang :clojure rules files))

(defn select-clojure-files
  "Filter FILES to normalized Clojure file maps matched by at least one rule in
   RULES that requires code analysis capabilities."
  [rules files]
  (select-files-for-lang :clojure rules files))

(defn js-ts-target-paths
  "Return the sorted vector of normalized JS/TS file paths to analyze."
  [rules files]
  (target-paths-for-lang :js-ts rules files))

(defn select-js-ts-files
  "Filter FILES to normalized JS/TS file maps matched by at least one rule in
   RULES that requires code analysis capabilities."
  [rules files]
  (select-files-for-lang :js-ts rules files))

(defn java-target-paths
  "Return the sorted vector of normalized Java file paths to analyze."
  [rules files]
  (target-paths-for-lang :java rules files))

(defn select-java-files
  "Filter FILES to normalized Java file maps matched by at least one rule in
   RULES that requires code analysis capabilities."
  [rules files]
  (select-files-for-lang :java rules files))

;; ---------------------------------------------------------------------------
;; Source slicing & normalizer delegates (backwards compatibility)
;; ---------------------------------------------------------------------------

(defn slice-source
  "Extract exact substring from CONTENT using a 1-based location map
   {:line :col :end-line :end-col} (where :col is 1-based inclusive and
   :end-col is 1-based exclusive, matching clj-kondo and edamame).
   Returns nil when bounds are absent or out of range."
  [content location]
  (common/slice-source content location))

(defn normalize-clojure-analysis
  "Normalize raw clj-kondo :analysis, edamame AST metadata (:ast-by-path), and
   :kondo-findings into the canonical code fact map.
   Delegates to tech.thomascothran.solon.core.facts.clojure/normalize-clojure-analysis."
  [opts]
  (facts-clj/normalize-clojure-analysis opts))

(defn normalize-ts-analysis
  "Normalize raw TypeScript/JavaScript extractor output into the canonical code
   fact map.
   Delegates to tech.thomascothran.solon.core.facts.typescript/normalize-ts-analysis."
  [opts]
  (facts-ts/normalize-ts-analysis opts))

(defn normalize-java-analysis
  "Normalize raw Java extractor output into the canonical code fact map.
   Delegates to tech.thomascothran.solon.core.facts.java/normalize-java-analysis."
  [opts]
  (facts-java/normalize-java-analysis opts))

(defn merge-code-facts
  "Merge multiple normalized language fact maps into a single deterministically
   ordered code fact map."
  [& fact-maps]
  (let [non-nil (remove nil? fact-maps)
        ;; Only extracted on request, so present only when some map has them.
        optional (into {}
                       (keep (fn [k]
                               (when (some #(contains? % k) non-nil)
                                 [k (->> non-nil
                                         (mapcat k)
                                         (sort-by (juxt :path
                                                        #(get-in % [:location :line] 0)
                                                        #(get-in % [:location :col] 0)))
                                         vec)])))
                       [:local-usages :calls :references])]
    (merge
     optional
     {:namespaces (->> non-nil
                       (mapcat :namespaces)
                       (sort-by (fn [n] [(:path n)
                                         (get-in n [:location :line] 0)
                                         (get-in n [:location :col] 0)
                                         (or (:ns n) "")]))
                       vec)
      :requires (->> non-nil
                     (mapcat :requires)
                     (sort-by (fn [r] [(:path r)
                                       (get-in r [:location :line] 0)
                                       (get-in r [:location :col] 0)
                                       (or (:from r) "")
                                       (or (:to r) "")
                                       (or (:alias r) "")]))
                     vec)
      :definitions (->> non-nil
                        (mapcat :definitions)
                        (sort-by (fn [d] [(:path d)
                                          (get-in d [:location :line] 0)
                                          (get-in d [:location :col] 0)
                                          (or (:symbol d) "")]))
                        vec)
      :var-usages (->> non-nil
                       (mapcat :var-usages)
                       (sort-by (fn [u] [(:path u)
                                         (get-in u [:location :line] 0)
                                         (get-in u [:location :col] 0)
                                         (or (:from-ns u) "")
                                         (or (:from-var u) "")
                                         (or (:to-ns u) "")
                                         (or (:to-var u) "")]))
                       vec)
      :errors (->> non-nil
                   (mapcat :errors)
                   (sort-by (fn [e] [(:path e)
                                     (get-in e [:location :line] 0)
                                     (get-in e [:location :col] 0)]))
                   vec)})))

;; ---------------------------------------------------------------------------
;; Rule-to-unit expansion
;; ---------------------------------------------------------------------------

(defn- build-symbol-unit-ids
  "Assign deterministic unit-ids for a sequence of symbol items in a single
   (rule, path). Uses [rule-id path symbol] when unique in the file, and
   [rule-id path symbol idx] when the same symbol appears multiple times
   (e.g. distinct reader-conditional branches)."
  [rule-id path items sym-fn]
  (let [counts (frequencies (map sym-fn items))]
    (first
     (reduce
      (fn [[acc seen] item]
        (let [sym (sym-fn item)
              occ (get seen sym 0)
              uid (if (> (get counts sym 1) 1)
                    [rule-id path sym occ]
                    [rule-id path sym])]
          [(conj acc [uid item])
           (assoc seen sym (inc occ))]))
      [[] {}]
      items))))

(defn- make-parse-error-unit
  [rule path err]
  (let [target (cond-> {:path path
                        :scope (:scope rule)}
                 (:location err) (assoc :location (:location err)))]
    {:unit-id [(:id rule) path]
     :rule rule
     :target target
     :extraction-error (assoc err
                              :rule-id (:id rule)
                              :target target)}))

(defn semantic-rule?
  "Return true when RULE is a standard semantic question rule (neither
   deterministic :check nor hybrid transitive :graph)."
  [rule]
  (and (nil? (:check rule))
       (nil? (:graph rule))))

(defn- definition-usage-key
  [d]
  (let [path (selector/normalize-path (:path d))
        parsed (when-let [s (:symbol d)]
                 (selector/split-qualified-symbol s))
        ns-str (or (:ns d)
                   (when (:sep parsed) (:module parsed)))
        name-str (or (:name d)
                     (when parsed
                       (if (:sep parsed) (:name parsed) (:module parsed))))]
    [path ns-str name-str]))

(defn- index-var-usages-by-def
  "Index normalized :var-usages by [path from-ns from-var], keeping only usages
   originating inside a named definition and targeting a qualified var."
  [var-usages]
  (reduce
   (fn [acc u]
     (let [path (when (:path u) (selector/normalize-path (:path u)))
           from-ns (:from-ns u)
           from-var (:from-var u)
           to-ns (:to-ns u)
           to-var (:to-var u)]
       (if (and path from-ns from-var to-ns to-var)
         (update acc [path from-ns from-var] (fnil conj []) u)
         acc)))
   {}
   var-usages))

(defn- location-contains?
  "Return true when outer definition location D-LOC contains usage location U-LOC.
   Falls back to true when full location bounds are absent (e.g. minimal fixtures)."
  [d-loc u-loc]
  (let [d-line (:line d-loc)
        d-end-line (:end-line d-loc)
        u-line (:line u-loc)]
    (if (and (integer? d-line) (integer? d-end-line) (integer? u-line))
      (let [d-col (:col d-loc)
            d-end-col (:end-col d-loc)
            u-col (:col u-loc)
            after-start? (or (> u-line d-line)
                             (and (= u-line d-line)
                                  (or (not (integer? d-col))
                                      (not (integer? u-col))
                                      (>= u-col d-col))))
            before-end? (or (< u-line d-end-line)
                            (and (= u-line d-end-line)
                                 (or (not (integer? d-end-col))
                                     (not (integer? u-col))
                                     (<= u-col d-end-col))))]
        (and after-start? before-end?))
      true)))

(defn- usage-belongs-to-definition?
  "Return true when var usage U belongs to definition D (accounting for .cljc
   dialect overlap and source range containment when present)."
  [d u]
  (let [d-langs (:langs d)
        u-langs (:langs u)
        lang-ok? (if (and (seq d-langs) (seq u-langs))
                   (boolean (some d-langs u-langs))
                   true)]
    (and lang-ok?
         (location-contains? (:location d) (:location u)))))

(defn- definition-matches-calls?
  "Return true when CALL-PATTERNS is empty, or when definition D directly uses
   at least one qualified var matching any pattern in CALL-PATTERNS."
  [d call-patterns usages-by-def]
  (if (empty? call-patterns)
    true
    (let [usages (get usages-by-def (definition-usage-key d))]
      (boolean
       (some (fn [u]
               (when (usage-belongs-to-definition? d u)
                 (let [qualified (qualified-symbol (:to-ns u) (:to-var u) (or (:langs u) (:path u)))]
                   (some #(selector/var-matches-pattern? qualified %) call-patterns))))
             usages)))))

(defn- definition-matches-names?
  "Return true when NAME-PATTERNS is empty, or when definition D's symbol
   matches any pattern in NAME-PATTERNS."
  [d name-patterns]
  (if (empty? name-patterns)
    true
    (let [sym (or (:symbol d)
                  (when (and (:ns d) (:name d))
                    (qualified-symbol (:ns d) (:name d) (or (:langs d) (:path d))))
                  (:name d))]
      (boolean
       (some #(selector/symbol-matches-name-pattern? sym %) name-patterns)))))

(defn symbols-calling
  "Return the set of function symbols in CODE that directly use a var matching
   CALL-PATTERNS. A symbol with several definitions (overloads, or reader-conditional
   branches) is included only when every one of them does."
  [code call-patterns]
  (let [usages-by-def (index-var-usages-by-def (:var-usages code))]
    (into #{}
          (keep (fn [[sym defs]]
                  (when (every? #(definition-matches-calls? % call-patterns usages-by-def) defs)
                    sym)))
          (group-by :symbol (filter #(and (:callable? %) (:symbol %)) (:definitions code))))))

(defn context-input
  "What FACTS offers context methods, as the :facts of their input. The call index
   is shared by every target and only computed if a context reads it."
  [{:keys [files all-files] :as facts}]
  (let [code (code-facts facts)]
    {:files (if (seq all-files) all-files files)
     :code code
     :call-index (delay (graph/call-index code))}))

(defn- plain-data
  "Return X with every lazy part realized, or throw when it holds something other
   than data, which could be neither sent to the model nor cached reliably."
  [x]
  (walk/postwalk
   (fn [v]
     (if (or (nil? v) (string? v) (number? v) (boolean? v)
             (keyword? v) (symbol? v) (coll? v))
       v
       (throw (ex-info (str "returned something that is not plain data: " (pr-str v)) {}))))
   x))

(defn attach-context
  "Add UNIT's :context: DOCUMENTS (its rule's resolved documents, or nil) plus each
   of the rule's code contexts, built for this unit from CONTEXT-FACTS (see
   context-input). When one cannot be built, return the unit with an
   :extraction-error, so that it fails without asking the model."
  [{:keys [rule target content] :as unit} documents context-facts]
  (let [built (reduce
               (fn [acc [ctx-key spec]]
                 (try
                   (assoc acc ctx-key
                          (plain-data
                           (context/build-context spec {:target target
                                                        :content content
                                                        :facts context-facts})))
                   (catch #?(:clj Throwable :cljs :default) e
                     (reduced
                      {::error {:type :solon/context-error
                                :rule-id (:id rule)
                                :target target
                                :context-key ctx-key
                                :message (str "Could not build context " (pr-str ctx-key)
                                              " (" (pr-str (:type spec)) "): "
                                              (or (ex-message e) (str e)))}}))))
               documents
               (code-contexts rule))]
    (cond
      (::error built) (assoc unit :extraction-error (::error built))
      (some? built)   (assoc unit :context built)
      :else           unit)))

(defn- resolve-single-rule-targets
  [rule {:keys [files-by-path all-paths defs-by-path ns-by-path
                usages-by-def errors-by-path changed-by-path
                resolved-contexts context-facts include-doc-location?]}]
  (let [scope (:scope rule)
        rule-id (:id rule)
        call-patterns (:calls rule)
        name-patterns (:names rule)
        fn-filtered? (or (seq call-patterns) (seq name-patterns))
        matched-paths (selector/select-rule-files rule all-paths)
        rule-context (when (and (some? resolved-contexts) (seq matched-paths))
                       (config/resolve-rule-context rule resolved-contexts))
        with-context (if (some? rule-context)
                       #(attach-context % rule-context context-facts)
                       identity)
        context-reads-code? (code-capabilities? (context-capabilities rule))]
    (case scope
      :file
      (for [matched-path matched-paths
            :let [file-fact (get files-by-path matched-path)
                  err (when context-reads-code? (get errors-by-path matched-path))]]
        (if err
          (make-parse-error-unit rule matched-path err)
          (with-context {:unit-id [rule-id matched-path]
                         :rule rule
                         :target {:path matched-path
                                  :scope :file}
                         :content (:content file-fact)})))

      (:public-fn :fn)
      (mapcat
       (fn [matched-path]
         (if-let [err (get errors-by-path matched-path)]
           [(make-parse-error-unit rule matched-path err)]
           (let [hunks (when changed-by-path (get changed-by-path matched-path))
                 defs (->> (get defs-by-path matched-path)
                           (filter :callable?)
                           (filter #(or (= scope :fn) (not (:private? %))))
                           (filter #(definition-matches-names? % name-patterns))
                           (filter #(definition-matches-calls? % call-patterns usages-by-def))
                           (filter #(location-overlaps-changed-lines? (:location %) hunks))
                           vec)]
             (for [[uid d] (build-symbol-unit-ids rule-id matched-path defs :symbol)]
               (with-context
                 {:unit-id uid
                  :rule rule
                  :target (cond-> {:path matched-path
                                   :scope scope
                                   :symbol (:symbol d)
                                   :kind (:kind d)
                                   :private? (boolean (:private? d))
                                   :location (:location d)}
                            (seq (:arglists d)) (assoc :arglists (:arglists d)))
                  :content (:source d)})))))
       (filter supported-code-file? matched-paths))

      :docstring
      (mapcat
       (fn [matched-path]
         (if-let [err (get errors-by-path matched-path)]
           [(make-parse-error-unit rule matched-path err)]
           (let [hunks (when changed-by-path (get changed-by-path matched-path))
                 ns-items (when-not fn-filtered?
                            (map (fn [n]
                                   {:symbol (:ns n)
                                    :kind :ns
                                    :doc (:doc n)
                                    :location (:location n)
                                    :doc-location (:doc-location n)})
                                 (get ns-by-path matched-path)))
                 fn-items (->> (get defs-by-path matched-path)
                               (filter #(and (:callable? %) (not (:private? %))))
                               (filter #(definition-matches-names? % name-patterns))
                               (filter #(definition-matches-calls? % call-patterns usages-by-def))
                               (map (fn [d]
                                      {:symbol (:symbol d)
                                       :kind (:kind d)
                                       :arglists (:arglists d)
                                       :doc (:doc d)
                                       :location (:location d)
                                       :doc-location (:doc-location d)})))
                 items (->> (concat ns-items fn-items)
                            (filter (fn [item]
                                      (or (location-overlaps-changed-lines? (:location item) hunks)
                                          (and (:doc-location item)
                                               (location-overlaps-changed-lines? (:doc-location item) hunks)))))
                            (sort-by (fn [item]
                                       [(get-in item [:location :line] 0)
                                        (get-in item [:location :col] 0)
                                        (:symbol item)]))
                            vec)]
             (for [[uid item] (build-symbol-unit-ids rule-id matched-path items :symbol)
                   :let [doc (:doc item)
                         missing? (nil? doc)]]
               (with-context
                 (cond-> {:unit-id uid
                          :rule rule
                          :target (cond-> {:path matched-path
                                           :scope :docstring
                                           :symbol (:symbol item)
                                           :kind (:kind item)
                                           :missing-docstring? missing?
                                           :location (or (:doc-location item) (:location item))}
                                    (seq (:arglists item)) (assoc :arglists (:arglists item)))
                          :content (or doc "")}
                   (and include-doc-location? (some? (:doc-location item)))
                   (assoc :doc-location (:doc-location item))))))))
       (filter supported-code-file? matched-paths))

      ;; Unknown / unsupported scopes pass through to fail-closed bthreads.
      (for [matched-path matched-paths
            :let [file-fact (get files-by-path matched-path)]]
        (cond-> {:unit-id [rule-id matched-path]
                 :rule rule
                 :target {:path matched-path
                          :scope scope}
                 :content (:content file-fact)}
          (some? rule-context) (assoc :context rule-context))))))

(defn resolve-rule-scoped-targets
  "Resolve target units for a single RULE across :file, :public-fn, :fn, or
   :docstring scopes against normalized FACTS ({:files :code/:clojure :changed-lines}).
   Used by scoped deterministic checks such as :forbid-patterns."
  [rule {:keys [files changed-lines] :as facts}]
  (let [cf (code-facts facts)
        files-by-path (into {} (map (fn [f] [(selector/normalize-path (:path f)) f]) files))
        idx {:files-by-path files-by-path
             :all-paths (vec (sort (keys files-by-path)))
             :defs-by-path (group-by :path (:definitions cf))
             :ns-by-path (group-by :path (:namespaces cf))
             :usages-by-def (index-var-usages-by-def (:var-usages cf))
             :errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors cf))
             :changed-by-path (when (map? changed-lines)
                                (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
             :resolved-contexts nil
             :include-doc-location? true}]
    (vec (resolve-single-rule-targets rule idx))))

(defn resolve-rule-units
  "Expand configured semantic RULES against normalized FACTS
   ({:files :contexts :code/:clojure :changed-lines}) into an ordered vector of
   evaluation units {:unit-id :rule :target :content :context} (or fail-closed
   {:extraction-error ...} units when a matched source file failed to parse).
   When a rule specifies :names and/or :calls, symbol scopes (:public-fn, :fn,
   :docstring) are filtered to matching definitions.
   When :changed-lines is present (Git hunk diff mode), symbol scopes
   (:public-fn, :fn, :docstring) are filtered to definitions overlapping a
   changed hunk."
  [rules {:keys [files contexts changed-lines] :as facts}]
  (let [cf (code-facts facts)
        files-by-path (into {} (map (fn [f] [(selector/normalize-path (:path f)) f]) files))
        idx {:files-by-path files-by-path
             :all-paths (vec (sort (keys files-by-path)))
             :defs-by-path (group-by :path (:definitions cf))
             :ns-by-path (group-by :path (:namespaces cf))
             :usages-by-def (index-var-usages-by-def (:var-usages cf))
             :errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors cf))
             :changed-by-path (when (map? changed-lines)
                                (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
             :resolved-contexts (or contexts {})
             :context-facts (context-input facts)
             :include-doc-location? false}
        semantic-rules (filter semantic-rule? rules)]
    (vec (mapcat #(resolve-single-rule-targets % idx) semantic-rules))))
