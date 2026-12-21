(ns tech.thomascothran.solon.core.config.schema
  "Malli schema for Solon configuration (solon.json / solon.edn), selective JSON
   decoding into canonical Clojure config data, and JSON Schema export."
  (:require [clojure.string :as str]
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

(defn- decode-qualified-symbol
  "Safely decode a JSON string like \"my.ns/fn\" into a qualified Clojure symbol.
   Leaves non-strings or malformed strings unchanged so semantic validation reports
   a clear config error."
  [x]
  (if (and (string? x) (not (str/blank? x)))
    (let [trimmed (str/trim x)
          idx (str/index-of trimmed "/")]
      (if (and idx
               (pos? idx)
               (< (inc idx) (count trimmed))
               (nil? (str/index-of trimmed "/" (inc idx)))
               (not (re-find #"\s" trimmed)))
        (symbol (subs trimmed 0 idx) (subs trimmed (inc idx)))
        x))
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

(defn- map-props
  [closed? extra]
  (cond-> (or extra {})
    closed? (assoc :closed true)))

(defn- build-registry
  "Build the Malli schema registry.
   When STRICT? is true (for JSON Schema export), maps are closed and :multi
   schemas omit lenient default branches so editors flag unknown keys and types.
   When STRICT? is false (for JSON decoding), maps stay open and :multi includes
   lenient defaults so unknown keys/types still decode cleanly for resolve-config
   to report domain-level errors."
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
        context-spec-schema
        (if strict?
          [:or
           [:map (mp {:description "Single repo-relative context file."})
            [:file :string]]
           [:map (mp {:description "Multiple repo-relative context files (glob vector or named map)."})
            [:files [:or [:vector :string] [:map-of :keyword :string]]]]
           [:map (mp {:description "Inline context text."})
            [:text :string]]]
          [:map
           [:file {:optional true} :string]
           [:files {:optional true} [:or [:vector :string] [:map-of :keyword :string]]]
           [:text {:optional true} :string]])
        question-branches
        [[:noul [:map (mp {:description "Binary probability (noul) question."})
                 [:type [:= :noul]]
                 [:ask :string]
                 [:warn {:optional true} "ComparisonPred"]
                 [:fail {:optional true} "ComparisonPred"]
                 [:message {:optional true} :string]]]
         [:score [:map (mp {:description "Ordinal rubric score question (1..N levels)."})
                  [:type [:= :score]]
                  [:ask :string]
                  [:levels [:vector :string]]
                  [:warn {:optional true} "ScorePred"]
                  [:fail {:optional true} "ScorePred"]
                  [:message {:optional true} :string]]]
         [:choice [:map (mp {:description "Categorical choice question."})
                   [:type [:= :choice]]
                   [:ask :string]
                   [:options (if strict?
                               [:or :keyword [:map-of :keyword :string] [:vector :keyword]]
                               [:or :keyword [:map-of :keyword :any] [:vector :keyword]])]
                   [:warn {:optional true} "ChoicePred"]
                   [:fail {:optional true} "ChoicePred"]
                   [:message {:optional true} :string]]]]
        check-branches
        [[:forbid-requires [:map (mp {:description "Deterministic check forbidding matching imports/requires."})
                            [:type [:= :forbid-requires]]
                            [:forbid-ns {:optional true} [:vector :string]]
                            [:forbid-files {:optional true} [:vector :string]]
                            [:allow-ns {:optional true} [:vector :string]]
                            [:allow-files {:optional true} [:vector :string]]]]
         [:module-encapsulation [:map (mp {:description "Deterministic check enforcing vertical-slice / module boundaries."})
                                 [:type [:= :module-encapsulation]]
                                 [:module-pattern :string]
                                 [:public {:optional true} [:vector :string]]
                                 [:allow-facade {:optional true} :boolean]
                                 [:allow-same-module {:optional true} :boolean]
                                 [:allow-from {:optional true} [:vector :string]]
                                 [:allow-ns {:optional true} [:vector :string]]]]
         [:forbid-var-usages [:map (mp {:description "Deterministic check forbidding calls/references to matching symbols."})
                              [:type [:= :forbid-var-usages]]
                              [:forbid [:vector :string]]
                              [:allow {:optional true} [:vector :string]]]]
         [:forbid-patterns [:map (mp {:description "Deterministic regex pattern check."})
                            [:type [:= :forbid-patterns]]
                            [:forbid [:vector :string]]
                            [:allow {:optional true} [:vector :string]]]]]
        plugin-config-schema
        [:map-of {:decode/json keywordize-keys-deep
                  :json-schema {:type "object" :additionalProperties true}}
         :keyword :any]]
    {"CompareOp"
     [:enum :>= :> :<= :< := :!=]

     "ComparisonPred"
     [:tuple "CompareOp" number?]

     "QualifiedSymbol"
     [:qualified-symbol {:decode/json decode-qualified-symbol
                         :json-schema {:type "string"
                                       :pattern "^[^/\\s]+/[^/\\s]+$"
                                       :description "Clojure namespace-qualified symbol (e.g. my.ns/fn-name)."}}]

     "ScorePred"
     [:or
      "ComparisonPred"
      [:map (mp)
       [:score {:optional true} "ComparisonPred"]
       [:confidence {:optional true} "ComparisonPred"]]]

     "ChoicePred"
     [:map (mp)
      [:is {:optional true} :keyword]
      [:not {:optional true} :keyword]
      [:in {:optional true} [:set :keyword]]
      [:p {:optional true} "ComparisonPred"]
      [:confidence {:optional true} "ComparisonPred"]]

     "VerdictExpr"
     [:or
      [:tuple [:= :not] [:ref "VerdictExpr"]]
      [:and {:json-schema {:type "array"
                           :prefixItems [{:const "and"}]
                           :items {:$ref "#/definitions/VerdictExpr"}
                           :minItems 2}}
       vector?
       [:cat [:= :and] [:+ [:schema [:ref "VerdictExpr"]]]]]
      [:and {:json-schema {:type "array"
                           :prefixItems [{:const "or"}]
                           :items {:$ref "#/definitions/VerdictExpr"}
                           :minItems 2}}
       vector?
       [:cat [:= :or] [:+ [:schema [:ref "VerdictExpr"]]]]]
      [:tuple "CompareOp" :keyword number?]
      [:tuple [:= :choice] :keyword "ChoicePred"]
      [:tuple [:= :score] :keyword "ScorePred"]]

     "ContextSpec"
     context-spec-schema

     "Question"
     (into [:multi {:dispatch dispatch-type}]
           (cond-> question-branches
             (not strict?) (conj [::m/default [:map [:type :keyword]]])))

     "Check"
     (into [:multi {:dispatch dispatch-type}]
           (cond-> check-branches
             (not strict?) (conj [::m/default [:map [:type :keyword]]])))

     "Graph"
     [:map (mp {:description "Transitive require/call-graph specification for hybrid rules."})
      [:edges {:optional true} graph-edges-schema]
      [:leaves {:optional true} [:vector :string]]
      [:include-self {:optional true} :boolean]
      [:max-depth {:optional true} :int]
      [:propagate {:optional true} graph-propagate-schema]]

     "DeterministicRule"
     [:map (mp {:description "Deterministic static check rule (no decision-model calls)."})
      [:id :keyword]
      [:files [:vector :string]]
      [:scope {:optional true} scope-schema]
      [:severity {:optional true} severity-schema]
      [:calls {:optional true} [:vector :string]]
      [:names {:optional true} [:vector :string]]
      [:check "Check"]
      [:message {:optional true} :string]]

     "SemanticRule"
     [:map (mp {:description "Semantic or hybrid graph rule evaluated with typed decision-model questions."})
      [:id :keyword]
      [:files [:vector :string]]
      [:scope {:optional true} scope-schema]
      [:calls {:optional true} [:vector :string]]
      [:names {:optional true} [:vector :string]]
      [:context {:optional true} [:or
                                  [:vector :keyword]
                                  [:map-of :keyword [:or :keyword "ContextSpec"]]]]
      [:graph {:optional true} "Graph"]
      [:questions [:map-of :keyword "Question"]]
      [:verdict {:optional true} [:map (mp)
                                  [:warn {:optional true} "VerdictExpr"]
                                  [:fail {:optional true} "VerdictExpr"]]]
      [:message {:optional true} :string]]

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
      [:dir {:optional true} :string]]

     "Plugin"
     [:map (mp {:description "Custom Pavlov bthread plugin."})
      [:id :keyword]
      [:bthread "QualifiedSymbol"]
      [:await {:optional true} :boolean]
      [:capabilities {:optional true} [:set :keyword]]
      [:config {:optional true} plugin-config-schema]]

     "Policy"
     [:or
      "QualifiedSymbol"
      [:map (mp {:description "Custom policy router with optional configuration."})
       [:router "QualifiedSymbol"]
       [:config {:optional true} plugin-config-schema]]]

     "Config"
     [:map (mp {:title "Solon Configuration"
                :description "Declarative Solon codebase policy configuration (solon.json / solon.edn)."})
      [:$schema {:optional true
                 :description "Optional JSON Schema URI for editor validation."} :string]
      [:ignore {:optional true} [:vector :string]]
      [:provider {:optional true} "Provider"]
      [:cache {:optional true} "Cache"]
      [:catalogs {:optional true}
       (if strict?
         [:map-of :keyword [:map-of :keyword :string]]
         [:map-of :keyword [:map-of :keyword :any]])]
      [:contexts {:optional true} [:map-of :keyword "ContextSpec"]]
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
  (-> (json-schema/transform strict-schema)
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
