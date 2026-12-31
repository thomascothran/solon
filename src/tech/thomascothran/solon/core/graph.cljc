(ns tech.thomascothran.solon.core.graph
  "Pure call graph built from normalized code facts, and traversal over it.
   Shared by :graph rules and code contexts."
  (:require [tech.thomascothran.solon.core.lang :as lang]))

(defn build-call-graph
  "Build directed symbol-level call graph from normalized :clojure :definitions
   and :var-usages."
  [clojure-facts]
  (let [nodes (reduce (fn [acc d]
                        (if (and (:callable? d) (:symbol d) (not (contains? acc (:symbol d))))
                          (assoc acc (:symbol d)
                                 (cond-> {:node-id (:symbol d)
                                          :path (:path d)
                                          :symbol (:symbol d)
                                          :kind (:kind d)
                                          :private? (:private? d)
                                          :scope :fn
                                          :location (:location d)
                                          :content (:source d)}
                                   (seq (:arglists d)) (assoc :arglists (:arglists d))))
                          acc))
                      {}
                      (:definitions clojure-facts))
        adj (reduce (fn [acc {:keys [path from-ns from-var to-ns to-var langs location]}]
                      (let [lang-hint (or langs path)
                            from-sym (lang/qualified-symbol from-ns from-var lang-hint)
                            to-sym (lang/qualified-symbol to-ns to-var lang-hint)]
                        (if (and from-sym to-sym
                                 (not= from-sym to-sym)
                                 (contains? nodes from-sym)
                                 (contains? nodes to-sym))
                          (update acc from-sym (fnil conj [])
                                  {:to to-sym
                                   :path path
                                   :location location})
                          acc)))
                    {}
                    (:var-usages clojure-facts))
        sorted-adj (into {}
                         (map (fn [[k edges]]
                                [k (->> edges
                                        (sort-by (fn [e] [(:to e)
                                                          (get-in e [:location :line] 0)
                                                          (get-in e [:location :col] 0)]))
                                        vec)]))
                         adj)]
    {:edges-kind :call
     :nodes nodes
     :adj sorted-adj}))

(defn bfs-reachable
  "Deterministic BFS from START-IDS over ADJ ({node -> [{:to ... :location ...}]}).
   Returns {node-id -> {:depth int :path [start ... node-id] :first-edge edge-or-nil}}."
  [adj start-ids max-depth]
  (let [initial-queue (into #?(:clj clojure.lang.PersistentQueue/EMPTY :cljs #queue [])
                            (map (fn [id] {:id id :depth 0 :path [id] :first-edge nil}))
                            (sort (distinct start-ids)))
        initial-visited (into {}
                              (map (fn [id] [id {:depth 0 :path [id] :first-edge nil}]))
                              (sort (distinct start-ids)))]
    (loop [queue initial-queue
           visited initial-visited]
      (if (empty? queue)
        visited
        (let [{:keys [id depth path first-edge]} (peek queue)
              queue' (pop queue)]
          (if (and max-depth (>= depth max-depth))
            (recur queue' visited)
            (let [[q-next v-next]
                  (reduce (fn [[q v] edge]
                            (let [nxt (:to edge)]
                              (if (contains? v nxt)
                                [q v]
                                (let [entry {:depth (inc depth)
                                             :path (conj path nxt)
                                             :first-edge (or first-edge edge)}]
                                  [(conj q (assoc entry :id nxt))
                                   (assoc v nxt entry)]))))
                          [queue' visited]
                          (get adj id []))]
              (recur q-next v-next))))))))

(defn call-index
  "Index normalized CODE facts for looking up what surrounds a function:
   {:callees {symbol [{:to symbol} ...]}
    :callers {symbol [{:to symbol} ...]}
    :definitions {symbol [definition ...]}}.
   One symbol has several definitions when it is overloaded, or defined once per
   reader-conditional branch."
  [code]
  (let [callees (:adj (build-call-graph code))]
    {:callees callees
     :callers (reduce (fn [acc [from to]]
                        (update acc to (fnil conj []) {:to from}))
                      {}
                      (sort (distinct (for [[from edges] callees
                                            {:keys [to]} edges]
                                        [from to]))))
     :definitions (group-by :symbol (filter :callable? (:definitions code)))}))
