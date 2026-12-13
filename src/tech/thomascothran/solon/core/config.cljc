(ns tech.thomascothran.solon.core.config
  "Parse, validate, and resolve solon.edn configuration including reusable :catalogs."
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
  [rule idx catalogs]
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
                all-errors (-> (vec q-errors)
                               (into verdict-errors)
                               (into gate-errors))]
            {:rule (assoc rule
                          :scope scope
                          :files (vec (:files rule))
                          :questions resolved-qs)
             :errors all-errors}))))))

(defn resolve-config
  "Validate and resolve a Solon config map (expanding :catalogs references and applying defaults).
   Throws ex-info with {:type :solon/invalid-config :errors [...]} when invalid."
  [raw-config]
  (when-not (map? raw-config)
    (throw (ex-info "Solon config must be an EDN map"
                    {:type :solon/invalid-config
                     :errors ["Top-level config must be a map"]})))
  (let [catalogs (or (:catalogs raw-config) {})
        ignore (or (:ignore raw-config) default-ignore)
        provider (merge default-provider (:provider raw-config))
        cache-cfg (:cache raw-config)
        top-errors (cond-> []
                     (not (map? catalogs))
                     (conj ":catalogs must be a map of catalog-id -> options map")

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
                                      (resolve-and-validate-rule r idx catalogs))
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
      (throw (ex-info (str "Invalid solon.edn configuration:
- " (str/join "
- " all-errors))
                      {:type :solon/invalid-config
                       :errors all-errors})))
    (cond-> {:ignore (vec ignore)
             :catalogs catalogs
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
