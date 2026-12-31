(ns tech.thomascothran.solon.core.config.schema
  "Malli schema for Solon configuration (solon.json / solon.edn), selective JSON
   decoding into canonical Clojure config data, and JSON Schema export."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [malli.core :as m]
            [malli.json-schema :as json-schema]
            [malli.transform :as mt]))

(defn- keywordize-keys-deep
  "Recursively convert string keys to keywords inside Clojure plugin/policy :config maps."
  [x]
  (if (map? x)
    (walk/keywordize-keys x)
    x))

(defn- keywordize-code-context
  "Convert string keys to keywords throughout a context spec that has a type, so
   its method sees the same keys from solon.json as from solon.edn."
  [x]
  (if (and (map? x) (contains? x "type"))
    (keywordize-keys-deep x)
    x))

(def ^:private qualified-symbol-pattern
  "Shared by the JSON decoder and the exported JSON Schema so both accept exactly
   the same strings."
  "^[^/\\s]+/[^/\\s]+$")

(defn- decode-qualified-symbol
  "Safely decode a JSON string like \"my.ns/fn\" into a qualified Clojure symbol.
   Leaves non-strings or malformed strings (including any with surrounding
   whitespace) unchanged so semantic validation reports a clear config error."
  [x]
  (if (and (string? x) (re-matches (re-pattern qualified-symbol-pattern) x))
    (let [idx (str/index-of x "/")]
      (symbol (subs x 0 idx) (subs x (inc idx))))
    x))

(defn- dispatch-type
  "Dispatch :multi schemas by :type or \"type\" regardless of whether keys have
   been keywordized yet."
  [x]
  (when (map? x)
    (let [t (or (:type x) (get x "type"))]
      (cond
        (keyword? t) t
        (string? t)  (keyword t)
        :else        t))))

(defn- dispatch-rule-kind
  [x]
  (when (map? x)
    (if (or (contains? x :check) (contains? x "check"))
      :deterministic
      :semantic)))

(defn- dispatch-shape
  "Dispatch lenient decoding by JSON shape alone, never by whether the contents are
   valid."
  [x]
  (cond
    (map? x)        :object
    (sequential? x) :array
    (string? x)     :string
    :else           :other))

(defn- by-shape
  "Lenient decode schema choosing a branch from SHAPE->SCHEMA (:object, :array,
   :string). Unlike :or, an invalid nested value cannot roll back the decoding of
   its siblings, and unlisted shapes pass through unchanged."
  [shape->schema]
  (-> [:multi {:dispatch dispatch-shape}]
      (into shape->schema)
      (conj [::m/default :any])))

(defn- map-props
  [closed? extra]
  (cond-> (or extra {})
    closed? (assoc :closed true)))

(def ^:private non-blank
  "A string with at least one non-whitespace character."
  [:string {:min 1 :json-schema/pattern "\\S"}])

(def ^:private identifier
  "A keyword identifier written as a non-blank string in JSON."
  [:keyword {:json-schema/minLength 1 :json-schema/pattern "\\S"}])

(def ^:private identifier-keys
  "Properties for :map-of schemas keyed by identifiers. JSON Schema constrains
   object keys through propertyNames, which Malli does not derive itself."
  {:json-schema/propertyNames {:minLength 1 :pattern "\\S"}})

(def ^:private non-blanks [:vector non-blank])
(def ^:private non-empty-non-blanks [:vector {:min 1} non-blank])

(defn- build-registry
  "Build the Malli schema registry.
   When STRICT? is true (for JSON Schema export), maps are closed and :multi
   schemas omit lenient default branches so editors flag unknown keys and types.
   When STRICT? is false (for JSON decoding), maps stay open, :multi includes
   lenient defaults, and alternatives dispatch on shape (see by-shape) rather than
   using :or or :tuple. Malli's :or undoes decoding when any nested value is
   invalid, and :tuple pads short arrays with nil; either would make
   resolve-config report errors about values the user never wrote."
  [strict?]
  (let [mp (fn
             ([] (map-props strict? nil))
             ([extra] (map-props strict? extra)))
        provider-type-schema (if strict?
                               [:enum :openrouter :openrouter-decisions
                                :typesafe :typesafe-decisions
                                :mock :solon/mock]
                               :keyword)
        scope-schema (if strict?
                       [:enum :file :public-fn :fn :docstring]
                       :keyword)
        severity-schema (if strict?
                          [:enum :warn :fail]
                          :keyword)
        graph-edges-schema (if strict?
                             [:enum :require :call]
                             :keyword)
        graph-propagate-schema (if strict?
                                 [:enum :all :fail-only]
                                 :keyword)
        options-map-schema [:map-of (merge identifier-keys {:min 2 :max 255})
                            identifier (if strict? non-blank :any)]
        options-schema (if strict?
                         [:or
                          identifier
                          options-map-schema
                          [:vector {:min 2 :max 255} identifier]]
                         (by-shape {:string identifier
                                    :object options-map-schema
                                    :array  [:vector identifier]}))
        context-spec-schema
        (if strict?
          [:or
           [:map (mp {:description "Single repo-relative context file."})
            [:file non-blank]]
           [:map (mp {:description "Multiple repo-relative context files (glob vector or named map)."})
            [:files [:or
                     non-empty-non-blanks
                     [:map-of (assoc identifier-keys :min 1) identifier non-blank]]]]
           [:map (mp {:description "Inline context text."})
            [:text non-blank]]
           [:map {:description "Code context built by the tech.thomascothran.solon.context method for this type. Other keys are passed to the method."}
            [:type identifier]]]
          [:map {:decode/json keywordize-code-context}
           [:type {:optional true} :keyword]
           [:files {:optional true} (by-shape {:object [:map-of identifier :any]})]])
        rule-context-schema
        (if strict?
          [:or
           [:vector {:min 1 :json-schema/uniqueItems true} identifier]
           [:map-of (assoc identifier-keys :min 1) identifier [:or identifier "ContextSpec"]]]
          (by-shape {:array  [:vector identifier]
                     :object [:map-of identifier (by-shape {:string identifier
                                                            :object "ContextSpec"})]}))
        question-schema
        ;; GATES are the map entries holding a question's predicates, by question type.
        (fn [gates]
          (into [:multi {:dispatch dispatch-type}]
                (cond-> [[:noul (into [:map (mp {:description "Binary probability (noul) question."})
                                       [:type [:= :noul]]
                                       [:ask non-blank]]
                                      (gates "ComparisonPred"))]
                         [:score (into [:map (mp {:description "Ordinal rubric score question (2-10 levels)."})
                                        [:type [:= :score]]
                                        [:ask non-blank]
                                        [:levels [:vector {:min 2 :max 10} non-blank]]]
                                       (gates "ScorePred"))]
                         [:choice (into [:map (mp {:description "Categorical choice question."})
                                         [:type [:= :choice]]
                                         [:ask non-blank]
                                         [:options options-schema]]
                                        (gates "ChoicePred"))]]
                  (not strict?) (conj [::m/default [:map [:type :keyword]]]))))
        check-branches
        [[:forbid-requires [:map (mp {:description "Deterministic check forbidding matching imports/requires."})
                            [:type [:= :forbid-requires]]
                            [:forbid-ns {:optional true} non-blanks]
                            [:forbid-files {:optional true} non-blanks]
                            [:allow-ns {:optional true} non-blanks]
                            [:allow-files {:optional true} non-blanks]]]
         [:module-encapsulation [:map (mp {:description "Deterministic check enforcing vertical-slice / module boundaries."})
                                 [:type [:= :module-encapsulation]]
                                 [:module-pattern non-blank]
                                 [:public {:optional true} non-blanks]
                                 [:allow-facade {:optional true} :boolean]
                                 [:allow-same-module {:optional true} :boolean]
                                 [:allow-from {:optional true} non-blanks]
                                 [:allow-ns {:optional true} non-blanks]]]
         [:forbid-var-usages [:map (mp {:description "Deterministic check forbidding calls/references to matching symbols."})
                              [:type [:= :forbid-var-usages]]
                              [:forbid non-empty-non-blanks]
                              [:allow {:optional true} non-blanks]]]
         [:forbid-closed-over-locals [:map (mp {:description "Deterministic check (Clojure files only) that each item of a vector argument uses only locals bound inside that item."})
                                      [:type [:= :forbid-closed-over-locals]]
                                      [:calls non-empty-non-blanks]
                                      [:arg {:optional true} [:int {:min 0}]]]]
         [:forbid-patterns [:map (mp {:description "Deterministic regex pattern check."})
                            [:type [:= :forbid-patterns]]
                            [:forbid non-empty-non-blanks]
                            [:allow {:optional true} non-blanks]]]]
        plugin-config-schema
        [:map-of {:decode/json keywordize-keys-deep
                  :json-schema {:type "object" :additionalProperties true}}
         :keyword :any]
        score-pred-map
        [:map (mp {:json-schema/minProperties 1})
         [:score {:optional true} "ComparisonPred"]
         [:confidence {:optional true} "ComparisonPred"]]
        policy-map
        [:map (mp {:description "Custom policy router with optional configuration."})
         [:router "QualifiedSymbol"]
         [:config {:optional true} plugin-config-schema]]]
    {"CompareOp"
     [:enum :>= :> :<= :< := :!=]

     "ComparisonPred"
     (if strict?
       [:tuple "CompareOp" number?]
       [:vector :keyword])

     "QualifiedSymbol"
     [:qualified-symbol {:decode/json decode-qualified-symbol
                         :json-schema {:type "string"
                                       :pattern qualified-symbol-pattern
                                       :description "Clojure namespace-qualified symbol (e.g. my.ns/fn-name)."}}]

     "ScorePred"
     (if strict?
       [:or "ComparisonPred" score-pred-map]
       (by-shape {:array "ComparisonPred" :object score-pred-map}))

     "ChoicePred"
     [:map (mp {:json-schema/minProperties 1})
      [:is {:optional true} identifier]
      [:not {:optional true} identifier]
      [:in {:optional true} [:set {:min 1} identifier]]
      [:p {:optional true} "ComparisonPred"]
      [:confidence {:optional true} "ComparisonPred"]]

     "VerdictExpr"
     (if strict?
       [:or
        [:tuple [:= :not] [:ref "VerdictExpr"]]
        [:and {:json-schema {:type "array"
                             :prefixItems [{:const "and"}]
                             :items {:$ref "#/$defs/VerdictExpr"}
                             :minItems 2}}
         vector?
         [:cat [:= :and] [:+ [:schema [:ref "VerdictExpr"]]]]]
        [:and {:json-schema {:type "array"
                             :prefixItems [{:const "or"}]
                             :items {:$ref "#/$defs/VerdictExpr"}
                             :minItems 2}}
         vector?
         [:cat [:= :or] [:+ [:schema [:ref "VerdictExpr"]]]]]
        [:tuple "CompareOp" identifier number?]
        [:tuple [:= :choice] identifier "ChoicePred"]
        [:tuple [:= :score] identifier "ScorePred"]]
       ;; Every string in a verdict expression is an operator or an identifier, every
       ;; nested array is another expression or a comparison, and every object is a
       ;; choice/score predicate, so decoding needs neither the operator nor the arity.
       [:vector (by-shape {:string :keyword
                           :array  [:ref "VerdictExpr"]
                           :object [:map
                                    [:is {:optional true} :keyword]
                                    [:not {:optional true} :keyword]
                                    [:in {:optional true} [:set :keyword]]
                                    [:p {:optional true} "ComparisonPred"]
                                    [:score {:optional true} "ComparisonPred"]
                                    [:confidence {:optional true} "ComparisonPred"]]})])

     "ContextSpec"
     context-spec-schema

     "Question"
     (question-schema (fn [pred]
                        [[:warn {:optional true} pred]
                         [:fail {:optional true} pred]
                         [:message {:optional true} non-blank]]))

     "BarrierQuestion"
     (question-schema (fn [pred] [[:when pred]]))

     "Check"
     (into [:multi {:dispatch dispatch-type}]
           (cond-> check-branches
             (not strict?) (conj [::m/default [:map [:type :keyword]]])))

     "Barrier"
     [:map (mp {:description "Allow paths through matching functions or files. Every key given must match."
                :json-schema/minProperties 1})
      [:calls {:optional true} non-empty-non-blanks]
      [:names {:optional true} non-empty-non-blanks]
      [:ns {:optional true} non-empty-non-blanks]
      [:files {:optional true} non-empty-non-blanks]
      [:question {:optional true} "BarrierQuestion"]]

     "Graph"
     [:map (mp {:description "Transitive require/call-graph specification for hybrid rules."})
      [:edges {:optional true} graph-edges-schema]
      [:leaves {:optional true} non-empty-non-blanks]
      [:include-self {:optional true} :boolean]
      [:max-depth {:optional true} [:int {:min 1}]]
      [:propagate {:optional true} graph-propagate-schema]
      [:barrier {:optional true} "Barrier"]]

     "DeterministicRule"
     [:map (mp {:description "Deterministic static check rule (no decision-model calls)."})
      [:id identifier]
      [:files non-empty-non-blanks]
      [:scope {:optional true} scope-schema]
      [:severity {:optional true} severity-schema]
      [:calls {:optional true} non-empty-non-blanks]
      [:names {:optional true} non-empty-non-blanks]
      [:check "Check"]
      [:message {:optional true} non-blank]]

     "SemanticRule"
     [:map (mp {:description "Semantic or hybrid graph rule evaluated with typed decision-model questions."})
      [:id identifier]
      [:files non-empty-non-blanks]
      [:scope {:optional true} scope-schema]
      [:calls {:optional true} non-empty-non-blanks]
      [:names {:optional true} non-empty-non-blanks]
      [:context {:optional true} rule-context-schema]
      [:graph {:optional true} "Graph"]
      [:model {:optional true
               :description "Decision model for this rule, instead of the top-level :provider :model."} non-blank]
      [:questions [:map-of (assoc identifier-keys :min 1) identifier "Question"]]
      [:verdict {:optional true} [:map (mp)
                                  [:warn {:optional true} "VerdictExpr"]
                                  [:fail {:optional true} "VerdictExpr"]]]
      [:message {:optional true} non-blank]]

     "Rule"
     [:multi {:dispatch dispatch-rule-kind}
      [:deterministic "DeterministicRule"]
      [:semantic "SemanticRule"]]

     "Provider"
     [:map (mp {:description "Decision-model provider configuration."})
      [:type {:optional true} provider-type-schema]
      [:model {:optional true} :string]
      [:api-key {:optional true} :string]
      [:url {:optional true} :string]
      [:endpoint {:optional true} :string]
      [:timeout-ms {:optional true} :int]
      [:max-bytes {:optional true} :int]
      [:max-chars {:optional true} :int]
      [:headers {:optional true} [:map-of :string :string]]
      [:extra-body {:optional true} [:map-of :string :any]]]

     "Cache"
     [:map (mp {:description "Disk evaluation cache settings."})
      [:enabled {:optional true} :boolean]
      [:dir {:optional true} non-blank]]

     "Plugin"
     [:map (mp {:description "Custom Pavlov bthread plugin."})
      [:id identifier]
      [:bthread "QualifiedSymbol"]
      [:await {:optional true} :boolean]
      [:capabilities {:optional true} [:set identifier]]
      [:config {:optional true} plugin-config-schema]]

     "Policy"
     (if strict?
       [:or "QualifiedSymbol" policy-map]
       (by-shape {:string "QualifiedSymbol" :object policy-map}))

     "Config"
     [:map (mp {:title "Solon Configuration"
                :description "Declarative Solon codebase policy configuration (solon.json / solon.edn)."})
      [:$schema {:optional true
                 :description "Optional JSON Schema URI for editor validation."} non-blank]
      [:include-configs {:optional true
                         :description "Other solon.edn / solon.json files to merge in, as paths or globs relative to the project root."} non-blanks]
      [:ignore {:optional true} non-blanks]
      [:provider {:optional true} "Provider"]
      [:cache {:optional true} "Cache"]
      [:catalogs {:optional true} [:map-of identifier-keys identifier options-map-schema]]
      [:contexts {:optional true} [:map-of identifier-keys identifier "ContextSpec"]]
      [:plugins {:optional true} [:vector "Plugin"]]
      [:policy {:optional true} "Policy"]
      [:rules {:optional true} [:vector "Rule"]]]}))

(def decode-schema
  "Lenient Malli schema used to decode JSON-parsed Solon configs into canonical
   Clojure data structures before semantic validation in core.config/resolve-config."
  [:schema {:registry (build-registry false)} "Config"])

(def strict-schema
  "Strict Malli schema used to generate JSON Schema for editor autocomplete and validation."
  [:schema {:registry (build-registry true)} "Config"])

(def json-transformer
  "Malli transformer for JSON configs parsed with :key-fn identity:
   - Converts known :map keys to keywords (leaving :map-of :string keys intact)
   - Converts JSON strings/arrays to keywords, sets, and qualified symbols per schema
   - Recursively keywordizes :plugins[].config and :policy :config."
  (mt/transformer
   mt/json-transformer
   (mt/key-transformer {:decode keyword})))

(defn decode-json-config
  "Decode a JSON-parsed value (parsed with :key-fn identity) into the raw Clojure
   config map expected by core.config/resolve-config.
   Validates optional top-level \"$schema\" (if present) as a non-blank string
   and strips it from the decoded config map."
  [raw-json]
  (if-not (map? raw-json)
    raw-json
    (let [has-schema? (or (contains? raw-json "$schema")
                          (contains? raw-json :$schema))
          schema-val (if (contains? raw-json "$schema")
                       (get raw-json "$schema")
                       (:$schema raw-json))]
      (when (and has-schema? (not (and (string? schema-val) (not (str/blank? schema-val)))))
        (throw (ex-info "Invalid solon.json configuration:\n- $schema must be a non-blank string"
                        {:type :solon/invalid-config
                         :errors ["$schema must be a non-blank string"]})))
      (-> (m/decode decode-schema raw-json json-transformer)
          (dissoc :$schema)))))

(defn- kw->json-string
  [k]
  (if (namespace k)
    (str (namespace k) "/" (name k))
    (name k)))

(defn- normalize-json-schema-values
  "Convert keyword values (e.g. inside :enum / :const) to namespace-preserving
   strings and enforce Draft 2020-12 :minItems on fixed-arity tuple schemas."
  [x]
  (cond
    (map? x)
    (let [m (reduce-kv (fn [acc k v]
                         (assoc acc k (normalize-json-schema-values v)))
                       {}
                       x)]
      (if (and (vector? (:prefixItems m))
               (false? (:items m))
               (not (contains? m :minItems)))
        (assoc m :minItems (count (:prefixItems m)))
        m))

    (vector? x)
    (mapv normalize-json-schema-values x)

    (keyword? x)
    (kw->json-string x)

    :else x))

(defn json-schema
  "Generate a JSON Schema map (Draft 2020-12) for solon.json."
  []
  (-> (json-schema/transform strict-schema {::json-schema/definitions-path "#/$defs/"})
      ;; :definitions-path only rewrites refs; Draft 2020-12 also renames the container.
      (set/rename-keys {:definitions :$defs})
      (assoc :$schema "https://json-schema.org/draft/2020-12/schema")
      normalize-json-schema-values))

(defn- json-key-str
  [k]
  (cond
    (keyword? k) (kw->json-string k)
    (string? k)  k
    :else        (str k)))

(defn- char-code
  [ch]
  #?(:clj (int ch)
     :cljs (.charCodeAt ch 0)))

(defn- hex4
  [n]
  (let [digits "0123456789abcdef"]
    (str (nth digits (bit-and (unsigned-bit-shift-right n 12) 0xf))
         (nth digits (bit-and (unsigned-bit-shift-right n 8) 0xf))
         (nth digits (bit-and (unsigned-bit-shift-right n 4) 0xf))
         (nth digits (bit-and n 0xf)))))

(defn- encode-json-string
  "Encode a string per RFC 8259 without escaping '/' so output is byte-identical
   across Babashka, JVM Clojure, and ClojureScript."
  [s]
  (let [sb #?(:clj (StringBuilder. (+ (count s) 2))
              :cljs #js ["\""])]
    #?(:clj (.append sb \"))
    (dotimes [i (count s)]
      (let [ch #?(:clj (.charAt ^String s i)
                  :cljs (.charAt s i))
            code (long (char-code ch))
            out (cond
                  (= code 0x22) "\\\""
                  (= code 0x5c) "\\\\"
                  (= code 0x08) "\\b"
                  (= code 0x0c) "\\f"
                  (= code 0x0a) "\\n"
                  (= code 0x0d) "\\r"
                  (= code 0x09) "\\t"
                  (< code 0x20) (str "\\u" (hex4 code))
                  :else ch)]
        #?(:clj (.append sb out)
           :cljs (.push sb out))))
    #?(:clj (do (.append sb \") (.toString sb))
       :cljs (do (.push sb "\"") (.join sb "")))))

(defn- encode-json-primitive
  [x]
  (cond
    (nil? x)     "null"
    (boolean? x) (if x "true" "false")
    (string? x)  (encode-json-string x)
    (keyword? x) (encode-json-string (kw->json-string x))
    (number? x)  (str x)
    :else        (encode-json-string (str x))))

(defn- encode-json-pretty
  [x indent]
  (let [pad (apply str (repeat indent "  "))
        child-pad (apply str (repeat (inc indent) "  "))]
    (cond
      (map? x)
      (if (empty? x)
        "{}"
        (let [entries (sort-by #(json-key-str (key %)) x)
              lines (map (fn [[k v]]
                           (str child-pad
                                (encode-json-string (json-key-str k))
                                ": "
                                (encode-json-pretty v (inc indent))))
                         entries)]
          (str "{\n" (str/join ",\n" lines) "\n" pad "}")))

      (sequential? x)
      (if (empty? x)
        "[]"
        (let [lines (map (fn [v]
                           (str child-pad (encode-json-pretty v (inc indent))))
                         x)]
          (str "[\n" (str/join ",\n" lines) "\n" pad "]")))

      :else
      (encode-json-primitive x))))

(defn json-schema-string
  "Render the Solon JSON Schema as a deterministic, pretty-printed JSON string."
  []
  (encode-json-pretty (json-schema) 0))
