(ns tech.thomascothran.solon.core.config
  "Parse, validate, and resolve solon.edn configuration including reusable :catalogs
   and :contexts."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def valid-scopes #{:file :public-fn :fn :docstring})
(def valid-question-types #{:noul :score :choice})
(def valid-compare-ops #{:>= :> :<= :< := :!=})
(def valid-logic-ops #{:and :or :not})

(def default-ignore [".git/**"])
(def default-provider {:type :openrouter
                       :model "typesafe/jev-1.14"})

(defn- non-blank-string?
  [x]
  (and (string? x) (not (str/blank? x))))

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

(defn- validate-context-spec
  [spec path-label]
  (cond
    (not (map? spec))
    {:errors [(str path-label " must be a context spec map ({:file ...}, {:files ...}, or {:text ...})")]}

    (empty? spec)
    {:errors [(str path-label " cannot be an empty context spec map")]}

    :else
    (let [unknown (remove valid-context-spec-keys (keys spec))
          source-ks (filterv #(contains? spec %) [:file :files :text])]
      (cond
        (seq unknown)
        {:errors [(str path-label " has unknown keys: " (pr-str (vec unknown)))]}

        (not= 1 (count source-ks))
        {:errors [(str path-label " must specify exactly one of :file, :files, or :text")]}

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
                                 (not (or (keyword? fk) (non-blank-string? fk)))
                                 (conj (str path-label " :files map key must be a keyword or non-blank string (got " (pr-str fk) ")"))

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
          (if-not (keyword? ctx-id)
            {:contexts contexts
             :errors (conj errors (str label " key must be a keyword"))}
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
              (not (keyword? k))
              {:context context
               :errors (conj errors (str entry-label " key must be a keyword"))}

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

(defn- normalize-options
  [raw-options catalogs path-label]
  (cond
    (keyword? raw-options)
    (if-let [catalog (get catalogs raw-options)]
      (if (and (map? catalog) (>= (count catalog) 2) (<= (count catalog) 255))
        {:options catalog :errors []}
        {:errors [(str path-label " catalog " (pr-str raw-options) " must be a map of 2-255 options")]})
      {:errors [(str path-label " references unknown catalog " (pr-str raw-options))]})

    (map? raw-options)
    (if (and (>= (count raw-options) 2) (<= (count raw-options) 255))
      {:options raw-options :errors []}
      {:errors [(str path-label " :options map must contain 2-255 entries")]})

    (sequential? raw-options)
    (if (and (>= (count raw-options) 2) (<= (count raw-options) 255))
      {:options (into {} (map (fn [opt]
                                (let [k (if (keyword? opt) opt (keyword (str opt)))]
                                  [k (name k)]))
                              raw-options))
       :errors []}
      {:errors [(str path-label " :options sequence must contain 2-255 entries")]})

    :else
    {:errors [(str path-label " :choice question requires :options map, sequence, or catalog keyword")]}))

(defn- resolve-and-validate-question
  [rule-id q-id q catalogs]
  (let [label (str "Rule " rule-id " question " q-id)]
    (if-not (map? q)
      {:errors [(str label " must be a map")]}
      (let [q-type (:type q)
            base-errors (cond-> []
                          (not (keyword? q-id))
                          (conj (str label " key must be a keyword"))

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

(defn- resolve-and-validate-rule
  [rule idx catalogs contexts]
  (let [rule-id (if (map? rule) (:id rule) nil)
        label (str "Rule #" idx (when rule-id (str " (" rule-id ")")))]
    (if-not (map? rule)
      {:errors [(str label " must be a map")]}
      (let [scope (or (:scope rule) :file)
            base-errors (cond-> []
                          (not (keyword? rule-id))
                          (conj (str label " requires a keyword :id"))

                          (or (not (sequential? (:files rule)))
                              (empty? (:files rule))
                              (not (every? non-blank-string? (:files rule))))
                          (conj (str label " requires a non-empty vector of file pattern strings in :files"))

                          (not (contains? valid-scopes scope))
                          (conj (str label " :scope must be one of " (pr-str valid-scopes)))

                          (or (not (map? (:questions rule)))
                              (empty? (:questions rule)))
                          (conj (str label " requires a non-empty :questions map"))

                          (and (contains? rule :message) (not (non-blank-string? (:message rule))))
                          (conj (str label " :message must be a non-blank string")))]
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
                                  :scope scope
                                  :files (vec (:files rule))
                                  :questions resolved-qs)
                     (some? resolved-ctx) (assoc :context resolved-ctx)
                     (nil? resolved-ctx)  (dissoc :context))
             :errors all-errors}))))))

(defn required-context-specs
  "Return the ordered distinct vector of context specs referenced by rules in RESOLVED-CONFIG."
  [resolved-config]
  (->> (:rules resolved-config)
       (mapcat (fn [rule] (vals (:context rule))))
       distinct
       vec))

(defn resolve-rule-context
  "Resolve a rule's :context map {ctx-key -> context-spec} against RESOLVED-CONTEXTS
   (a map of {context-spec -> resolved-value}). Inline {:text ...} specs resolve purely.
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
          ctx-specs)))

(defn resolve-config
  "Validate and resolve a Solon config map (expanding :catalogs and :contexts references
   and applying defaults).
   Throws ex-info with {:type :solon/invalid-config :errors [...]} when invalid."
  [raw-config]
  (when-not (map? raw-config)
    (throw (ex-info "Solon config must be an EDN map"
                    {:type :solon/invalid-config
                     :errors ["Top-level config must be a map"]})))
  (let [catalogs (or (:catalogs raw-config) {})
        ctx-res (resolve-and-validate-contexts (:contexts raw-config))
        contexts (:contexts ctx-res)
        ignore (or (:ignore raw-config) default-ignore)
        provider (merge default-provider (:provider raw-config))
        cache-cfg (:cache raw-config)
        top-errors (cond-> []
                     (not (map? catalogs))
                     (conj ":catalogs must be a map of catalog-id -> options map")

                     (seq (:errors ctx-res))
                     (into (:errors ctx-res))

                     (or (not (sequential? ignore))
                         (not (every? non-blank-string? ignore)))
                     (conj ":ignore must be a sequence of non-blank pattern strings")

                     (or (not (sequential? (:rules raw-config)))
                         (empty? (:rules raw-config)))
                     (conj ":rules must be a non-empty vector of rule maps")

                     (not (map? provider))
                     (conj ":provider must be a map")

                     (and (some? cache-cfg) (not (map? cache-cfg)))
                     (conj ":cache must be a map (e.g. {:enabled? true :dir \".solon-cache\"})"))
        rule-results (when (sequential? (:rules raw-config))
                       (map-indexed (fn [idx r]
                                      (resolve-and-validate-rule r idx catalogs contexts))
                                    (:rules raw-config)))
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
      (throw (ex-info (str "Invalid solon.edn configuration:\n- " (str/join "\n- " all-errors))
                      {:type :solon/invalid-config
                       :errors all-errors})))
    (cond-> {:ignore (vec ignore)
             :catalogs catalogs
             :contexts contexts
             :provider provider
             :rules resolved-rules}
      (some? cache-cfg) (assoc :cache cache-cfg))))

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
