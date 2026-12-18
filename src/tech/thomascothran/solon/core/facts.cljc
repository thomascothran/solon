(ns tech.thomascothran.solon.core.facts
  "Pure, portable codebase fact model, extractor capability derivation,
   Clojure analysis normalization, source slicing, and rule-to-unit expansion.

   What it owns:
     - Deriving required extractor capabilities from resolved solon.edn config
       (so pure :file configs never invoke language analyzers).
     - Normalizing raw clj-kondo analysis + edamame AST metadata into a stable,
       deduplicated (.cljc-aware), deterministically ordered :clojure fact map.
     - Pure 1-based line/column source slicing from raw file strings.
     - Expanding declarative rules (:file, :public-fn, :fn, :docstring) against
       normalized facts into evaluation units (and fail-closed parse-error units)."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.selector :as selector]))

(def clojure-extensions
  #{".clj" ".cljs" ".cljc" ".bb"})

(def symbol-scopes
  #{:public-fn :fn :docstring})

(def supported-scopes
  #{:file :public-fn :fn :docstring})

(def clojure-capabilities
  #{:clojure/symbols :clojure/requires :clojure/var-usages :clojure/graph})

(def ^:private defn-defs
  #{"clojure.core/defn" "cljs.core/defn"})

(def ^:private defn-private-defs
  #{"clojure.core/defn-" "cljs.core/defn-"})

(def ^:private defmacro-defs
  #{"clojure.core/defmacro" "cljs.core/defmacro"})

(def ^:private defmulti-defs
  #{"clojure.core/defmulti" "cljs.core/defmulti"})

(defn clojure-file?
  "Return true when PATH has a recognized Clojure source extension."
  [path]
  (when (string? path)
    (let [lower (str/lower-case (selector/normalize-path path))]
      (boolean (some #(str/ends-with? lower %) clojure-extensions)))))

(defn default-lang-for-path
  "Infer default dialect keyword from a Clojure file path."
  [path]
  (let [lower (str/lower-case (or path ""))]
    (cond
      (str/ends-with? lower ".cljs") :cljs
      (str/ends-with? lower ".bb")   :bb
      :else                          :clj)))

(defn rule-capabilities
  "Return the set of extractor capabilities required by a single RULE."
  [rule]
  (let [scope (:scope rule)
        explicit (:capabilities rule)
        check (:check rule)
        graph (:graph rule)]
    (cond-> #{:file/contents}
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
   no deterministic/graph rules or plugin capabilities request Clojure analysis,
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

(defn graph-capabilities?
  "Return true if CAPABILITIES requires full codebase Clojure graph context."
  [capabilities]
  (contains? capabilities :clojure/graph))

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

(defn clojure-target-paths
  "Return the sorted vector of normalized Clojure file paths to analyze.
   When any rule requires :clojure/graph, returns all Clojure files in FILES so
   cross-file require and call graphs are complete; otherwise returns only
   Clojure files matched by rules requiring :clojure/* capabilities."
  [rules files]
  (let [all-paths (vec (sort (map (comp selector/normalize-path :path) files)))
        needs-graph? (boolean (some #(graph-capabilities? (rule-capabilities %)) rules))]
    (if needs-graph?
      (vec (filter clojure-file? all-paths))
      (let [clj-rules (filter #(clojure-capabilities? (rule-capabilities %)) rules)]
        (->> clj-rules
             (mapcat #(selector/select-files (:files %) all-paths))
             (filter clojure-file?)
             distinct
             sort
             vec)))))

(defn select-clojure-files
  "Filter FILES to normalized Clojure file maps matched by at least one rule in
   RULES that requires :clojure/* capabilities."
  [rules files]
  (let [target-paths (set (clojure-target-paths rules files))]
    (into []
          (keep (fn [f]
                  (let [norm (selector/normalize-path (:path f))]
                    (when (contains? target-paths norm)
                      (assoc f :path norm)))))
          files)))

(defn slice-source
  "Extract exact substring from CONTENT using a 1-based location map
   {:line :col :end-line :end-col} (where :col is 1-based inclusive and
   :end-col is 1-based exclusive, matching clj-kondo and edamame).
   Returns nil when bounds are absent or out of range."
  [content {:keys [line col end-line end-col]}]
  (when (and (string? content)
             (integer? line) (integer? col)
             (integer? end-line) (integer? end-col)
             (pos? line) (pos? col)
             (>= end-line line))
    (let [lines (str/split content #"\r?\n" -1)
          n-lines (count lines)]
      (when (<= end-line n-lines)
        (let [start-idx (dec line)
              end-idx (dec end-line)]
          (if (= start-idx end-idx)
            (let [s (nth lines start-idx)
                  c0 (max 0 (min (count s) (dec col)))
                  c1 (max c0 (min (count s) (dec end-col)))]
              (subs s c0 c1))
            (let [first-s (nth lines start-idx)
                  first-part (subs first-s (max 0 (min (count first-s) (dec col))))
                  mid-parts (subvec lines (inc start-idx) end-idx)
                  last-s (nth lines end-idx)
                  last-part (subs last-s 0 (max 0 (min (count last-s) (dec end-col))))]
              (str/join "\n" (concat [first-part] mid-parts [last-part])))))))))

(defn- location-from-kondo
  [{:keys [row col end-row end-col name-end-row name-end-col]}]
  (when (and (integer? row) (integer? col))
    (let [er (or end-row name-end-row)
          ec (or end-col name-end-col)]
      (cond-> {:line row
               :col col}
        (integer? er) (assoc :end-line er)
        (integer? ec) (assoc :end-col ec)))))

(defn- merge-location
  [loc-a loc-b]
  (let [a (or loc-a {})
        b (or loc-b {})]
    (when (or (:line a) (:line b))
      (cond-> {:line (or (:line a) (:line b))
               :col (or (:col a) (:col b))}
        (or (:end-line a) (:end-line b)) (assoc :end-line (or (:end-line a) (:end-line b)))
        (or (:end-col a) (:end-col b))   (assoc :end-col (or (:end-col a) (:end-col b)))))))

(defn- sym->str
  [x]
  (when (some? x)
    (cond
      (string? x) x
      (symbol? x) (str x)
      (keyword? x) (if-let [ns-part (namespace x)]
                     (str ns-part "/" (name x))
                     (name x))
      :else (str x))))

(defn- classify-definition
  [vd ast-info]
  (let [defined-by (sym->str (:defined-by vd))
        lint-as (sym->str (:defined-by->lint-as vd))
        effective (or lint-as defined-by)
        kind (cond
               (contains? defn-defs defined-by)         :defn
               (contains? defn-private-defs defined-by) :defn-
               (contains? defmacro-defs defined-by)     :defmacro
               (contains? defmulti-defs defined-by)     :defmulti
               (or (contains? defn-defs effective)
                   (contains? defn-private-defs effective))
               :custom-defn
               (contains? defmacro-defs effective)
               :custom-defmacro
               (:fn-def? ast-info)                      :def-fn
               :else                                    :def)
        callable? (not= kind :def)
        private? (boolean
                  (or (:private vd)
                      (get-in vd [:meta :private])
                      (= kind :defn-)
                      (contains? defn-private-defs effective)
                      (:private? ast-info)))]
    {:kind kind
     :callable? callable?
     :private? private?
     :defined-by defined-by
     :lint-as lint-as}))

(defn- syntax-finding?
  [{:keys [type]}]
  (contains? #{:syntax :reader-error} type))

(defn- collect-parse-errors
  [ast-by-path kondo-findings]
  (let [ast-errors (reduce-kv
                    (fn [acc path info]
                      (if-let [err (:error info)]
                        (assoc acc path (merge {:type :solon/parse-error
                                                :path path}
                                               err))
                        acc))
                    {}
                    (or ast-by-path {}))
        all-errors (reduce
                    (fn [acc finding]
                      (let [path (selector/normalize-path (or (:path finding) (:filename finding) ""))]
                        (if (and (syntax-finding? finding)
                                 (not (str/blank? path))
                                 (not (contains? acc path)))
                          (assoc acc path
                                 (cond-> {:type :solon/parse-error
                                          :path path
                                          :message (or (:message finding) "Clojure syntax error")}
                                   (integer? (:row finding))
                                   (assoc :location {:line (:row finding)
                                                     :col (or (:col finding) 1)})))
                          acc)))
                    ast-errors
                    (or kondo-findings []))]
    (->> (vals all-errors)
         (sort-by (fn [e] [(:path e)
                           (get-in e [:location :line] 0)
                           (get-in e [:location :col] 0)]))
         vec)))

(defn- lookup-ast-entry
  [entries-map line col name-str]
  (or (get entries-map [line col])
      (when (and name-str (integer? line))
        (some (fn [[_ v]]
                (when (and (= name-str (:name v))
                           (= line (get-in v [:location :line])))
                  v))
              entries-map))))

(defn normalize-clojure-analysis
  "Normalize raw clj-kondo :analysis, edamame AST metadata (:ast-by-path), and
   :kondo-findings into the canonical :clojure fact map:
   {:namespaces [...] :requires [...] :definitions [...] :var-usages [...] :errors [...]}.

   Deduplicates .cljc dual-dialect (:clj/:cljs) entries at the same location into
   one record with :langs #{:clj :cljs}, excludes broken files into :errors, and
   sorts all collections deterministically."
  [{:keys [files analysis ast-by-path kondo-findings]}]
  (let [content-by-path (into {}
                              (map (fn [f] [(selector/normalize-path (:path f)) (:content f)]))
                              files)
        errors (collect-parse-errors ast-by-path kondo-findings)
        error-paths (set (map :path errors))

        ;; 1. Namespaces
        namespaces
        (->> (:namespace-definitions analysis)
             (reduce
              (fn [acc nd]
                (let [path (selector/normalize-path (or (:path nd) (:filename nd) ""))]
                  (if (or (str/blank? path) (contains? error-paths path))
                    acc
                    (let [ns-str (sym->str (:name nd))
                          lang (or (:lang nd) (default-lang-for-path path))
                          k-loc (location-from-kondo nd)
                          ast-ns (lookup-ast-entry (get-in ast-by-path [path :namespaces])
                                                   (:line k-loc) (:col k-loc) ns-str)
                          loc (merge-location k-loc (:location ast-ns))
                          dedup-key [path ns-str (:line loc) (:col loc)]
                          doc (or (:doc nd) (:doc ast-ns))
                          doc-loc (:doc-location ast-ns)]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (cond-> (update existing :langs conj lang)
                                    (and (nil? (:doc existing)) (some? doc))
                                    (assoc :doc doc)
                                    (and (nil? (:doc-location existing)) (some? doc-loc))
                                    (assoc :doc-location doc-loc)
                                    (nil? (get-in existing [:location :end-line]))
                                    (assoc :location (merge-location (:location existing) loc)))
                                  {:path path
                                   :ns ns-str
                                   :doc doc
                                   :langs #{lang}
                                   :location loc
                                   :doc-location doc-loc})))))))
              {})
             vals
             (sort-by (fn [n] [(:path n)
                               (get-in n [:location :line] 0)
                               (get-in n [:location :col] 0)
                               (:ns n)]))
             vec)

        ;; 2. Requires (namespace usages)
        requires
        (->> (:namespace-usages analysis)
             (reduce
              (fn [acc nu]
                (let [path (selector/normalize-path (or (:path nu) (:filename nu) ""))]
                  (if (or (str/blank? path) (contains? error-paths path))
                    acc
                    (let [from-str (sym->str (:from nu))
                          to-str (sym->str (:to nu))
                          alias-str (sym->str (:alias nu))
                          lang (or (:lang nu) (default-lang-for-path path))
                          loc (location-from-kondo nu)
                          dedup-key [path from-str to-str alias-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (update existing :langs conj lang)
                                  (cond-> {:path path
                                           :from from-str
                                           :to to-str
                                           :langs #{lang}
                                           :location loc}
                                    alias-str (assoc :alias alias-str)))))))))
              {})
             vals
             (sort-by (fn [r] [(:path r)
                               (get-in r [:location :line] 0)
                               (get-in r [:location :col] 0)
                               (or (:from r) "")
                               (or (:to r) "")
                               (or (:alias r) "")]))
             vec)

        ;; 3. Definitions (var definitions)
        definitions
        (->> (:var-definitions analysis)
             (reduce
              (fn [acc vd]
                (let [path (selector/normalize-path (or (:path vd) (:filename vd) ""))]
                  (if (or (str/blank? path) (contains? error-paths path))
                    acc
                    (let [ns-str (sym->str (:ns vd))
                          name-str (sym->str (:name vd))
                          symbol-str (if ns-str (str ns-str "/" name-str) name-str)
                          lang (or (:lang vd) (default-lang-for-path path))
                          k-loc (location-from-kondo vd)
                          ast-def (lookup-ast-entry (get-in ast-by-path [path :definitions])
                                                    (:line k-loc) (:col k-loc) name-str)
                          loc (merge-location k-loc (:location ast-def))
                          {:keys [kind callable? private? defined-by lint-as]}
                          (classify-definition vd ast-def)
                          arglists (or (when (seq (:arglist-strs vd)) (vec (:arglist-strs vd)))
                                       (when (seq (:arglists ast-def)) (vec (:arglists ast-def))))
                          doc (or (:doc vd) (:doc ast-def))
                          doc-loc (:doc-location ast-def)
                          source (or (slice-source (get content-by-path path) loc)
                                     "")
                          dedup-key [path ns-str name-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (cond-> (update existing :langs conj lang)
                                    (and (not (:callable? existing)) callable?)
                                    (assoc :callable? true :kind kind)
                                    (and (empty? (:arglists existing)) (seq arglists))
                                    (assoc :arglists arglists)
                                    (and (nil? (:doc existing)) (some? doc))
                                    (assoc :doc doc)
                                    (and (nil? (:doc-location existing)) (some? doc-loc))
                                    (assoc :doc-location doc-loc))
                                  (cond-> {:path path
                                           :ns ns-str
                                           :name name-str
                                           :symbol symbol-str
                                           :kind kind
                                           :defined-by defined-by
                                           :lint-as lint-as
                                           :private? private?
                                           :callable? callable?
                                           :doc doc
                                           :source source
                                           :langs #{lang}
                                           :location loc
                                           :doc-location doc-loc}
                                    (seq arglists) (assoc :arglists arglists)))))))))
              {})
             vals
             (sort-by (fn [d] [(:path d)
                               (get-in d [:location :line] 0)
                               (get-in d [:location :col] 0)
                               (:symbol d)]))
             vec)

        ;; 4. Var usages (call / reference graph)
        var-usages
        (->> (:var-usages analysis)
             (reduce
              (fn [acc vu]
                (let [path (selector/normalize-path (or (:path vu) (:filename vu) ""))]
                  (if (or (str/blank? path) (contains? error-paths path))
                    acc
                    (let [from-ns (sym->str (:from vu))
                          from-var (sym->str (:from-var vu))
                          to-ns (sym->str (:to vu))
                          to-var (sym->str (:name vu))
                          alias-str (sym->str (:alias vu))
                          lang (or (:lang vu) (default-lang-for-path path))
                          loc (location-from-kondo vu)
                          dedup-key [path from-ns from-var to-ns to-var alias-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (update existing :langs conj lang)
                                  (cond-> {:path path
                                           :from-ns from-ns
                                           :to-ns to-ns
                                           :to-var to-var
                                           :langs #{lang}
                                           :location loc}
                                    from-var (assoc :from-var from-var)
                                    alias-str (assoc :alias alias-str)))))))))
              {})
             vals
             (sort-by (fn [u] [(:path u)
                               (get-in u [:location :line] 0)
                               (get-in u [:location :col] 0)
                               (or (:from-ns u) "")
                               (or (:from-var u) "")
                               (or (:to-ns u) "")
                               (or (:to-var u) "")]))
             vec)]
    {:namespaces namespaces
     :requires requires
     :definitions definitions
     :var-usages var-usages
     :errors errors}))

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
        ns-str (or (:ns d)
                   (when-let [s (:symbol d)]
                     (when-let [idx (str/index-of s "/")]
                       (subs s 0 idx))))
        name-str (or (:name d)
                     (when-let [s (:symbol d)]
                       (if-let [idx (str/index-of s "/")]
                         (subs s (inc idx))
                         s)))]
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
                 (let [qualified (str (:to-ns u) "/" (:to-var u))]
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
                    (str (:ns d) "/" (:name d)))
                  (:name d))]
      (boolean
       (some #(selector/symbol-matches-name-pattern? sym %) name-patterns)))))

(defn- resolve-single-rule-targets
  [rule {:keys [files-by-path all-paths defs-by-path ns-by-path
                usages-by-def errors-by-path changed-by-path
                resolved-contexts include-doc-location?]}]
  (let [scope (:scope rule)
        rule-id (:id rule)
        call-patterns (:calls rule)
        name-patterns (:names rule)
        fn-filtered? (or (seq call-patterns) (seq name-patterns))
        matched-paths (selector/select-files (:files rule) all-paths)
        rule-context (when (and (some? resolved-contexts) (seq matched-paths))
                       (config/resolve-rule-context rule resolved-contexts))]
    (case scope
      :file
      (for [matched-path matched-paths
            :let [file-fact (get files-by-path matched-path)]]
        (cond-> {:unit-id [rule-id matched-path]
                 :rule rule
                 :target {:path matched-path
                          :scope :file}
                 :content (:content file-fact)}
          (some? rule-context) (assoc :context rule-context)))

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
               (cond-> {:unit-id uid
                        :rule rule
                        :target (cond-> {:path matched-path
                                         :scope scope
                                         :symbol (:symbol d)
                                         :kind (:kind d)
                                         :location (:location d)}
                                  (seq (:arglists d)) (assoc :arglists (:arglists d)))
                        :content (:source d)}
                 (some? rule-context) (assoc :context rule-context))))))
       (filter clojure-file? matched-paths))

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
                 (assoc :doc-location (:doc-location item))
                 (some? rule-context) (assoc :context rule-context))))))
       (filter clojure-file? matched-paths))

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
   :docstring scopes against normalized FACTS ({:files :clojure :changed-lines}).
   Used by scoped deterministic checks such as :forbid-patterns."
  [rule {:keys [files clojure changed-lines]}]
  (let [files-by-path (into {} (map (fn [f] [(selector/normalize-path (:path f)) f]) files))
        idx {:files-by-path files-by-path
             :all-paths (vec (sort (keys files-by-path)))
             :defs-by-path (group-by :path (:definitions clojure))
             :ns-by-path (group-by :path (:namespaces clojure))
             :usages-by-def (index-var-usages-by-def (:var-usages clojure))
             :errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors clojure))
             :changed-by-path (when (map? changed-lines)
                                (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
             :resolved-contexts nil
             :include-doc-location? true}]
    (vec (resolve-single-rule-targets rule idx))))

(defn resolve-rule-units
  "Expand configured semantic RULES against normalized FACTS
   ({:files :contexts :clojure :changed-lines}) into an ordered vector of
   evaluation units {:unit-id :rule :target :content :context} (or fail-closed
   {:extraction-error ...} units when a matched Clojure file failed to parse).
   When a rule specifies :names and/or :calls, symbol scopes (:public-fn, :fn,
   :docstring) are filtered to matching definitions.
   When :changed-lines is present (Git hunk diff mode), symbol scopes
   (:public-fn, :fn, :docstring) are filtered to definitions overlapping a
   changed hunk."
  [rules {:keys [files contexts clojure changed-lines]}]
  (let [files-by-path (into {} (map (fn [f] [(selector/normalize-path (:path f)) f]) files))
        idx {:files-by-path files-by-path
             :all-paths (vec (sort (keys files-by-path)))
             :defs-by-path (group-by :path (:definitions clojure))
             :ns-by-path (group-by :path (:namespaces clojure))
             :usages-by-def (index-var-usages-by-def (:var-usages clojure))
             :errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors clojure))
             :changed-by-path (when (map? changed-lines)
                                (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
             :resolved-contexts (or contexts {})
             :include-doc-location? false}
        semantic-rules (filter semantic-rule? rules)]
    (vec (mapcat #(resolve-single-rule-targets % idx) semantic-rules))))
