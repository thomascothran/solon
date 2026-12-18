(ns tech.thomascothran.solon.core.facts.java
  "Pure, portable normalization of raw Java extractor output
   (from resources/solon/JavaExtractor.java via jdk.compiler JavacTask)
   into Solon's canonical code fact map."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.facts.common :as common]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

(defn- normalize-java-location
  [loc]
  (when (and (map? loc) (integer? (:line loc)) (integer? (:col loc)))
    (cond-> {:line (:line loc)
             :col (:col loc)}
      (integer? (:end-line loc)) (assoc :end-line (:end-line loc))
      (integer? (:end-col loc))  (assoc :end-col (:end-col loc)))))

(defn- normalize-java-lang
  [dialect path]
  (let [k (cond
            (keyword? dialect) dialect
            (and (string? dialect) (not (str/blank? dialect))) (keyword (str/lower-case dialect))
            :else nil)]
    (or k (lang/default-dialect-for-path path) :java)))

(defn normalize-java-analysis
  "Normalize raw Java extractor output into the canonical code fact map:
   {:namespaces [...] :requires [...] :definitions [...] :var-usages [...] :errors [...]}.

   Excludes files with parse errors from normalized facts into :errors,
   re-slices definition :source from raw file content when location bounds are
   present, and sorts all collections deterministically."
  [{:keys [files analysis]}]
  (let [content-by-path (into {}
                              (map (fn [f] [(selector/normalize-path (:path f)) (:content f)]))
                              files)
        errors (->> (:errors analysis)
                    (reduce
                     (fn [acc err]
                       (let [path (selector/normalize-path (or (:path err) ""))
                             loc (normalize-java-location (:location err))]
                         (if (or (str/blank? path) (contains? acc path))
                           acc
                           (assoc acc path
                                  (cond-> {:type :solon/parse-error
                                           :path path
                                           :message (or (:message err) "Java syntax error")}
                                    loc (assoc :location loc))))))
                     {})
                    vals
                    (sort-by (fn [e] [(:path e)
                                      (get-in e [:location :line] 0)
                                      (get-in e [:location :col] 0)]))
                    vec)
        error-paths (set (map :path errors))

        namespaces
        (->> (:namespaces analysis)
             (keep (fn [nd]
                     (let [path (selector/normalize-path (or (:path nd) ""))]
                       (when (and (not (str/blank? path))
                                  (not (contains? error-paths path)))
                         (let [ns-str (or (:ns nd) path)
                               dialect (normalize-java-lang (:lang nd) path)
                               loc (normalize-java-location (:location nd))
                               doc-loc (normalize-java-location (:doc-location nd))]
                           {:path path
                            :ns ns-str
                            :doc (:doc nd)
                            :langs #{dialect}
                            :location loc
                            :doc-location doc-loc})))))
             (sort-by (fn [n] [(:path n)
                               (get-in n [:location :line] 0)
                               (get-in n [:location :col] 0)
                               (:ns n)]))
             vec)

        requires
        (->> (:requires analysis)
             (keep (fn [rq]
                     (let [path (selector/normalize-path (or (:path rq) ""))]
                       (when (and (not (str/blank? path))
                                  (not (contains? error-paths path))
                                  (string? (:to rq))
                                  (not (str/blank? (:to rq))))
                         (let [from-str (or (:from rq) path)
                               to-str (:to rq)
                               alias-str (:alias rq)
                               dialect (normalize-java-lang (:lang rq) path)
                               loc (normalize-java-location (:location rq))]
                           (cond-> {:path path
                                    :from from-str
                                    :to to-str
                                    :langs #{dialect}
                                    :location loc}
                             (and (string? alias-str) (not (str/blank? alias-str)))
                             (assoc :alias alias-str)))))))
             (sort-by (fn [r] [(:path r)
                               (get-in r [:location :line] 0)
                               (get-in r [:location :col] 0)
                               (or (:from r) "")
                               (or (:to r) "")
                               (or (:alias r) "")]))
             vec)

        definitions
        (->> (:definitions analysis)
             (keep (fn [d]
                     (let [path (selector/normalize-path (or (:path d) ""))]
                       (when (and (not (str/blank? path))
                                  (not (contains? error-paths path))
                                  (string? (:name d))
                                  (not (str/blank? (:name d))))
                         (let [ns-str (or (:ns d) path)
                               name-str (:name d)
                               symbol-str (or (:symbol d)
                                              (lang/qualified-symbol ns-str name-str :java))
                               dialect (normalize-java-lang (:lang d) path)
                               loc (normalize-java-location (:location d))
                               doc-loc (normalize-java-location (:doc-location d))
                               kind (let [k (:kind d)]
                                      (cond
                                        (keyword? k) k
                                        (string? k)  (keyword k)
                                        :else        :method))
                               arglists (when (seq (:arglists d))
                                          (vec (:arglists d)))
                               source (or (common/slice-source (get content-by-path path) loc)
                                          (:source d)
                                          "")]
                           (cond-> {:path path
                                    :ns ns-str
                                    :name name-str
                                    :symbol symbol-str
                                    :kind kind
                                    :defined-by (:defined-by d)
                                    :lint-as nil
                                    :private? (boolean (:private? d))
                                    :callable? (if (contains? d :callable?)
                                                 (boolean (:callable? d))
                                                 true)
                                    :doc (:doc d)
                                    :source source
                                    :langs #{dialect}
                                    :location loc
                                    :doc-location doc-loc}
                             (seq arglists) (assoc :arglists arglists)))))))
             (sort-by (fn [d] [(:path d)
                               (get-in d [:location :line] 0)
                               (get-in d [:location :col] 0)
                               (:symbol d)]))
             vec)

        var-usages
        (->> (:var-usages analysis)
             (keep (fn [u]
                     (let [path (selector/normalize-path (or (:path u) ""))]
                       (when (and (not (str/blank? path))
                                  (not (contains? error-paths path))
                                  (string? (:to-ns u))
                                  (not (str/blank? (:to-ns u)))
                                  (string? (:to-var u))
                                  (not (str/blank? (:to-var u))))
                         (let [from-ns (or (:from-ns u) path)
                               from-var (:from-var u)
                               alias-str (:alias u)
                               dialect (normalize-java-lang (:lang u) path)
                               loc (normalize-java-location (:location u))]
                           (cond-> {:path path
                                    :from-ns from-ns
                                    :to-ns (:to-ns u)
                                    :to-var (:to-var u)
                                    :langs #{dialect}
                                    :location loc}
                             (and (string? from-var) (not (str/blank? from-var)))
                             (assoc :from-var from-var)
                             (and (string? alias-str) (not (str/blank? alias-str)))
                             (assoc :alias alias-str)))))))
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
