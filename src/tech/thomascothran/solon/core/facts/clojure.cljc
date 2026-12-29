(ns tech.thomascothran.solon.core.facts.clojure
  "Pure, portable normalization of raw clj-kondo analysis + edamame AST metadata
   into Solon's canonical code fact map."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.facts.common :as common]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

(def ^:private defn-defs
  #{"clojure.core/defn" "cljs.core/defn"})

(def ^:private defn-private-defs
  #{"clojure.core/defn-" "cljs.core/defn-"})

(def ^:private defmacro-defs
  #{"clojure.core/defmacro" "cljs.core/defmacro"})

(def ^:private defmulti-defs
  #{"clojure.core/defmulti" "cljs.core/defmulti"})

(defn- default-clojure-dialect
  [path]
  (or (lang/default-dialect-for-path path) :clj))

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

(defn- by-location
  [k]
  (juxt :path #(get-in % [k :line] 0) #(get-in % [k :col] 0)))

(defn- collect-local-usages
  "Each use of a local, with where the local is bound."
  [analysis error-paths]
  (let [path-of #(selector/normalize-path (or (:path %) (:filename %) ""))
        locals (into {} (map (juxt (juxt path-of :id) identity)) (:locals analysis))]
    (->> (:local-usages analysis)
         (keep (fn [usage]
                 (let [path (path-of usage)
                       local (get locals [path (:id usage)])]
                   ;; The argument of a #() form has no binding to point to.
                   (when (and local (not (contains? error-paths path)))
                     {:path path
                      :name (sym->str (:name local))
                      ;; A local that is called has the position of the call.
                      :location (location-from-kondo
                                 {:row (:name-row usage) :col (:name-col usage)
                                  :end-row (:name-end-row usage) :end-col (:name-end-col usage)})
                      :bound-at (location-from-kondo local)}))))
         distinct
         (sort-by (by-location :location))
         vec)))

(defn- collect-calls
  "Each call of a var, with its arguments as they are written there. When a
   macro such as -> supplies some of them, or makes the call, which is which is
   unknown, so none has a :location or :items."
  [analysis ast-by-path error-paths]
  (->> (:var-usages analysis)
       (keep (fn [{:keys [arity] :as vu}]
               (let [path (selector/normalize-path (or (:path vu) (:filename vu) ""))
                     args (get-in ast-by-path [path :call-args [(:name-row vu) (:name-col vu)]])]
                 (when (and arity (not (contains? error-paths path)))
                   (cond-> {:path path
                            :to (str (sym->str (:to vu)) "/" (sym->str (:name vu)))
                            :location (location-from-kondo vu)
                            :args (if (= arity (count args))
                                    args
                                    (vec (repeat arity {})))}
                     (:from-var vu)
                     (assoc :from (str (sym->str (:from vu)) "/" (sym->str (:from-var vu)))))))))
       distinct
       (sort-by (by-location :location))
       vec))

(defn- collect-references
  "Each mention of a var other than to call it, such as (apply f args) or to
   :refer it."
  [analysis error-paths]
  (->> (:var-usages analysis)
       (remove #(or (:arity %) (:refer %)))
       (keep (fn [vu]
               (let [path (selector/normalize-path (or (:path vu) (:filename vu) ""))]
                 (when-not (contains? error-paths path)
                   (cond-> {:path path
                            :to (str (sym->str (:to vu)) "/" (sym->str (:name vu)))
                            :location (location-from-kondo vu)}
                     (:from-var vu)
                     (assoc :from (str (sym->str (:from vu)) "/" (sym->str (:from-var vu)))))))))
       distinct
       (sort-by (by-location :location))
       vec))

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
   :kondo-findings into the canonical code fact map:
   {:namespaces [...] :requires [...] :definitions [...] :var-usages [...] :errors [...]}.

   When :analysis has :locals, the map also has
   :local-usages [{:path :name :location :bound-at}] and
   :calls [{:path :to :from :location :args [{:location :items}]}], where :items
   are the locations of the items of an argument written as a vector literal, and
   :references [{:path :to :from :location}], the mentions that are not calls.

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
                          dialect (or (:lang nd) (default-clojure-dialect path))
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
                                  (cond-> (update existing :langs conj dialect)
                                    (and (nil? (:doc existing)) (some? doc))
                                    (assoc :doc doc)
                                    (and (nil? (:doc-location existing)) (some? doc-loc))
                                    (assoc :doc-location doc-loc)
                                    (nil? (get-in existing [:location :end-line]))
                                    (assoc :location (merge-location (:location existing) loc)))
                                  {:path path
                                   :ns ns-str
                                   :doc doc
                                   :langs #{dialect}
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
                          dialect (or (:lang nu) (default-clojure-dialect path))
                          loc (location-from-kondo nu)
                          dedup-key [path from-str to-str alias-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (update existing :langs conj dialect)
                                  (cond-> {:path path
                                           :from from-str
                                           :to to-str
                                           :langs #{dialect}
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
                          symbol-str (if ns-str
                                       (lang/qualified-symbol ns-str name-str :clojure)
                                       name-str)
                          dialect (or (:lang vd) (default-clojure-dialect path))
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
                          source (or (common/slice-source (get content-by-path path) loc)
                                     "")
                          dedup-key [path ns-str name-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (cond-> (update existing :langs conj dialect)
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
                                           :langs #{dialect}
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
                          dialect (or (:lang vu) (default-clojure-dialect path))
                          loc (location-from-kondo vu)
                          dedup-key [path from-ns from-var to-ns to-var alias-str (:line loc) (:col loc)]]
                      (update acc dedup-key
                              (fn [existing]
                                (if existing
                                  (update existing :langs conj dialect)
                                  (cond-> {:path path
                                           :from-ns from-ns
                                           :to-ns to-ns
                                           :to-var to-var
                                           :langs #{dialect}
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
    (cond-> {:namespaces namespaces
             :requires requires
             :definitions definitions
             :var-usages var-usages
             :errors errors}
      (:locals analysis)
      (assoc :local-usages (collect-local-usages analysis error-paths)
             :calls (collect-calls analysis ast-by-path error-paths)
             :references (collect-references analysis error-paths)))))
