(ns tech.thomascothran.solon.context
  "Code context: what a rule shows the decision model besides the code it checks.

   A context is configured as a map with a :type, under :contexts or directly in
   a rule's :context. Each :type is a method of the two multimethods here, so
   any project can add its own. For a namespaced :type such as
   :my.app.solon/billing-callees, Solon loads the namespace my.app.solon.

   Solon's own types are :callees, :callers, and :ns-form."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.facts.common :as common]
            [tech.thomascothran.solon.core.graph :as graph]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

(defmulti build-context
  "Return the data the model should see for one target.

   SPEC is the context's configuration map, with whatever keys it was given.
   The second argument is a map of:
   - :target   what is being checked: {:path :scope :symbol :kind :arglists ...}
   - :content  its source, or its docstring for a :docstring rule
   - :facts    {:files [{:path :content} ...]
                :code {:namespaces :requires :definitions :var-usages :errors}
                :call-index (delay {:callees :callers :definitions})}
               :code only covers what the rules' capabilities asked for.

   Return plain data: maps, vectors, sets, sequences, strings, numbers,
   booleans, keywords, symbols, or nil. Return the same data for the same input,
   in the same order, and leave out line and column numbers: the result is part
   of the cache key. Throw to fail the check without calling the model."
  (fn [spec _input] (:type spec)))

(defmulti required-capabilities
  "Return the set of extractor capabilities the context SPEC needs, such as
   #{:clojure/symbols}. Including :clojure/graph makes Solon analyze the whole
   repository, in every supported language, instead of only the matched files."
  :type)

(defmethod required-capabilities :default [_] #{})

(def ^:private call-graph-capabilities
  #{:clojure/graph :clojure/symbols :clojure/var-usages})

(defn- code-facts!
  [{:keys [type]} {:keys [code]}]
  (or code
      (throw (ex-info (str type " needs code facts, but none were extracted")
                      {:type :solon/context-error}))))

(defn- describe-definition
  [{:keys [path symbol arglists doc source]}]
  (cond-> {:path path
           :symbol symbol
           :source source}
    (seq arglists) (assoc :arglists (vec arglists))
    (some? doc)    (assoc :doc doc)))

(defn- related-functions
  "The functions within :hops of the target in DIRECTION (:callees or :callers),
   nearest first and then by symbol."
  [direction {:keys [type hops] :or {hops 1} :as spec} {:keys [target facts]}]
  (when-not (and (integer? hops) (pos? hops))
    (throw (ex-info (str type " :hops must be a positive integer (got " (pr-str hops) ")")
                    {:type :solon/context-error})))
  (when-not (:symbol target)
    (throw (ex-info (str type " needs a rule that checks functions, such as :scope :fn")
                    {:type :solon/context-error})))
  (let [code (code-facts! spec facts)
        index (if-let [shared (:call-index facts)]
                @shared
                (graph/call-index code))]
    (->> (graph/bfs-reachable (get index direction) [(:symbol target)] hops)
         (remove (fn [[_ {:keys [depth]}]] (zero? depth)))
         (sort-by (fn [[sym {:keys [depth]}]] [depth sym]))
         (mapcat (fn [[sym _]] (get-in index [:definitions sym])))
         (mapv describe-definition))))

(defmethod required-capabilities :callees [_] call-graph-capabilities)
(defmethod build-context :callees
  [spec input]
  (related-functions :callees spec input))

(defmethod required-capabilities :callers [_] call-graph-capabilities)
(defmethod build-context :callers
  [spec input]
  (related-functions :callers spec input))

(defmethod required-capabilities :ns-form [_] #{:clojure/symbols})
(defmethod build-context :ns-form
  [spec {:keys [target facts]}]
  (let [{:keys [path symbol]} target]
    (when-not (lang/lang-file? :clojure path)
      (throw (ex-info (str ":ns-form only works on Clojure files (got " path ")")
                      {:type :solon/context-error})))
    (let [in-file (filter #(= path (:path %)) (:namespaces (code-facts! spec facts)))
          own (filter #(or (= symbol (:ns %))
                           (str/starts-with? (str symbol) (str (:ns %) "/")))
                      in-file)
          content (some #(when (= path (selector/normalize-path (:path %))) (:content %))
                        (:files facts))]
      (not-empty
       (str/join "\n\n" (keep #(common/slice-source content (:location %))
                              (or (seq own) in-file)))))))
