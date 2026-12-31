(ns tech.thomascothran.solon.core.config
  "Parse, validate, and resolve Solon configuration (solon.json or solon.edn)
   including reusable :catalogs and :contexts."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            #?(:clj [tech.thomascothran.pavlov.ai.json :as json])
            [tech.thomascothran.solon.core.config.schema :as schema]))

(def valid-scopes #{:file :public-fn :fn :docstring})
(def valid-calls-scopes #{:fn :public-fn :docstring})
(def valid-symbol-scopes #{:fn :public-fn :docstring})
(def valid-question-types #{:noul :score :choice})
(def valid-compare-ops #{:>= :> :<= :< := :!=})
(def valid-logic-ops #{:and :or :not})
(def valid-severities #{:warn :fail})
(def valid-check-types #{:forbid-requires :module-encapsulation :forbid-var-usages
                         :forbid-closed-over-locals :forbid-patterns})
(def valid-graph-edges #{:require :call})
(def valid-graph-propagate #{:all :fail-only})

(def default-ignore [".git/**"])
(def default-provider {:type :openrouter})

(defn- non-blank-string?
  [x]
  (and (string? x) (not (str/blank? x))))

(defn- non-blank-keyword?
  [x]
  (and (keyword? x) (not (str/blank? (name x)))))

(defn normalize-rel-path
  "Normalize a repo-relative path string to POSIX slashes without leading './'."
  [p]
  (let [s (-> (str p)
              str/trim
              (str/replace "\\" "/"))]
    (loop [cur s]
      (cond
        (str/starts-with? cur "./") (recur (subs cur 2))
        (str/ends-with? cur "/")    (if (> (count cur) 1)
                                      (recur (subs cur 0 (dec (count cur))))
                                      cur)
        :else cur))))

(defn- safe-relative-path?
  "Return true when P is a non-blank relative path that cannot escape project root."
  [p]
  (and (non-blank-string? p)
       (not (str/includes? p "\u0000"))
       (let [s (-> (str/trim p) (str/replace "\\" "/"))]
         (and (not (str/starts-with? s "/"))
              (not (re-find #"^[A-Za-z]:" s))
              (let [norm (normalize-rel-path s)
                    segs (str/split norm #"/")]
                (and (not (str/blank? norm))
                     (not= "." norm)
                     (not-any? #{".."} segs)))))))

(defn- safe-relative-glob?
  "Return true when PATTERN is a non-blank relative glob pattern (with optional '!' negation)."
  [pattern]
  (and (non-blank-string? pattern)
       (not (str/includes? pattern "\u0000"))
       (let [trimmed (str/trim pattern)
             raw (if (str/starts-with? trimmed "!")
                   (subs trimmed 1)
                   trimmed)
             s (str/replace raw "\\" "/")]
         (and (not (str/blank? s))
              (not (str/starts-with? s "/"))
              (not (re-find #"^[A-Za-z]:" s))
              (not-any? #{".."} (str/split s #"/"))))))

(def valid-context-spec-keys #{:file :files :text})

(defn code-context?
  "True when context SPEC is built from the code by a
   tech.thomascothran.solon.context method, rather than read from a document."
  [spec]
  (contains? spec :type))

(defn- validate-context-spec
  [spec path-label]
  (cond
    (not (map? spec))
    {:errors [(str path-label " must be a context spec map ({:file ...}, {:files ...}, {:text ...}, or {:type ...})")]}

    (empty? spec)
    {:errors [(str path-label " cannot be an empty context spec map")]}

    ;; The other keys belong to the method for this :type.
    (code-context? spec)
    (if (non-blank-keyword? (:type spec))
      {:spec spec :errors []}
      {:errors [(str path-label " :type must be a non-blank keyword (got " (pr-str (:type spec)) ")")]})

    :else
    (let [unknown (remove valid-context-spec-keys (keys spec))
          source-ks (filterv #(contains? spec %) [:file :files :text])]
      (cond
        (seq unknown)
        {:errors [(str path-label " has unknown keys: " (pr-str (vec unknown)))]}

        (not= 1 (count source-ks))
        {:errors [(str path-label " must specify exactly one of :file, :files, :text, or :type")]}

        :else
        (let [k (first source-ks)
              v (get spec k)]
          (case k
            :file
            (if (safe-relative-path? v)
              {:spec {:file (normalize-rel-path v)} :errors []}
              {:errors [(str path-label " :file must be a safe repo-relative path string (got " (pr-str v) ")")]})

            :text
            (if (non-blank-string? v)
              {:spec {:text v} :errors []}
              {:errors [(str path-label " :text must be a non-blank string")]})

            :files
            (cond
              (sequential? v)
              (if (and (seq v) (every? safe-relative-glob? v))
                {:spec {:files (mapv str/trim v)} :errors []}
                {:errors [(str path-label " :files vector must be a non-empty sequence of safe relative glob patterns")]})

              (map? v)
              (if (empty? v)
                {:errors [(str path-label " :files map must be non-empty")]}
                (let [errs (reduce-kv
                             (fn [acc fk fv]
                               (cond-> acc
                                 (not (or (non-blank-keyword? fk) (non-blank-string? fk)))
                                 (conj (str path-label " :files map key must be a non-blank keyword or string (got " (pr-str fk) ")"))

                                 (not (safe-relative-path? fv))
                                 (conj (str path-label " :files entry " (pr-str fk) " must be a safe repo-relative path string (got " (pr-str fv) ")"))))
                             []
                             v)]
                  (if (seq errs)
                    {:errors errs}
                    {:spec {:files (into {} (map (fn [[fk fv]] [fk (normalize-rel-path fv)]) v))}
                     :errors []})))

              :else
              {:errors [(str path-label " :files must be a non-empty vector of glob patterns or map of key -> relative path")]})))))))

(defn- resolve-and-validate-contexts
  [raw-contexts]
  (cond
    (nil? raw-contexts)
    {:contexts {} :errors []}

    (not (map? raw-contexts))
    {:contexts {} :errors [":contexts must be a map of context-id -> context spec"]}

    :else
    (reduce-kv
      (fn [{:keys [contexts errors]} ctx-id raw-spec]
        (let [label (str ":contexts " (pr-str ctx-id))]
          (if-not (non-blank-keyword? ctx-id)
            {:contexts contexts
             :errors (conj errors (str label " key must be a non-blank keyword"))}
            (let [res (validate-context-spec raw-spec label)]
              {:contexts (if (seq (:errors res))
                           contexts
                           (assoc contexts ctx-id (:spec res)))
               :errors (into errors (:errors res))}))))
      {:contexts {} :errors []}
      raw-contexts)))

(defn- resolve-and-validate-rule-context
  [raw-ctx contexts path-label]
  (cond
    (nil? raw-ctx)
    {:context nil :errors []}

    (sequential? raw-ctx)
    (cond
      (empty? raw-ctx)
      {:context nil :errors [(str path-label " :context vector must be non-empty")]}

      (not= (count raw-ctx) (count (distinct raw-ctx)))
      {:context nil :errors [(str path-label " :context vector contains duplicate context references")]}

      :else
      (reduce
        (fn [{:keys [context errors]} ref]
          (cond
            (not (keyword? ref))
            {:context context
             :errors (conj errors (str path-label " :context vector entries must be keywords referencing :contexts (got " (pr-str ref) ")"))}

            (not (contains? contexts ref))
            {:context context
             :errors (conj errors (str path-label " :context references unknown context " (pr-str ref)))}

            :else
            {:context (assoc context ref (get contexts ref))
             :errors errors}))
        {:context {} :errors []}
        raw-ctx))

    (map? raw-ctx)
    (if (empty? raw-ctx)
      {:context nil :errors [(str path-label " :context map must be non-empty")]}
      (reduce-kv
        (fn [{:keys [context errors]} k v]
          (let [entry-label (str path-label " :context " (pr-str k))]
            (cond
              (not (non-blank-keyword? k))
              {:context context
               :errors (conj errors (str entry-label " key must be a non-blank keyword"))}

              (keyword? v)
              (if (contains? contexts v)
                {:context (assoc context k (get contexts v))
                 :errors errors}
                {:context context
                 :errors (conj errors (str entry-label " references unknown context " (pr-str v)))})

              (map? v)
              (let [res (validate-context-spec v entry-label)]
                {:context (if (seq (:errors res))
                            context
                            (assoc context k (:spec res)))
                 :errors (into errors (:errors res))})

              :else
              {:context context
               :errors (conj errors (str entry-label " must be a :contexts keyword or inline context spec map"))})))
        {:context {} :errors []}
        raw-ctx))

    :else
    {:context nil
     :errors [(str path-label " :context must be a non-empty vector of context keywords or a map of key -> context ref/spec")]}))

(defn- valid-comparison-pred?
  [pred]
  (and (vector? pred)
       (= 2 (count pred))
       (contains? valid-compare-ops (first pred))
       (number? (second pred))))

(defn- validate-score-pred
  [pred path-label]
  (cond
    (valid-comparison-pred? pred)
    []

    (map? pred)
    (if (empty? pred)
      [(str path-label " cannot be an empty map")]
      (let [allowed-keys #{:score :confidence}
            unknown (remove allowed-keys (keys pred))]
        (cond-> []
          (seq unknown)
          (conj (str path-label " has unknown keys: " (pr-str (vec unknown))))

          (and (contains? pred :score) (not (valid-comparison-pred? (:score pred))))
          (conj (str path-label " :score must be a comparison vector like [:< 3.5]"))

          (and (contains? pred :confidence) (not (valid-comparison-pred? (:confidence pred))))
          (conj (str path-label " :confidence must be a comparison vector like [:>= 0.80]")))))

    :else
    [(str path-label " must be a comparison vector like [:< 3.5] or a map with :score and/or :confidence")]))

(defn- validate-choice-pred
  [pred path-label option-keys]
  (cond
    (not (map? pred))
    [(str path-label " must be a map for :choice questions")]

    (empty? pred)
    [(str path-label " cannot be an empty map")]

    :else
    (let [allowed-keys #{:is :not :in :p :confidence}
          unknown (remove allowed-keys (keys pred))]
      (cond-> []
        (seq unknown)
        (conj (str path-label " has unknown keys: " (pr-str (vec unknown))))

        (and (contains? pred :is) (not (contains? option-keys (:is pred))))
        (conj (str path-label " :is references unknown option " (pr-str (:is pred))))

        (and (contains? pred :not) (not (contains? option-keys (:not pred))))
        (conj (str path-label " :not references unknown option " (pr-str (:not pred))))

        (and (contains? pred :in)
             (or (not (set? (:in pred)))
                 (empty? (:in pred))
                 (some #(not (contains? option-keys %)) (:in pred))))
        (conj (str path-label " :in must be a non-empty set of valid option keys"))

        (and (contains? pred :p) (not (valid-comparison-pred? (:p pred))))
        (conj (str path-label " :p must be a comparison vector like [:>= 0.80]"))

        (and (contains? pred :confidence) (not (valid-comparison-pred? (:confidence pred))))
        (conj (str path-label " :confidence must be a comparison vector like [:< 0.50]"))))))

(defn- validate-verdict-expr
  [expr questions path-label]
  (cond
    (not (vector? expr))
    [(str path-label " must be a vector expression")]

    (empty? expr)
    [(str path-label " cannot be empty")]

    :else
    (let [op (first expr)
          args (rest expr)]
      (cond
        (= op :not)
        (if (= 1 (count args))
          (validate-verdict-expr (first args) questions (str path-label " -> :not"))
          [(str path-label " :not expects exactly 1 sub-expression")])

        (contains? #{:and :or} op)
        (if (seq args)
          (vec (mapcat #(validate-verdict-expr % questions (str path-label " -> " op)) args))
          [(str path-label " " op " requires at least 1 sub-expression")])

        (contains? valid-compare-ops op)
        (if (and (= 2 (count args))
                 (keyword? (first args))
                 (number? (second args)))
          (if (contains? questions (first args))
            []
            [(str path-label " references unknown question " (pr-str (first args)))])
          [(str path-label " comparison expects [op :question-id number]")])

        (= op :choice)
        (if (and (= 2 (count args)) (keyword? (first args)))
          (let [q-id (first args)
                q (get questions q-id)]
            (cond
              (nil? q)
              [(str path-label " references unknown question " (pr-str q-id))]

              (not= :choice (:type q))
              [(str path-label " :choice predicate targets non-choice question " (pr-str q-id))]

              :else
              (validate-choice-pred (second args) path-label (set (keys (:options q))))))
          [(str path-label " :choice expects [:choice :question-id {...}]")])

        (= op :score)
        (if (and (= 2 (count args)) (keyword? (first args)))
          (let [q-id (first args)
                q (get questions q-id)]
            (cond
              (nil? q)
              [(str path-label " references unknown question " (pr-str q-id))]

              (not= :score (:type q))
              [(str path-label " :score predicate targets non-score question " (pr-str q-id))]

              :else
              (validate-score-pred (second args) path-label)))
          [(str path-label " :score expects [:score :question-id {:score ... :confidence ...}]")])

        :else
        [(str path-label " has unknown operator " (pr-str op))]))))

(defn- validate-options-map
  [opts path-label]
  (cond
    (not (map? opts))
    [(str path-label " must be a map of 2-255 option-keyword -> non-blank description string")]

    (or (< (count opts) 2) (> (count opts) 255))
    [(str path-label " must contain 2-255 entries")]

    :else
    (reduce-kv
     (fn [errs k v]
       (cond-> errs
         (not (non-blank-keyword? k))
         (conj (str path-label " option key " (pr-str k) " must be a non-blank keyword"))

         (not (non-blank-string? v))
         (conj (str path-label " option " (pr-str k) " description must be a non-blank string"))))
     []
     opts)))

(defn- validate-catalogs
  [catalogs]
  (if-not (map? catalogs)
    [":catalogs must be a map of catalog-id -> options map"]
    (reduce-kv
     (fn [errs cat-id cat-opts]
       (let [label (str ":catalogs " (pr-str cat-id))]
         (cond-> errs
           (not (non-blank-keyword? cat-id))
           (conj (str label " key must be a non-blank keyword"))

           true
           (into (validate-options-map cat-opts label)))))
     []
     catalogs)))

(defn- normalize-options
  [raw-options catalogs path-label]
  (cond
    (keyword? raw-options)
    (if-let [catalog (when (map? catalogs) (get catalogs raw-options))]
      (let [errs (validate-options-map catalog (str path-label " catalog " (pr-str raw-options)))]
        (if (seq errs)
          {:errors errs}
          {:options catalog :errors []}))
      {:errors [(str path-label " references unknown catalog " (pr-str raw-options))]})

    (map? raw-options)
    (let [errs (validate-options-map raw-options (str path-label " :options"))]
      (if (seq errs)
        {:errors errs}
        {:options raw-options :errors []}))

    (sequential? raw-options)
    (let [bad-entries (remove #(or (non-blank-keyword? %) (non-blank-string? %)) raw-options)]
      (cond
        (or (< (count raw-options) 2) (> (count raw-options) 255))
        {:errors [(str path-label " :options sequence must contain 2-255 entries")]}

        (seq bad-entries)
        {:errors [(str path-label " :options sequence entries must be non-blank keywords or strings; invalid: "
                       (pr-str (vec bad-entries)))]}

        :else
        (let [opts (into {} (map (fn [opt]
                                   (let [k (if (keyword? opt) opt (keyword opt))]
                                     [k (name k)]))
                                 raw-options))]
          (if (< (count opts) 2)
            {:errors [(str path-label " :options sequence must contain at least 2 distinct entries")]}
            {:options opts :errors []}))))

    :else
    {:errors [(str path-label " :choice question requires :options map, sequence, or catalog keyword")]}))

(defn- resolve-and-validate-question
  [rule-id q-id q catalogs]
  (let [label (str "Rule " rule-id " question " q-id)]
    (if-not (map? q)
      {:errors [(str label " must be a map")]}
      (let [q-type (:type q)
            base-errors (cond-> []
                          (not (non-blank-keyword? q-id))
                          (conj (str label " key must be a non-blank keyword"))

                          (not (contains? valid-question-types q-type))
                          (conj (str label " :type must be one of :noul, :score, :choice"))

                          (not (non-blank-string? (:ask q)))
                          (conj (str label " requires a non-blank string :ask"))

                          (and (contains? q :message) (not (non-blank-string? (:message q))))
                          (conj (str label " :message must be a non-blank string")))]
        (if (seq base-errors)
          {:errors base-errors}
          (case q-type
            :noul
            (let [errs (cond-> []
                         (and (contains? q :warn) (not (valid-comparison-pred? (:warn q))))
                         (conj (str label " :warn must be a comparison vector like [:>= 0.50]"))

                         (and (contains? q :fail) (not (valid-comparison-pred? (:fail q))))
                         (conj (str label " :fail must be a comparison vector like [:>= 0.80]")))]
              {:question q :errors errs})

            :score
            (let [levels (:levels q)
                  errs (cond-> []
                         (or (not (sequential? levels))
                             (< (count levels) 2)
                             (> (count levels) 10)
                             (not (every? non-blank-string? levels)))
                         (conj (str label " :levels must be a sequence of 2-10 non-blank strings"))

                         (contains? q :warn)
                         (into (validate-score-pred (:warn q) (str label " :warn")))

                         (contains? q :fail)
                         (into (validate-score-pred (:fail q) (str label " :fail"))))]
              {:question (assoc q :levels (vec levels)) :errors errs})

            :choice
            (let [{:keys [options errors]} (normalize-options (:options q) catalogs label)]
              (if (seq errors)
                {:errors errors}
                (let [opt-keys (set (keys options))
                      pred-errs (cond-> []
                                  (contains? q :warn)
                                  (into (validate-choice-pred (:warn q) (str label " :warn") opt-keys))

                                  (contains? q :fail)
                                  (into (validate-choice-pred (:fail q) (str label " :fail") opt-keys)))]
                  {:question (assoc q :options options)
                   :errors pred-errs})))))))))

(defn- non-empty-pattern-seq?
  [x]
  (and (sequential? x) (seq x) (every? non-blank-string? x)))

(defn- optional-pattern-seq?
  [x]
  (or (nil? x) (and (sequential? x) (every? non-blank-string? x))))

(defn- valid-callable-ref?
  [x]
  (or (qualified-symbol? x) (fn? x)))

(defn- validate-deterministic-check
  [check label]
  (if-not (map? check)
    {:errors [(str label " :check must be a map with :type in " (pr-str valid-check-types))]}
    (let [ctype (:type check)]
      (if-not (contains? valid-check-types ctype)
        {:errors [(str label " :check :type must be one of " (pr-str valid-check-types))]}
        (case ctype
          :forbid-requires
          (let [unknown (remove #{:type :forbid-ns :forbid-files :allow-ns :allow-files} (keys check))
                has-forbid? (or (non-empty-pattern-seq? (:forbid-ns check))
                                (non-empty-pattern-seq? (:forbid-files check)))
                errs (cond-> []
                       (seq unknown)
                       (conj (str label " :check has unknown keys: " (pr-str (vec unknown))))

                       (not has-forbid?)
                       (conj (str label " :forbid-requires requires a non-empty :forbid-ns and/or :forbid-files vector"))

                       (not (optional-pattern-seq? (:forbid-ns check)))
                       (conj (str label " :forbid-ns must be a vector of non-blank strings"))

                       (not (optional-pattern-seq? (:forbid-files check)))
                       (conj (str label " :forbid-files must be a vector of non-blank strings"))

                       (not (optional-pattern-seq? (:allow-ns check)))
                       (conj (str label " :allow-ns must be a vector of non-blank strings"))

                       (not (optional-pattern-seq? (:allow-files check)))
                       (conj (str label " :allow-files must be a vector of non-blank strings")))]
            {:check (cond-> {:type :forbid-requires}
                      (seq (:forbid-ns check))    (assoc :forbid-ns (vec (:forbid-ns check)))
                      (seq (:forbid-files check)) (assoc :forbid-files (vec (:forbid-files check)))
                      (seq (:allow-ns check))     (assoc :allow-ns (vec (:allow-ns check)))
                      (seq (:allow-files check))  (assoc :allow-files (vec (:allow-files check))))
             :errors errs})

          :module-encapsulation
          (let [unknown (remove #{:type :module-pattern :public :allow-facade
                                  :allow-same-module :allow-from :allow-ns}
                                (keys check))
                mod-pat (:module-pattern check)
                errs (cond-> []
                       (seq unknown)
                       (conj (str label " :check has unknown keys: " (pr-str (vec unknown))))

                       (or (not (non-blank-string? mod-pat))
                           (not (str/ends-with? (normalize-rel-path mod-pat) "/*")))
                       (conj (str label " :module-encapsulation requires :module-pattern ending with '/*' (e.g. \"src/**/domain/*\")"))

                       (not (optional-pattern-seq? (:public check)))
                       (conj (str label " :public must be a vector of non-blank pattern strings"))

                       (and (contains? check :allow-facade) (not (boolean? (:allow-facade check))))
                       (conj (str label " :allow-facade must be a boolean"))

                       (and (contains? check :allow-same-module) (not (boolean? (:allow-same-module check))))
                       (conj (str label " :allow-same-module must be a boolean"))

                       (not (optional-pattern-seq? (:allow-from check)))
                       (conj (str label " :allow-from must be a vector of non-blank pattern strings"))

                       (not (optional-pattern-seq? (:allow-ns check)))
                       (conj (str label " :allow-ns must be a vector of non-blank pattern strings")))]
            {:check (cond-> {:type :module-encapsulation
                             :module-pattern (when (non-blank-string? mod-pat)
                                               (normalize-rel-path mod-pat))
                             :public (vec (or (:public check) []))
                             :allow-facade (if (contains? check :allow-facade)
                                             (:allow-facade check)
                                             true)
                             :allow-same-module (if (contains? check :allow-same-module)
                                                  (:allow-same-module check)
                                                  true)}
                      (seq (:allow-from check)) (assoc :allow-from (vec (:allow-from check)))
                      (seq (:allow-ns check))   (assoc :allow-ns (vec (:allow-ns check))))
             :errors errs})

          :forbid-var-usages
          (let [unknown (remove #{:type :forbid :allow} (keys check))
                errs (cond-> []
                       (seq unknown)
                       (conj (str label " :check has unknown keys: " (pr-str (vec unknown))))

                       (not (non-empty-pattern-seq? (:forbid check)))
                       (conj (str label " :forbid-var-usages requires a non-empty :forbid vector of var pattern strings"))

                       (not (optional-pattern-seq? (:allow check)))
                       (conj (str label " :allow must be a vector of non-blank strings")))]
            {:check (cond-> {:type :forbid-var-usages
                             :forbid (vec (or (:forbid check) []))}
                      (seq (:allow check)) (assoc :allow (vec (:allow check))))
             :errors errs})

          :forbid-closed-over-locals
          (let [unknown (remove #{:type :calls :arg} (keys check))
                arg (get check :arg 0)
                errs (cond-> []
                       (seq unknown)
                       (conj (str label " :check has unknown keys: " (pr-str (vec unknown))))

                       (not (non-empty-pattern-seq? (:calls check)))
                       (conj (str label " :forbid-closed-over-locals requires a non-empty :calls vector of var pattern strings"))

                       (not (and (integer? arg) (not (neg? arg))))
                       (conj (str label " :arg must be a non-negative integer")))]
            {:check {:type :forbid-closed-over-locals
                     :calls (vec (or (:calls check) []))
                     :arg arg}
             :errors errs})

          :forbid-patterns
          (let [unknown (remove #{:type :forbid :allow} (keys check))
                forbid-ok? (non-empty-pattern-seq? (:forbid check))
                allow-ok? (optional-pattern-seq? (:allow check))
                regex-errs (fn [patterns field-name]
                             (vec
                              (keep (fn [pat]
                                      (try
                                        (let [_ (re-pattern pat)]
                                          nil)
                                        (catch #?(:clj Exception :cljs :default) e
                                          (str label " :forbid-patterns " field-name " invalid regex "
                                               (pr-str pat) ": "
                                               #?(:clj (.getMessage e) :cljs (.-message e))))))
                                    patterns)))
                errs (cond-> []
                       (seq unknown)
                       (conj (str label " :check has unknown keys: " (pr-str (vec unknown))))

                       (not forbid-ok?)
                       (conj (str label " :forbid-patterns requires a non-empty :forbid vector of regex pattern strings"))

                       forbid-ok?
                       (into (regex-errs (:forbid check) ":forbid"))

                       (not allow-ok?)
                       (conj (str label " :allow must be a vector of non-blank regex pattern strings"))

                       (and allow-ok? (seq (:allow check)))
                       (into (regex-errs (:allow check) ":allow")))]
            {:check (cond-> {:type :forbid-patterns
                             :forbid (vec (or (:forbid check) []))}
                      (seq (:allow check)) (assoc :allow (vec (:allow check))))
             :errors errs}))))))

(defn- validate-graph-spec
  [graph scope-given label]
  (if-not (map? graph)
    {:errors [(str label " :graph must be a map")]}
    (let [unknown (remove #{:edges :leaves :include-self :max-depth :propagate} (keys graph))
          edges (or (:edges graph) :require)
          propagate (or (:propagate graph) :all)
          include-self? (if (contains? graph :include-self) (:include-self graph) true)
          max-depth (:max-depth graph)
          eff-scope (or scope-given (if (= edges :call) :fn :file))
          errs (cond-> []
                 (seq unknown)
                 (conj (str label " :graph has unknown keys: " (pr-str (vec unknown))))

                 (not (contains? valid-graph-edges edges))
                 (conj (str label " :graph :edges must be one of " (pr-str valid-graph-edges)))

                 (not (contains? valid-graph-propagate propagate))
                 (conj (str label " :graph :propagate must be one of " (pr-str valid-graph-propagate)))

                 (not (boolean? include-self?))
                 (conj (str label " :graph :include-self must be a boolean"))

                 (and (some? max-depth) (not (and (integer? max-depth) (pos? max-depth))))
                 (conj (str label " :graph :max-depth must be a positive integer"))

                 (and (contains? graph :leaves) (not (non-empty-pattern-seq? (:leaves graph))))
                 (conj (str label " :graph :leaves must be a non-empty vector of pattern strings"))

                 (and (= edges :require) (not= eff-scope :file))
                 (conj (str label " :graph with :edges :require requires :scope :file"))

                 (and (= edges :call) (not (contains? #{:fn :public-fn} eff-scope)))
                 (conj (str label " :graph with :edges :call requires :scope :fn or :public-fn")))]
      {:graph (cond-> {:edges edges
                       :include-self include-self?
                       :propagate propagate}
                (some? max-depth) (assoc :max-depth max-depth)
                (seq (:leaves graph)) (assoc :leaves (vec (:leaves graph))))
       :scope eff-scope
       :errors errs})))

(defn- resolve-and-validate-rule
  [rule idx catalogs contexts]
  (let [rule-id (if (map? rule) (:id rule) nil)
        label (str "Rule #" idx (when rule-id (str " (" rule-id ")")))]
    (if-not (map? rule)
      {:errors [(str label " must be a map")]}
      (let [has-check? (contains? rule :check)
            has-graph? (contains? rule :graph)
            has-questions? (contains? rule :questions)
            kind (cond
                   has-check? :deterministic
                   has-graph? :graph
                   :else :semantic)]
        (case kind
          :deterministic
          (let [check-type (when (map? (:check rule)) (:type (:check rule)))
                forbid-patterns? (= :forbid-patterns check-type)
                has-calls? (contains? rule :calls)
                calls-val (:calls rule)
                has-names? (contains? rule :names)
                names-val (:names rule)
                scope (if (and forbid-patterns? (or has-calls? has-names?))
                        (or (:scope rule) :fn)
                        (or (:scope rule) :file))
                severity (or (:severity rule) :fail)
                base-errors (cond-> []
                              (not (non-blank-keyword? rule-id))
                              (conj (str label " requires a non-blank keyword :id"))

                              (not (non-empty-pattern-seq? (:files rule)))
                              (conj (str label " requires a non-empty vector of file pattern strings in :files"))

                              (and forbid-patterns? (not (contains? valid-scopes scope)))
                              (conj (str label " :scope must be one of " (pr-str valid-scopes)))

                              (and (not forbid-patterns?) (not= scope :file))
                              (conj (str label " deterministic rules only support :scope :file"))

                              (not (contains? valid-severities severity))
                              (conj (str label " :severity must be one of " (pr-str valid-severities)))

                              (or has-questions? (contains? rule :verdict) has-graph?)
                              (conj (str label " deterministic :check rules cannot combine :questions, :verdict, or :graph"))

                              (and (not forbid-patterns?) (or has-calls? has-names?))
                              (conj (str label " deterministic :check rules of type " check-type " cannot combine :calls or :names"))

                              (and forbid-patterns? has-calls? (not (non-empty-pattern-seq? calls-val)))
                              (conj (str label " :calls must be a non-empty vector of var pattern strings"))

                              (and forbid-patterns? has-calls?
                                   (contains? valid-scopes scope)
                                   (not (contains? valid-symbol-scopes scope)))
                              (conj (str label " :calls requires :scope :fn, :public-fn, or :docstring"))

                              (and forbid-patterns? has-names? (not (non-empty-pattern-seq? names-val)))
                              (conj (str label " :names must be a non-empty vector of symbol name pattern strings"))

                              (and forbid-patterns? has-names?
                                   (contains? valid-scopes scope)
                                   (not (contains? valid-symbol-scopes scope)))
                              (conj (str label " :names requires :scope :fn, :public-fn, or :docstring"))

                              (and (contains? rule :message) (not (non-blank-string? (:message rule))))
                              (conj (str label " :message must be a non-blank string")))
                check-res (validate-deterministic-check (:check rule) label)
                all-errors (into base-errors (:errors check-res))]
            {:rule (when (empty? all-errors)
                     (cond-> (assoc rule
                                    :kind :deterministic
                                    :scope scope
                                    :severity severity
                                    :files (vec (:files rule))
                                    :check (:check check-res))
                       has-calls? (assoc :calls (vec calls-val))
                       has-names? (assoc :names (vec names-val))))
             :errors all-errors})

          (:semantic :graph)
          (let [has-calls? (contains? rule :calls)
                calls-val (:calls rule)
                has-names? (contains? rule :names)
                names-val (:names rule)
                graph-res (when has-graph?
                            (validate-graph-spec (:graph rule) (:scope rule) label))
                scope (cond
                        has-graph? (or (:scope graph-res) (:scope rule) :file)
                        (or has-calls? has-names?) (or (:scope rule) :fn)
                        :else      (or (:scope rule) :file))
                base-errors (cond-> []
                              (not (non-blank-keyword? rule-id))
                              (conj (str label " requires a non-blank keyword :id"))

                              (not (non-empty-pattern-seq? (:files rule)))
                              (conj (str label " requires a non-empty vector of file pattern strings in :files"))

                              (not (contains? valid-scopes scope))
                              (conj (str label " :scope must be one of " (pr-str valid-scopes)))

                              (and has-calls? has-graph?)
                              (conj (str label " :calls cannot be combined with :graph"))

                              (and has-calls? (not (non-empty-pattern-seq? calls-val)))
                              (conj (str label " :calls must be a non-empty vector of var pattern strings"))

                              (and has-calls?
                                   (not has-graph?)
                                   (contains? valid-scopes scope)
                                   (not (contains? valid-symbol-scopes scope)))
                              (conj (str label " :calls requires :scope :fn, :public-fn, or :docstring"))

                              (and has-names? has-graph?)
                              (conj (str label " :names cannot be combined with :graph"))

                              (and has-names? (not (non-empty-pattern-seq? names-val)))
                              (conj (str label " :names must be a non-empty vector of symbol name pattern strings"))

                              (and has-names?
                                   (not has-graph?)
                                   (contains? valid-scopes scope)
                                   (not (contains? valid-symbol-scopes scope)))
                              (conj (str label " :names requires :scope :fn, :public-fn, or :docstring"))

                              (or (not (map? (:questions rule)))
                                  (empty? (:questions rule)))
                              (conj (str label " requires a non-empty :questions map"))

                              (and (contains? rule :message) (not (non-blank-string? (:message rule))))
                              (conj (str label " :message must be a non-blank string"))

                              (seq (:errors graph-res))
                              (into (:errors graph-res)))]
            (if (seq base-errors)
              {:errors base-errors}
              (let [q-results (map (fn [[q-id q]]
                                     (assoc (resolve-and-validate-question rule-id q-id q catalogs)
                                            :q-id q-id))
                                   (:questions rule))
                    q-errors (vec (mapcat :errors q-results))
                    resolved-qs (into {} (keep (fn [{:keys [q-id question]}]
                                                 (when question [q-id question]))
                                               q-results))
                    verdict (:verdict rule)
                    verdict-errors (cond
                                     (nil? verdict) []
                                     (not (map? verdict)) [(str label " :verdict must be a map with :warn and/or :fail")]
                                     :else
                                     (let [unknown (remove #{:warn :fail} (keys verdict))]
                                       (cond-> []
                                         (seq unknown)
                                         (conj (str label " :verdict has unknown keys: " (pr-str (vec unknown))))

                                         (contains? verdict :warn)
                                         (into (validate-verdict-expr (:warn verdict) resolved-qs (str label " :verdict :warn")))

                                         (contains? verdict :fail)
                                         (into (validate-verdict-expr (:fail verdict) resolved-qs (str label " :verdict :fail"))))))
                    has-any-gate? (or (some #(or (contains? % :warn) (contains? % :fail))
                                            (vals resolved-qs))
                                      (contains? verdict :warn)
                                      (contains? verdict :fail))
                    gate-errors (if (or (seq q-errors) (seq verdict-errors) has-any-gate?)
                                  []
                                  [(str label " must define at least one :warn or :fail gate (inline on a question or in :verdict)")])
                    ctx-res (resolve-and-validate-rule-context (:context rule) contexts label)
                    ctx-errors (:errors ctx-res)
                    resolved-ctx (:context ctx-res)
                    all-errors (-> (vec q-errors)
                                   (into verdict-errors)
                                   (into gate-errors)
                                   (into ctx-errors))]
                {:rule (cond-> (assoc rule
                                      :kind kind
                                      :scope scope
                                      :files (vec (:files rule))
                                      :questions resolved-qs)
                         has-calls?           (assoc :calls (vec calls-val))
                         has-names?           (assoc :names (vec names-val))
                         has-graph?           (assoc :graph (:graph graph-res))
                         (some? resolved-ctx) (assoc :context resolved-ctx)
                         (nil? resolved-ctx)  (dissoc :context))
                 :errors all-errors}))))))))

(defn- resolve-and-validate-plugins
  [raw-plugins]
  (cond
    (nil? raw-plugins)
    {:plugins [] :errors []}

    (not (sequential? raw-plugins))
    {:plugins [] :errors [":plugins must be a sequence of plugin maps"]}

    :else
    (let [results
          (map-indexed
           (fn [idx p]
             (let [pid (when (map? p) (:id p))
                   label (str "Plugin #" idx (when pid (str " (" pid ")")))]
               (if-not (map? p)
                 {:errors [(str label " must be a map")]}
                 (let [unknown (remove #{:id :bthread :await :capabilities :config} (keys p))
                       await? (if (contains? p :await) (:await p) false)
                       caps (:capabilities p)
                       cfg (:config p)
                       errs (cond-> []
                              (seq unknown)
                              (conj (str label " has unknown keys: " (pr-str (vec unknown))))

                              (not (non-blank-keyword? pid))
                              (conj (str label " requires a non-blank keyword :id"))

                              (not (valid-callable-ref? (:bthread p)))
                              (conj (str label " :bthread must be a qualified symbol (e.g. my.ns/make-plugin) or function"))

                              (not (boolean? await?))
                              (conj (str label " :await must be a boolean"))

                              (and (some? caps)
                                   (or (not (or (set? caps) (sequential? caps)))
                                       (not (every? non-blank-keyword? caps))))
                              (conj (str label " :capabilities must be a set or vector of non-blank capability keywords"))

                              (and (some? cfg) (not (map? cfg)))
                              (conj (str label " :config must be a map")))]
                   {:plugin (when (empty? errs)
                              (cond-> {:id pid
                                       :bthread (:bthread p)
                                       :await await?}
                                (seq caps) (assoc :capabilities (set caps))
                                (some? cfg) (assoc :config cfg)))
                    :errors errs}))))
           raw-plugins)
          resolved (vec (keep :plugin results))
          dup-ids (->> resolved
                       (map :id)
                       frequencies
                       (keep (fn [[id cnt]] (when (> cnt 1) id)))
                       vec)
          errs (cond-> (vec (mapcat :errors results))
                 (seq dup-ids)
                 (conj (str "Duplicate plugin :id(s): " (pr-str dup-ids))))]
      {:plugins resolved :errors errs})))

(defn- resolve-and-validate-policy
  [raw-policy]
  (cond
    (nil? raw-policy)
    {:policy nil :errors []}

    (valid-callable-ref? raw-policy)
    {:policy {:router raw-policy} :errors []}

    (map? raw-policy)
    (let [unknown (remove #{:router :config} (keys raw-policy))
          errs (cond-> []
                 (seq unknown)
                 (conj (str ":policy has unknown keys: " (pr-str (vec unknown))))

                 (not (valid-callable-ref? (:router raw-policy)))
                 (conj ":policy :router must be a qualified symbol (e.g. my.ns/route-policy) or function")

                 (and (contains? raw-policy :config) (not (map? (:config raw-policy))))
                 (conj ":policy :config must be a map"))]
      {:policy (when (empty? errs)
                 (cond-> {:router (:router raw-policy)}
                   (contains? raw-policy :config) (assoc :config (:config raw-policy))))
       :errors errs})

    :else
    {:policy nil
     :errors [":policy must be a qualified symbol, function, or map {:router <sym-or-fn> :config {...}}"]}))

(defn required-context-specs
  "Return the ordered distinct vector of document context specs referenced by rules
   in RESOLVED-CONFIG. Code contexts are not included: they are built per target."
  [resolved-config]
  (->> (:rules resolved-config)
       (mapcat (fn [rule] (vals (:context rule))))
       (remove code-context?)
       distinct
       vec))

(defn resolve-rule-context
  "Resolve the documents in a rule's :context map {ctx-key -> context-spec} against
   RESOLVED-CONTEXTS (a map of {context-spec -> resolved-value}). Inline {:text ...}
   specs resolve purely. Code contexts are left out: they are built per target.
   Returns nil when RULE has no :context. Fails closed with {:type :solon/context-error}
   if any external context spec was not resolved."
  [rule resolved-contexts]
  (when-let [ctx-specs (:context rule)]
    (into {}
          (map (fn [[k spec]]
                 (cond
                   (contains? spec :text)
                   [k (:text spec)]

                   (contains? resolved-contexts spec)
                   [k (get resolved-contexts spec)]

                   :else
                   (throw (ex-info (str "Unresolved external context " (pr-str k)
                                        " for rule " (pr-str (:id rule)) ": " (pr-str spec))
                                   {:type :solon/context-error
                                    :rule-id (:id rule)
                                    :context-key k
                                    :spec spec})))))
          (remove (comp code-context? val) ctx-specs))))

(defn resolve-config
  "Validate and resolve a Solon config map (expanding :catalogs, :contexts,
   deterministic/graph rules, :plugins, and :policy references, and applying defaults).
   Throws ex-info with {:type :solon/invalid-config :errors [...]} when invalid."
  [raw-config]
  (when-not (map? raw-config)
    (throw (ex-info "Solon config must be a map"
                    {:type :solon/invalid-config
                     :errors ["Top-level config must be a map"]})))
  (let [catalogs (if (contains? raw-config :catalogs)
                   (if (nil? (:catalogs raw-config)) {} (:catalogs raw-config))
                   {})
        ctx-res (resolve-and-validate-contexts (:contexts raw-config))
        contexts (:contexts ctx-res)
        plugins-res (resolve-and-validate-plugins (:plugins raw-config))
        policy-res (resolve-and-validate-policy (:policy raw-config))
        ignore (or (:ignore raw-config) default-ignore)
        raw-prov (:provider raw-config)
        provider (cond
                   (nil? raw-prov) default-provider
                   :else raw-prov)
        cache-cfg (:cache raw-config)
        raw-rules (if (contains? raw-config :rules) (:rules raw-config) [])
        has-plugins? (boolean (seq (:plugins plugins-res)))
        top-errors (cond-> []
                     true
                     (into (validate-catalogs catalogs))

                     (seq (:errors ctx-res))
                     (into (:errors ctx-res))

                     (seq (:errors plugins-res))
                     (into (:errors plugins-res))

                     (seq (:errors policy-res))
                     (into (:errors policy-res))

                     (or (not (sequential? ignore))
                         (not (every? non-blank-string? ignore)))
                     (conj ":ignore must be a sequence of non-blank pattern strings")

                     (not (sequential? raw-rules))
                     (conj ":rules must be a vector of rule maps")

                     (and (sequential? raw-rules) (empty? raw-rules) (not has-plugins?))
                     (conj ":rules must be a non-empty vector of rule maps (unless :plugins is non-empty)")

                     (not (map? provider))
                     (conj ":provider must be a map")

                     (and (some? cache-cfg) (not (map? cache-cfg)))
                     (conj ":cache must be a map (e.g. {:enabled true :dir \".solon-cache\"})")

                     (map? cache-cfg)
                     (into (let [unknown (remove #{:enabled :dir} (keys cache-cfg))]
                             (cond-> []
                               (seq unknown)
                               (conj (str ":cache has unknown keys: " (pr-str (vec unknown))))

                               (and (contains? cache-cfg :enabled)
                                    (not (boolean? (:enabled cache-cfg))))
                               (conj ":cache :enabled must be a boolean")

                               (and (contains? cache-cfg :dir)
                                    (not (non-blank-string? (:dir cache-cfg))))
                               (conj ":cache :dir must be a non-blank string")))))
        rule-results (when (sequential? raw-rules)
                       (map-indexed (fn [idx r]
                                      (resolve-and-validate-rule r idx catalogs contexts))
                                    raw-rules))
        resolved-rules (vec (keep :rule rule-results))
        dup-ids (->> resolved-rules
                     (map :id)
                     frequencies
                     (keep (fn [[id cnt]] (when (> cnt 1) id)))
                     vec)
        dup-errors (if (seq dup-ids)
                     [(str "Duplicate rule :id(s): " (pr-str dup-ids))]
                     [])
        all-errors (-> (vec top-errors)
                       (into (mapcat :errors) rule-results)
                       (into dup-errors))]
    (when (seq all-errors)
      (throw (ex-info (str "Invalid Solon configuration:\n- " (str/join "\n- " all-errors))
                      {:type :solon/invalid-config
                       :errors all-errors})))
    (cond-> {:ignore (vec ignore)
             :catalogs catalogs
             :contexts contexts
             :provider provider
             :rules resolved-rules}
      (some? cache-cfg)             (assoc :cache cache-cfg)
      (seq (:plugins plugins-res))  (assoc :plugins (:plugins plugins-res))
      (some? (:policy policy-res))  (assoc :policy (:policy policy-res)))))

(defn parse-edn-string
  "Parse an EDN config string and validate/resolve it."
  [edn-str]
  (let [raw (try
              (edn/read-string edn-str)
              (catch #?(:clj Exception :cljs :default) e
                (throw (ex-info (str "Failed to parse solon.edn: " (ex-message e))
                                {:type :solon/invalid-config
                                 :errors [(ex-message e)]}))))]
    (resolve-config raw)))

(defn- content-after-root
  "Return the text following the first complete object or array in JSON string S,
   or nil when S has none. S must already have parsed, so brackets are balanced."
  [s]
  (loop [i 0 depth 0 in-string? false]
    (when (< i (count s))
      (let [ch (nth s i)]
        (if in-string?
          (case ch
            \\ (recur (+ i 2) depth true)
            \" (recur (inc i) depth false)
            (recur (inc i) depth true))
          (case ch
            \" (recur (inc i) depth true)
            (\{ \[) (recur (inc i) (inc depth) false)
            (\} \]) (if (= 1 depth)
                    (subs s (inc i))
                    (recur (inc i) (dec depth) false))
            (recur (inc i) depth false)))))))

(defn- read-json
  "Parse JSON string S with exact string keys, rejecting content after the root
   value (the JVM and Babashka parsers stop at the first value and ignore the rest)."
  [s]
  (let [value #?(:clj (json/read-str s :key-fn identity)
                 :cljs (js->clj (js/JSON.parse s)))
        trailing (content-after-root s)]
    (when-not (str/blank? trailing)
      (throw (ex-info "Unexpected content after the root JSON value" {})))
    value))

(defn parse-json-string
  "Parse a JSON config string (preserving exact string keys in :headers and
   :extra-body via Malli schema decoding) and validate/resolve it."
  [json-str]
  (let [raw (try
              (read-json json-str)
              (catch #?(:clj Exception :cljs :default) e
                (throw (ex-info (str "Failed to parse solon.json: " (ex-message e))
                                {:type :solon/invalid-config
                                 :errors [(ex-message e)]}))))
        decoded (schema/decode-json-config raw)]
    (resolve-config decoded)))

(defn config-format-for-path
  "Infer config format (:json or :edn) from a file PATH extension, or nil if unsupported."
  [path]
  (when (string? path)
    (let [lower (str/lower-case (str/trim path))]
      (cond
        (str/ends-with? lower ".json") :json
        (str/ends-with? lower ".edn")  :edn
        :else nil))))

(defn parse-config-string
  "Parse a Solon config string according to FORMAT (:json or :edn) and validate/resolve it."
  [content format]
  (case (keyword format)
    :json (parse-json-string content)
    :edn  (parse-edn-string content)
    (throw (ex-info (str "Unsupported Solon config format: " (pr-str format)
                         " (expected :json or :edn)")
                    {:type :solon/invalid-config
                     :format format}))))

(defn json-schema
  "Return the Draft 2020-12 JSON Schema map for solon.json."
  []
  (schema/json-schema))

(defn json-schema-string
  "Return the Draft 2020-12 JSON Schema for solon.json as a pretty-printed JSON string."
  []
  (schema/json-schema-string))
