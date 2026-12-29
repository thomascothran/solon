(ns tech.thomascothran.solon.extractor.clojure
  "Host-side Clojure/ClojureScript/Babashka fact extractor powered by clj-kondo
   (namespaces, requires, var definitions, call/var-usage graph, lint-as macros)
   and edamame (exact AST inspection, docstring literal locations, and
   (def f (fn ...)) callable detection).

   Runner strategy:
     1. Uses injected :kondo-runner when supplied (tests / custom harnesses).
     2. Uses in-process clj-kondo.core/run! when already on the JVM classpath.
     3. Falls back to shelling out to the clj-kondo CLI binary against a
        cleaned-up temp directory mirroring repo-relative paths (so working-tree,
        Git-commit blob, and Git-index files work uniformly)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]
            [tech.thomascothran.solon.core.facts.clojure :as facts-clj]
            [tech.thomascothran.solon.core.facts.common :as facts-common]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector])
  (:import [java.io IOException]))

(def analysis-config
  {:analysis {:arglists true
              :var-definitions {:meta true}
              :var-usages true
              :namespace-usages true}
   :output {:format :edn}})

(def ^:private locals-analysis-config
  (assoc-in analysis-config [:analysis :locals] true))

(defn- str-node?
  [x]
  (and (map? x)
       (contains? x ::str)
       (contains? x ::loc)))

(defn- loc->location
  [loc]
  (when (and (map? loc) (integer? (:row loc)) (integer? (:col loc)))
    (cond-> {:line (:row loc)
             :col (:col loc)}
      (integer? (:end-row loc)) (assoc :end-line (:end-row loc))
      (integer? (:end-col loc)) (assoc :end-col (:end-col loc)))))

(defn- doc-from-str-node
  [node]
  (when (str-node? node)
    {:doc (::str node)
     :doc-location (loc->location (::loc node))}))

(defn- doc-from-map
  [m]
  (when (and (map? m) (not (str-node? m)))
    (doc-from-str-node (:doc m))))

(defn- unwrap-nodes
  "Replace internal {::str ...} nodes with plain strings (used only as a
   fallback when formatting synthetic fn* arglists)."
  [x]
  (cond
    (str-node? x) (::str x)
    (vector? x)   (mapv unwrap-nodes x)
    (map? x)      (into {} (map (fn [[k v]] [(unwrap-nodes k) (unwrap-nodes v)])) x)
    (set? x)      (into #{} (map unwrap-nodes) x)
    (seq? x)      (doall (map unwrap-nodes x))
    :else         x))

(defn- fn-form?
  [form]
  (and (seq? form)
       (symbol? (first form))
       (contains? #{"fn" "fn*"} (name (first form)))))

(defn- slice-or-pr
  [content form]
  (or (when-let [loc (loc->location (::loc (meta form)))]
        (facts-common/slice-source content loc))
      (pr-str (unwrap-nodes form))))

(defn- fn-arglists
  [form content]
  (when (fn-form? form)
    (let [tail (rest form)
          tail (if (symbol? (first tail)) (rest tail) tail)
          nxt (first tail)]
      (cond
        (vector? nxt)
        [(slice-or-pr content nxt)]

        (seq? nxt)
        (->> tail
             (take-while seq?)
             (keep (fn [arity-form]
                     (when (vector? (first arity-form))
                       (slice-or-pr content (first arity-form)))))
             vec)

        :else nil))))

(defn- unwrap-top-level-forms
  "Expand reader conditionals (#?(...) / #?@(...)) and top-level (do ...) forms
   without descending into (comment ...)."
  [forms]
  (mapcat
   (fn [form]
     (cond
       (reader-conditional? form)
       (let [pairs (partition 2 (:form form))
             branches (map second pairs)]
         (if (:splicing? form)
           (mapcat #(if (sequential? %) (unwrap-top-level-forms %) [%]) branches)
           (unwrap-top-level-forms branches)))

       (and (seq? form)
            (symbol? (first form))
            (= "do" (name (first form))))
       (unwrap-top-level-forms (rest form))

       :else
       [form]))
   forms))

(defn- inspect-ns-form
  [form]
  (let [ns-sym (second form)
        more (drop 2 form)
        form-loc (loc->location (::loc (meta form)))
        first-more (first more)
        second-more (second more)
        doc-info (or (doc-from-str-node first-more)
                     (doc-from-map first-more)
                     (when (str-node? first-more)
                       (doc-from-map second-more))
                     (doc-from-map (meta ns-sym)))]
    (when (and (symbol? ns-sym) form-loc)
      [[(:line form-loc) (:col form-loc)]
       (cond-> {:name (str ns-sym)
                :location form-loc}
         (:doc doc-info) (assoc :doc (:doc doc-info))
         (:doc-location doc-info) (assoc :doc-location (:doc-location doc-info)))])))

(defn- inspect-def-form
  [form content]
  (let [head (first form)
        head-name (name head)
        sym (second form)
        more (drop 2 form)
        form-loc (loc->location (::loc (meta form)))
        sym-meta (meta sym)]
    (when (and (symbol? sym) form-loc)
      (if (= "def" head-name)
        (let [has-inline-doc? (and (>= (count more) 2)
                                   (str-node? (first more)))
              doc-info (or (when has-inline-doc?
                             (doc-from-str-node (first more)))
                           (doc-from-map sym-meta))
              init-expr (if has-inline-doc? (second more) (first more))
              is-fn? (fn-form? init-expr)
              arglists (when is-fn? (fn-arglists init-expr content))]
          [[(:line form-loc) (:col form-loc)]
           (cond-> {:name (name sym)
                    :location form-loc
                    :private? (boolean (:private sym-meta))
                    :fn-def? is-fn?}
             (:doc doc-info) (assoc :doc (:doc doc-info))
             (:doc-location doc-info) (assoc :doc-location (:doc-location doc-info))
             (seq arglists) (assoc :arglists arglists))])
        (let [first-more (first more)
              second-more (second more)
              has-inline-doc? (and (>= (count more) 2)
                                   (str-node? first-more))
              has-attr-map? (and (>= (count more) 2)
                                 (map? first-more)
                                 (not (str-node? first-more)))
              has-post-doc-attr? (and has-inline-doc?
                                      (>= (count more) 3)
                                      (map? second-more)
                                      (not (str-node? second-more)))
              doc-info (or (when has-inline-doc?
                             (doc-from-str-node first-more))
                           (when has-attr-map?
                             (doc-from-map first-more))
                           (when has-post-doc-attr?
                             (doc-from-map second-more))
                           (doc-from-map sym-meta))]
          [[(:line form-loc) (:col form-loc)]
           (cond-> {:name (name sym)
                    :location form-loc
                    :private? (boolean (or (:private sym-meta)
                                           (when has-attr-map? (:private first-more))
                                           (when has-post-doc-attr? (:private second-more))))
                    :fn-def? false}
             (:doc doc-info) (assoc :doc (:doc doc-info))
             (:doc-location doc-info) (assoc :doc-location (:doc-location doc-info)))])))))

(defn- child-forms
  [form]
  (cond
    (reader-conditional? form) (take-nth 2 (rest (:form form)))
    (str-node? form) nil
    (map? form) (mapcat identity form)
    (coll? form) (seq form)))

(defn- item-locations
  "Where each item of a vector literal is, with reader conditionals replaced by
   what they select."
  [items]
  (mapcat (fn [item]
            (if (reader-conditional? item)
              (let [branches (child-forms item)]
                (item-locations (if (:splicing? item)
                                  (mapcat #(if (sequential? %) % [%]) branches)
                                  branches)))
              (when-let [location (loc->location (::loc (meta item)))]
                [location])))
          items))

(defn- inspect-arg
  "Where an argument is, and, when it is written as a vector literal, where the
   vector's :items are. A reader conditional is one when every branch is."
  [arg]
  (let [branches (if (reader-conditional? arg) (child-forms arg) [arg])
        location (loc->location (::loc (meta arg)))]
    (cond-> {}
      location (assoc :location location)
      (every? vector? branches) (assoc :items (vec (mapcat item-locations branches))))))

(defn- inspect-call-args
  "The arguments of each call, in order: {[line col] [{:location :items} ...]},
   by where the name of what is called starts."
  [forms]
  (into {}
        (keep (fn [form]
                (when (and (seq? form) (symbol? (first form)))
                  (when-let [{:keys [line col]} (loc->location (::loc (meta (first form))))]
                    [[line col] (mapv inspect-arg (rest form))]))))
        (mapcat #(tree-seq (constantly true) child-forms %) forms)))

(defn inspect-file-forms
  "Parse a Clojure source string using edamame and extract top-level namespace
   and definition AST metadata (exact docstring literal locations, (def f (fn ...))
   detection, and metadata). Returns {:namespaces {[line col] ...}
   :definitions {[line col] ...} :call-args {[line col] ...}} or {:error {:type :solon/parse-error ...}}."
  [path content]
  (let [norm-path (selector/normalize-path path)]
    (try
      (let [parsed (edamame/parse-string-all
                    (or content "")
                    {:all true
                     :read-cond :preserve
                     :features #{:clj :cljs :bb}
                     :auto-resolve (fn [ns-alias]
                                     (if (= :current ns-alias)
                                       'user
                                       (symbol (str ns-alias))))
                     :readers (fn [_tag] identity)
                     :postprocess (fn [{:keys [obj loc]}]
                                    (cond
                                      (string? obj)
                                      {::str obj ::loc loc}

                                      (instance? clojure.lang.IObj obj)
                                      (with-meta obj (merge (meta obj) {::loc loc}))

                                      :else obj))})
            top-forms (unwrap-top-level-forms parsed)]
        (reduce
         (fn [acc form]
           (if (and (seq? form) (symbol? (first form)))
             (let [head-name (name (first form))]
               (cond
                 (= "ns" head-name)
                 (if-let [[k v] (inspect-ns-form form)]
                   (assoc-in acc [:namespaces k] v)
                   acc)

                 (= "comment" head-name)
                 acc

                 :else
                 (if-let [[k v] (inspect-def-form form content)]
                   (assoc-in acc [:definitions k] v)
                   acc)))
             acc))
         {:namespaces {} :definitions {} :call-args (inspect-call-args parsed)}
         top-forms))
      (catch Exception e
        (let [data (ex-data e)
              line (or (:line data) (:row data))
              col (:col data)]
          {:error (cond-> {:type :solon/parse-error
                           :path norm-path
                           :message (or (ex-message e) "Clojure parse error")}
                    (integer? line)
                    (assoc :location {:line line
                                      :col (or col 1)}))})))))

(defn- resolve-in-process-kondo
  []
  (try
    (requiring-resolve 'clj-kondo.core/run!)
    (catch Throwable _ nil)))

(defn- run-kondo-subprocess!
  [{:keys [lint config config-dir kondo-bin]}]
  (let [bin (or kondo-bin "clj-kondo")
        cmd (cond-> [bin "--lint"]
              true (into lint)
              config-dir (into ["--config-dir" config-dir])
              true (into ["--config" (pr-str config)]))
        pb (ProcessBuilder. ^java.util.List cmd)]
    (try
      (let [proc (.start pb)
            out-fut (future (slurp (.getInputStream proc) :encoding "UTF-8"))
            err-fut (future (slurp (.getErrorStream proc) :encoding "UTF-8"))
            exit (.waitFor proc)
            stdout @out-fut
            stderr @err-fut]
        (if-not (contains? #{0 2 3} exit)
          (throw (ex-info (str "clj-kondo exited with code " exit
                               (when-not (str/blank? stderr)
                                 (str ": " (str/trim stderr))))
                          {:type :solon/extractor-error
                           :extractor :clojure
                           :exit-code exit
                           :stderr stderr}))
          (try
            (let [parsed (edn/read-string stdout)]
              (when-not (map? parsed)
                (throw (ex-info "clj-kondo returned unexpected non-map EDN output"
                                {:type :solon/extractor-error
                                 :extractor :clojure
                                 :stdout stdout})))
              parsed)
            (catch clojure.lang.ExceptionInfo e
              (throw e))
            (catch Exception e
              (throw (ex-info (str "Failed to parse clj-kondo EDN output: " (ex-message e))
                              {:type :solon/extractor-error
                               :extractor :clojure
                               :stderr stderr}
                              e))))))
      (catch IOException e
        (throw (ex-info (str "clj-kondo binary not found (" bin
                             "). Install clj-kondo on PATH or add clj-kondo to the classpath to evaluate Clojure symbol scopes.")
                        {:type :solon/extractor-error
                         :extractor :clojure
                         :binary bin}
                        e))))))

(defn- relativize-filename
  [tmp-prefixes filename]
  (when (string? filename)
    (let [norm-fn (selector/normalize-path filename)
          matched-prefix (some (fn [p]
                                 (when (str/starts-with? norm-fn p) p))
                               tmp-prefixes)]
      (if matched-prefix
        (selector/normalize-path (subs norm-fn (count matched-prefix)))
        norm-fn))))

(defn- normalize-kondo-paths
  [tmp-prefixes kondo-res]
  (let [fix-entry (fn [m]
                    (if-let [f (:filename m)]
                      (assoc m :path (relativize-filename tmp-prefixes f))
                      m))
        analysis (:analysis kondo-res)]
    {:analysis (cond-> {:namespace-definitions (mapv fix-entry (:namespace-definitions analysis))
                        :namespace-usages      (mapv fix-entry (:namespace-usages analysis))
                        :var-definitions       (mapv fix-entry (:var-definitions analysis))
                        :var-usages            (mapv fix-entry (:var-usages analysis))}
                 (:locals analysis)
                 (assoc :locals       (mapv fix-entry (:locals analysis))
                        :local-usages (mapv fix-entry (:local-usages analysis))))
     :findings (mapv fix-entry (:findings kondo-res))}))

(defn run-clj-kondo
  "Run clj-kondo analysis over an in-memory sequence of {:path :content} files.
   Writes files into a temporary directory mirroring repo-relative paths so
   working-tree, Git commit blob, and Git staged files behave identically.

   Options:
   - :files        sequence of {:path :content}
   - :root         optional project root (honors <root>/.clj-kondo if present)
   - :kondo-runner optional custom fn (fn [{:keys [lint config config-dir]}] -> kondo-map)
   - :kondo-bin    optional clj-kondo executable name/path (default \"clj-kondo\")
   - :locals?      whether to analyze locals too"
  [{:keys [files root kondo-runner kondo-bin locals?]}]
  (if (empty? files)
    {:analysis {:namespace-definitions []
                :namespace-usages []
                :var-definitions []
                :var-usages []}
     :findings []}
    (let [tmp-dir (fs/create-temp-dir {:prefix "solon-kondo-"})]
      (try
        (doseq [{:keys [path content]} files]
          (let [rel (selector/normalize-path path)
                dest (fs/path tmp-dir rel)]
            (when-let [parent (fs/parent dest)]
              (fs/create-dirs parent))
            (spit (str dest) (or content ""))))
        (let [config-dir (when (and root (fs/directory? (fs/path root ".clj-kondo")))
                           (str (fs/path root ".clj-kondo")))
              tmp-str (str tmp-dir)
              tmp-real (try (str (fs/real-path tmp-dir)) (catch Exception _ tmp-str))
              tmp-prefixes (->> [tmp-real tmp-str]
                                distinct
                                (map #(let [s (selector/normalize-path %)]
                                        (if (str/ends-with? s "/") s (str s "/"))))
                                vec)
              run-opts (cond-> {:lint [tmp-str]
                                :config (if locals? locals-analysis-config analysis-config)}
                         config-dir (assoc :config-dir config-dir))
              raw-res (cond
                        kondo-runner
                        (kondo-runner run-opts)

                        :else
                        (if-let [in-proc (resolve-in-process-kondo)]
                          (in-proc run-opts)
                          (run-kondo-subprocess! (assoc run-opts :kondo-bin kondo-bin))))]
          (normalize-kondo-paths tmp-prefixes raw-res))
        (finally
          (try
            (fs/delete-tree tmp-dir)
            (catch Exception _ nil)))))))

(defn extract-clojure-facts
  "Extract normalized :clojure facts from a sequence of file maps {:path :content}.
   Non-Clojure files are ignored. Returns the canonical code fact map produced by
   core.facts.clojure/normalize-clojure-analysis."
  [{:keys [files root kondo-runner kondo-bin locals?]}]
  (let [clj-files (->> files
                       (map #(update % :path selector/normalize-path))
                       (filter #(lang/lang-file? :clojure (:path %)))
                       vec)]
    (if (empty? clj-files)
      (facts-common/empty-code-facts)
      (let [ast-by-path (into {}
                              (map (fn [{:keys [path content]}]
                                     [path (inspect-file-forms path content)]))
                              clj-files)
            {:keys [analysis findings]}
            (run-clj-kondo {:files clj-files
                            :root root
                            :kondo-runner kondo-runner
                            :kondo-bin kondo-bin
                            :locals? locals?})]
        (facts-clj/normalize-clojure-analysis
         {:files clj-files
          :analysis analysis
          :ast-by-path ast-by-path
          :kondo-findings findings})))))
