(ns tech.thomascothran.solon.core.rules
  "Pure, portable evaluation of deterministic architecture rules
   (:forbid-requires, :module-encapsulation, :forbid-var-usages) and hybrid
   transitive graph rule planning + deterministic reachability propagation."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.selector :as selector]))

;; ---------------------------------------------------------------------------
;; Namespace, var, and module-path pattern matching
;; ---------------------------------------------------------------------------

(defn- escape-regex-char
  [ch]
  (if (contains? #{\. \+ \( \) \| \^ \$ \{ \} \[ \] \\} ch)
    (str "\\" ch)
    (str ch)))

(defn- segment-glob->regex
  "Convert a single-segment wildcard string (* and ?) into a compiled anchored regex."
  [pat]
  (let [n (count pat)]
    (loop [i 0
           sb "^"]
      (if (>= i n)
        (re-pattern (str sb "$"))
        (let [ch (nth pat i)]
          (case ch
            \* (recur (inc i) (str sb ".*"))
            \? (recur (inc i) (str sb "."))
            (recur (inc i) (str sb (escape-regex-char ch)))))))))

(defn- segment-matches?
  [seg pat]
  (cond
    (= pat "*") true
    (not (or (str/includes? pat "*") (str/includes? pat "?"))) (= seg pat)
    :else (boolean (re-matches (segment-glob->regex pat) seg))))

(defn- match-segments?
  "Match vector of string segments against pattern segments where '**' matches
   zero or more segments."
  [segs pats]
  (let [n (count segs)
        m (count pats)]
    (letfn [(step [i j]
              (cond
                (and (= i n) (= j m)) true
                (= j m) false
                (= "**" (nth pats j))
                (or (step i (inc j))
                    (and (< i n) (step (inc i) j)))
                (= i n) false
                (segment-matches? (nth segs i) (nth pats j))
                (step (inc i) (inc j))
                :else false))]
      (step 0 0))))

(defn ns-matches-pattern?
  "Return true when namespace string NS-STR matches dot-delimited glob PATTERN.
   Supports '*' (single segment / intra-segment wildcard) and '**' (zero or
   more dot segments)."
  [ns-str pattern]
  (when (and (string? ns-str) (string? pattern)
             (not (str/blank? ns-str)) (not (str/blank? pattern)))
    (match-segments? (str/split ns-str #"\.")
                     (str/split (str/trim pattern) #"\."))))

(defn var-matches-pattern?
  "Return true when qualified var string 'ns/name' matches PATTERN.
   If PATTERN contains '/', matches ns via ns-matches-pattern? and var name
   via segment glob; otherwise matches the namespace portion via ns-matches-pattern?."
  [var-str pattern]
  (when (and (string? var-str) (string? pattern)
             (not (str/blank? var-str)) (not (str/blank? pattern)))
    (let [trimmed (str/trim pattern)
          slash-v (str/index-of var-str "/")
          v-ns (if slash-v (subs var-str 0 slash-v) var-str)
          v-name (when slash-v (subs var-str (inc slash-v)))
          slash-p (str/index-of trimmed "/")]
      (if slash-p
        (let [p-ns (subs trimmed 0 slash-p)
              p-name (subs trimmed (inc slash-p))]
          (and (ns-matches-pattern? v-ns p-ns)
               (some? v-name)
               (or (= p-name "**")
                   (segment-matches? v-name p-name))))
        (ns-matches-pattern? v-ns trimmed)))))

(defn- path-prefix-glob->regex
  "Convert a normalized directory prefix glob (e.g. 'src/**/domain') to a regex fragment."
  [glob]
  (let [n (count glob)]
    (loop [i 0
           sb ""]
      (if (>= i n)
        sb
        (let [ch (nth glob i)]
          (cond
            (and (= ch \*)
                 (< (+ i 2) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \/))
            (recur (+ i 3) (str sb "(?:.*/)?"))

            (and (= ch \/)
                 (< (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*)
                 (= (nth glob (+ i 3)) \/))
            (recur (+ i 4) (str sb "(?:/|/.+/)"))

            (and (= ch \/)
                 (= (+ i 3) n)
                 (= (nth glob (inc i)) \*)
                 (= (nth glob (+ i 2)) \*))
            (recur (+ i 3) (str sb "/.*"))

            (and (= ch \*)
                 (< (inc i) n)
                 (= (nth glob (inc i)) \*))
            (recur (+ i 2) (str sb ".*"))

            (= ch \*)
            (recur (inc i) (str sb "[^/]*"))

            (= ch \?)
            (recur (inc i) (str sb "[^/]"))

            :else
            (recur (inc i) (str sb (escape-regex-char ch)))))))))

(defn parse-module-path
  "Given a :module-pattern ending with '/*' (e.g. 'src/**/domain/*') and a
   repo-relative file PATH, return {:module <name> :subpath <rel-or-nil> :facade? <bool>}
   or nil if PATH is not part of any module under MODULE-PATTERN."
  [module-pattern path]
  (when (and (string? module-pattern) (string? path))
    (let [norm-pat (selector/normalize-path module-pattern)
          norm-path (selector/normalize-path path)]
      (when (str/ends-with? norm-pat "/*")
        (let [prefix (subs norm-pat 0 (- (count norm-pat) 2))
              prefix-re (if (str/blank? prefix)
                          ""
                          (str (path-prefix-glob->regex prefix) "/"))
              re (re-pattern (str "^" prefix-re "([^/]+)(?:/(.*)|\\.(?:clj|cljs|cljc|bb))$"))]
          (when-let [m (re-matches re norm-path)]
            (let [mod-name (nth m 1)
                  subpath (nth m 2)]
              {:module mod-name
               :subpath subpath
               :facade? (nil? subpath)})))))))

;; ---------------------------------------------------------------------------
;; Deterministic Rules
;; ---------------------------------------------------------------------------

(defn deterministic-rule?
  [rule]
  (or (= :deterministic (:kind rule))
      (some? (:check rule))))

(defn graph-rule?
  [rule]
  (or (= :graph (:kind rule))
      (some? (:graph rule))))

(defn- build-ns->paths
  [clojure-facts]
  (reduce (fn [acc {:keys [ns path]}]
            (if (and ns path)
              (update acc ns (fnil conj []) (selector/normalize-path path))
              acc))
          {}
          (:namespaces clojure-facts)))

(defn- matches-any-file-patterns?
  [patterns path]
  (when (seq patterns)
    (selector/matches-compiled? (selector/compile-patterns patterns) path)))

(defn- evaluate-forbid-requires
  [rule clojure-facts matched-paths ns->paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        forbid-ns (:forbid-ns check)
        allow-ns (:allow-ns check)
        forbid-files (:forbid-files check)
        allow-files (:allow-files check)
        matched-set (set matched-paths)]
    (->> (:requires clojure-facts)
         (filter #(contains? matched-set (:path %)))
         (keep (fn [{:keys [path from to location]}]
                 (let [target-paths (get ns->paths to [])
                       ns-forbidden? (and (seq forbid-ns)
                                          (some #(ns-matches-pattern? to %) forbid-ns))
                       ns-allowed? (and (seq allow-ns)
                                        (some #(ns-matches-pattern? to %) allow-ns))
                       forbidden-target-path (when (seq forbid-files)
                                               (first (filter #(and (matches-any-file-patterns? forbid-files %)
                                                                    (not (matches-any-file-patterns? allow-files %)))
                                                              target-paths)))
                       violated? (or (and ns-forbidden? (not ns-allowed?))
                                     (some? forbidden-target-path))]
                   (when violated?
                     {:rule-id rule-id
                      :question-id nil
                      :check-type :forbid-requires
                      :target (cond-> {:path path
                                       :scope :file
                                       :location location}
                                from (assoc :symbol from))
                      :severity severity
                      :predicate check
                      :evidence (cond-> {:from from :to to}
                                  forbidden-target-path (assoc :to-path forbidden-target-path))
                      :message (or (:message rule)
                                   (str "Forbidden require: " (or from path) " requires " to "."))}))))
         vec)))

(defn- evaluate-module-encapsulation
  [rule clojure-facts caller-paths ns->paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        mod-pattern (:module-pattern check)
        public-patterns (:public check)
        allow-facade? (if (contains? check :allow-facade?) (:allow-facade? check) true)
        allow-same-module? (if (contains? check :allow-same-module?) (:allow-same-module? check) true)
        allow-from (:allow-from check)
        allow-ns (:allow-ns check)
        caller-set (set caller-paths)]
    (->> (:requires clojure-facts)
         (filter #(contains? caller-set (:path %)))
         (remove #(matches-any-file-patterns? allow-from (:path %)))
         (mapcat
          (fn [{:keys [path from to location]}]
            (let [caller-mod (:module (parse-module-path mod-pattern path))
                  target-paths (get ns->paths to [])]
              (keep
               (fn [target-path]
                 (when-let [{:keys [module subpath facade?]} (parse-module-path mod-pattern target-path)]
                   (let [public? (or (and allow-facade? facade?)
                                     (and subpath (matches-any-file-patterns? public-patterns subpath))
                                     (and (seq allow-ns) (some #(ns-matches-pattern? to %) allow-ns)))
                         same-mod? (and allow-same-module? (= caller-mod module))]
                     (when (and (not public?) (not same-mod?))
                       {:rule-id rule-id
                        :question-id nil
                        :check-type :module-encapsulation
                        :target (cond-> {:path path
                                         :scope :file
                                         :location location}
                                  from (assoc :symbol from))
                        :severity severity
                        :predicate check
                        :evidence {:from from
                                   :to to
                                   :to-path target-path
                                   :module module
                                   :caller-module caller-mod}
                        :message (or (:message rule)
                                     (str "Module encapsulation violation: "
                                          (or from path) " requires private namespace "
                                          to " inside module '" module "'."))}))))
               target-paths))))
         vec)))

(defn- evaluate-forbid-var-usages
  [rule clojure-facts matched-paths]
  (let [check (:check rule)
        rule-id (:id rule)
        severity (or (:severity rule) :fail)
        forbid (:forbid check)
        allow (:allow check)
        matched-set (set matched-paths)]
    (->> (:var-usages clojure-facts)
         (filter #(contains? matched-set (:path %)))
         (keep (fn [{:keys [path from-ns from-var to-ns to-var location]}]
                 (when (and to-ns to-var)
                   (let [target-var (str to-ns "/" to-var)
                         caller-sym (cond
                                      (and from-ns from-var) (str from-ns "/" from-var)
                                      from-ns from-ns
                                      :else nil)
                         forbidden? (some #(var-matches-pattern? target-var %) forbid)
                         allowed? (and (seq allow) (some #(var-matches-pattern? target-var %) allow))]
                     (when (and forbidden? (not allowed?))
                       {:rule-id rule-id
                        :question-id nil
                        :check-type :forbid-var-usages
                        :target (cond-> {:path path
                                         :scope :file
                                         :location location}
                                  caller-sym (assoc :symbol caller-sym))
                        :severity severity
                        :predicate check
                        :evidence (cond-> {:to target-var}
                                    caller-sym (assoc :from caller-sym))
                        :message (or (:message rule)
                                     (str "Forbidden var usage: "
                                          (or caller-sym path) " calls " target-var "."))})))))
         vec)))

(defn evaluate-deterministic-rule
  "Evaluate a single deterministic rule purely against normalized FACTS
   ({:files :all-files :clojure}). Returns evaluation unit specs ready to be
   emitted by deterministic unit bthreads (zero decision-model calls)."
  [rule {:keys [files all-files clojure]}]
  (let [rule-id (:id rule)
        check (:check rule)
        affected-paths (->> files (map (comp selector/normalize-path :path)) distinct sort vec)
        full-paths (if (seq all-files)
                     (->> all-files (map (comp selector/normalize-path :path)) distinct sort vec)
                     affected-paths)
        matched-affected (vec (filter facts/clojure-file?
                                      (selector/select-files (:files rule) affected-paths)))
        ns->paths (build-ns->paths clojure)
        ;; For :module-encapsulation in Git diff mode, also inspect callers in full-paths
        ;; that require a namespace defined in an affected file (catches moving a file private).
        extra-encap-callers
        (when (and (= :module-encapsulation (:type check))
                   (seq all-files)
                   (not= affected-paths full-paths))
          (let [affected-set (set affected-paths)
                affected-ns (set (keep (fn [{:keys [path ns]}]
                                         (when (contains? affected-set path) ns))
                                       (:namespaces clojure)))
                matched-all-set (set (filter facts/clojure-file?
                                             (selector/select-files (:files rule) full-paths)))]
            (->> (:requires clojure)
                 (keep (fn [{:keys [path to]}]
                         (when (and (contains? affected-ns to)
                                    (contains? matched-all-set path))
                           path)))
                 distinct)))
        target-paths (vec (sort (distinct (concat matched-affected extra-encap-callers))))
        errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors clojure))
        valid-paths (vec (remove #(contains? errors-by-path %) target-paths))
        findings (case (:type check)
                   :forbid-requires
                   (evaluate-forbid-requires rule clojure valid-paths ns->paths)

                   :module-encapsulation
                   (evaluate-module-encapsulation rule clojure valid-paths ns->paths)

                   :forbid-var-usages
                   (evaluate-forbid-var-usages rule clojure valid-paths)

                   [])
        findings-by-path (group-by #(get-in % [:target :path]) findings)]
    (vec
     (for [p target-paths]
       (if-let [err (get errors-by-path p)]
         (let [target (cond-> {:path p :scope :file}
                        (:location err) (assoc :location (:location err)))]
           {:unit-id [rule-id p]
            :rule rule
            :target target
            :deterministic? true
            :extraction-error (assoc err :rule-id rule-id :target target)})
         {:unit-id [rule-id p]
          :rule rule
          :target {:path p :scope :file}
          :deterministic? true
          :findings (vec (get findings-by-path p []))})))))

(defn resolve-deterministic-units
  "Expand all deterministic rules in RULES against normalized FACTS."
  [rules facts]
  (vec (mapcat #(evaluate-deterministic-rule % facts)
               (filter deterministic-rule? rules))))

;; ---------------------------------------------------------------------------
;; Hybrid Transitive Graph Rules (Graph Construction, Planning & Propagation)
;; ---------------------------------------------------------------------------

(defn build-require-graph
  "Build directed namespace/file require graph from normalized :clojure facts
   and source file maps."
  [clojure-facts source-files]
  (let [content-by-path (into {}
                              (map (fn [f] [(selector/normalize-path (:path f)) (:content f)]))
                              source-files)
        ns-by-path (reduce (fn [acc {:keys [path ns location]}]
                             (let [p (selector/normalize-path path)]
                               (if (contains? acc p)
                                 acc
                                 (assoc acc p {:ns ns :location location}))))
                           {}
                           (:namespaces clojure-facts))
        ns->paths (build-ns->paths clojure-facts)
        nodes (reduce (fn [acc [p content]]
                        (if (facts/clojure-file? p)
                          (let [{:keys [ns location]} (get ns-by-path p)]
                            (assoc acc p (cond-> {:node-id p
                                                  :path p
                                                  :scope :file
                                                  :content content}
                                           ns (assoc :ns ns :symbol ns)
                                           location (assoc :location location))))
                          acc))
                      {}
                      content-by-path)
        adj (reduce (fn [acc {:keys [path from to location]}]
                      (let [from-path (selector/normalize-path path)
                            to-paths (get ns->paths to [])]
                        (if-not (contains? nodes from-path)
                          acc
                          (reduce (fn [a to-path]
                                    (if (and (contains? nodes to-path)
                                             (not= from-path to-path))
                                      (update a from-path (fnil conj [])
                                              {:to to-path
                                               :from-ns from
                                               :to-ns to
                                               :location location})
                                      a))
                                  acc
                                  to-paths))))
                    {}
                    (:requires clojure-facts))
        sorted-adj (into {}
                         (map (fn [[k edges]]
                                [k (->> edges
                                        (sort-by (fn [e] [(:to e)
                                                          (get-in e [:location :line] 0)
                                                          (get-in e [:location :col] 0)]))
                                        vec)]))
                         adj)]
    {:edges-kind :require
     :nodes nodes
     :adj sorted-adj}))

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
        adj (reduce (fn [acc {:keys [path from-ns from-var to-ns to-var location]}]
                      (let [from-sym (when (and from-ns from-var) (str from-ns "/" from-var))
                            to-sym (when (and to-ns to-var) (str to-ns "/" to-var))]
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

(defn- node-label
  [nodes node-id]
  (let [n (get nodes node-id)]
    (or (:symbol n) (:ns n) (:path n) (str node-id))))

(defn- node->target
  [node scope]
  (cond-> {:path (:path node)
           :scope scope}
    (:symbol node)   (assoc :symbol (:symbol node))
    (:kind node)     (assoc :kind (:kind node))
    (:arglists node) (assoc :arglists (:arglists node))
    (:location node) (assoc :location (:location node))))

(defn plan-graph-rule
  "Plan a hybrid transitive :graph rule against normalized FACTS
   ({:files :all-files :contexts :clojure :changed-lines}).

   Returns a plan map with:
   - :rule, :graph, :roots (in-scope protected root node-ids)
   - :leaf-units (declarative units for leaf classification with :suppress-findings? true)
   - :error-units (fail-closed parse-error units for broken files)
   - :summary-unit-id ([rule-id :graph-propagation])"
  [rule {:keys [files all-files contexts clojure changed-lines]}]
  (let [rule-id (:id rule)
        graph-spec (:graph rule)
        edges-kind (or (:edges graph-spec) :require)
        include-self? (if (contains? graph-spec :include-self?) (:include-self? graph-spec) true)
        max-depth (:max-depth graph-spec)
        leaves-patterns (:leaves graph-spec)
        source-files (if (seq all-files) all-files files)
        graph (if (= edges-kind :call)
                (build-call-graph clojure)
                (build-require-graph clojure source-files))
        nodes (:nodes graph)
        adj (:adj graph)
        all-paths (->> source-files (map (comp selector/normalize-path :path)) distinct sort vec)
        affected-paths (->> files (map (comp selector/normalize-path :path)) distinct sort vec)
        git-scoped? (or (some? changed-lines)
                        (and (seq all-files) (not= affected-paths all-paths)))
        changed-by-path (when (map? changed-lines)
                          (into {} (map (fn [[p v]] [(selector/normalize-path p) v])) changed-lines))
        matched-root-paths (set (filter facts/clojure-file?
                                        (selector/select-files (:files rule) all-paths)))
        all-root-ids
        (if (= edges-kind :call)
          (->> (vals nodes)
               (filter #(contains? matched-root-paths (:path %)))
               (filter #(or (= :fn (:scope rule)) (not (:private? %))))
               (map :node-id)
               sort
               vec)
          (->> matched-root-paths
               (filter #(contains? nodes %))
               sort
               vec))
        changed-node-ids
        (when git-scoped?
          (let [affected-set (set affected-paths)]
            (if (= edges-kind :call)
              (set (keep (fn [[nid n]]
                           (when (and (contains? affected-set (:path n))
                                      (facts/location-overlaps-changed-lines?
                                       (:location n)
                                       (when changed-by-path (get changed-by-path (:path n)))))
                             nid))
                         nodes))
              (set (filter #(contains? nodes %) affected-paths)))))
        in-scope-roots
        (if-not git-scoped?
          all-root-ids
          (->> all-root-ids
               (filter (fn [root-id]
                         (or (contains? changed-node-ids root-id)
                             (let [reach (bfs-reachable adj [root-id] max-depth)]
                               (boolean (some #(contains? changed-node-ids %) (keys reach)))))))
               vec))
        ;; Collect union of reachable nodes across all in-scope roots
        reachable-entries
        (reduce (fn [acc root-id]
                  (let [reach (bfs-reachable adj [root-id] max-depth)]
                    (reduce-kv (fn [a nid {:keys [depth]}]
                                 (if (and (zero? depth) (not include-self?))
                                   a
                                   (conj a nid)))
                               acc
                               reach)))
                #{}
                in-scope-roots)
        leaf-node-ids
        (->> reachable-entries
             (filter (fn [nid]
                       (let [p (:path (get nodes nid))]
                         (or (empty? leaves-patterns)
                             (matches-any-file-patterns? leaves-patterns p)))))
             sort
             vec)
        rule-context (when (seq leaf-node-ids)
                       (config/resolve-rule-context rule (or contexts {})))
        leaf-scope (if (= edges-kind :call) :fn :file)
        leaf-rule (assoc rule :scope leaf-scope)
        leaf-units
        (vec
         (for [nid leaf-node-ids
               :let [node (get nodes nid)]]
           (cond-> {:unit-id [rule-id :leaf nid]
                    :rule leaf-rule
                    :target (node->target node leaf-scope)
                    :content (or (:content node) "")
                    :suppress-findings? true
                    :leaf-node-id nid}
             (some? rule-context) (assoc :context rule-context))))
        ;; Fail closed on parse errors in matched roots or affected Clojure files
        errors-by-path (into {} (map (fn [e] [(:path e) e])) (:errors clojure))
        error-paths (sort (distinct (filter #(contains? errors-by-path %)
                                            (concat matched-root-paths affected-paths))))
        error-units
        (vec
         (for [p error-paths
               :let [err (get errors-by-path p)
                     target (cond-> {:path p :scope (:scope rule)}
                              (:location err) (assoc :location (:location err)))]]
           {:unit-id [rule-id :parse-error p]
            :rule rule
            :target target
            :extraction-error (assoc err :rule-id rule-id :target target)}))]
    {:rule rule
     :graph graph
     :roots in-scope-roots
     :leaf-units leaf-units
     :error-units error-units
     :summary-unit-id [rule-id :graph-propagation]}))

(defn- worst-severity
  [findings propagate-mode]
  (let [sevs (set (map :severity findings))]
    (cond
      (contains? sevs :fail) :fail
      (and (= :all propagate-mode) (contains? sevs :warn)) :warn
      :else nil)))

(defn propagate-graph-rule
  "Deterministically propagate tainted leaf classifications through the planned
   dependency graph back to in-scope protected roots.
   LEAF-RESULTS is {leaf-node-id -> {:findings [...] :answers {...}}}."
  [{:keys [rule graph roots]} leaf-results]
  (let [rule-id (:id rule)
        graph-spec (:graph rule)
        include-self? (if (contains? graph-spec :include-self?) (:include-self? graph-spec) true)
        max-depth (:max-depth graph-spec)
        propagate-mode (or (:propagate graph-spec) :all)
        nodes (:nodes graph)
        adj (:adj graph)
        tainted (reduce-kv
                 (fn [acc nid {:keys [findings answers]}]
                   (if-let [sev (worst-severity findings propagate-mode)]
                     (assoc acc nid {:severity sev
                                     :findings findings
                                     :answers answers})
                     acc))
                 {}
                 leaf-results)
        findings
        (mapcat
         (fn [root-id]
           (let [root-node (get nodes root-id)
                 reach (bfs-reachable adj [root-id] max-depth)]
             (->> reach
                  (keep (fn [[target-nid {:keys [depth path first-edge]}]]
                          (when-let [taint (get tainted target-nid)]
                            (when (or include-self? (pos? depth))
                              (let [trace (mapv #(node-label nodes %) path)
                                    leaf-node (get nodes target-nid)
                                    base-target (node->target root-node (:scope rule))
                                    eff-loc (or (when (pos? depth) (:location first-edge))
                                                (:location root-node))
                                    target (cond-> base-target
                                             eff-loc (assoc :location eff-loc))
                                    leaf-finding (first (sort-by #(if (= :fail (:severity %)) 0 1)
                                                                 (:findings taint)))
                                    sev (:severity taint)]
                                {:rule-id rule-id
                                 :question-id nil
                                 :graph-rule? true
                                 :target target
                                 :severity sev
                                 :trace trace
                                 :predicate (or (:predicate leaf-finding) graph-spec)
                                 :answers (:answers taint)
                                 :leaf (cond-> {:path (:path leaf-node)
                                                :node-id target-nid
                                                :severity sev}
                                         (:symbol leaf-node) (assoc :symbol (:symbol leaf-node)))
                                 :message (or (:message rule)
                                              (str "Transitive dependency violation ("
                                                   (str/join " -> " trace) ")."))})))))
                  (sort-by (fn [f]
                             [(if (= :fail (:severity f)) 0 1)
                              (count (:trace f))
                              (:trace f)])))))
         roots)]
    (vec findings)))
