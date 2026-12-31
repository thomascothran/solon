(ns tech.thomascothran.solon.core.engine.graph-rule
  "Compiles a planned hybrid transitive graph rule into Pavlov bthreads:
   standard declarative leaf-classification bthreads plus a linear deterministic
   graph-propagator bthread that awaits leaf settlement, asks the :barrier
   :question (if there is one) about the functions or files leading to a violating
   leaf, and emits transitive boundary findings with shortest dependency traces."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.engine.model-batch :as model-batch]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.rules :as rules]))

(def ^:private await-unit-bid
  {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
   :hot true})

(defn- await-units
  "STATE set to collect the outcomes of the units in UID->NODE-ID."
  [state uid->node-id]
  (assoc state :pending uid->node-id :results {}))

(defn- record-outcome
  "Record EVENT if it settles a pending unit. Only an evaluated unit has a result."
  [{:keys [pending] :as state} {:keys [type unit-id findings answers]}]
  (if-let [node-id (get pending unit-id)]
    (cond-> (update state :pending dissoc unit-id)
      (= :solon/unit-evaluated type)
      (assoc-in [:results node-id] {:findings (vec (or findings []))
                                    :answers answers}))
    state))

(defn- summary-event
  [{:keys [rule summary-unit-id]} summary-target findings]
  {:type :solon/unit-evaluated
   :unit-id summary-unit-id
   :rule-id (:id rule)
   :target summary-target
   :cached? false
   :graph-propagation? true
   :findings findings})

(defn- collect-leaves
  "Step: once every leaf settles, add the barrier units, or propagate at once when
   there is nothing to ask. The collector must know about the added units before
   any of them can settle, so they are announced here and spawned in the next step."
  [{:keys [event state]}]
  (let [{:keys [plan summary-target pending results] :as state} (record-outcome state event)]
    (if (seq pending)
      {:bid await-unit-bid :state state :next-step :current}
      (let [units (mapv #(assoc % :batch-key (model-batch/state-key %))
                        (rules/barrier-units plan results))]
        (if (empty? units)
          {:bid {:request #{(summary-event plan summary-target
                                           (rules/propagate-graph-rule plan results))}
                 :hot true}
           :state state}
          {:bid {:request #{{:type :solon/units-added
                             :rule-id (:id (:rule plan))
                             :unit-ids (mapv :unit-id units)}}
                 :hot true}
           :state (-> state
                      (assoc :leaf-results results :barrier-units units)
                      (await-units (into {} (map (juxt :unit-id :barrier-node-id)) units)))})))))

(defn- spawn-barrier-units
  "Step: start the announced barrier units, or finish when there were none."
  [{:keys [event] {:keys [barrier-units]} :state}]
  (if (= :solon/units-added (:type event))
    {:bid (assoc await-unit-bid
                 :bthreads (into {}
                                 (mapcat declarative-unit/make-declarative-unit-bthreads)
                                 barrier-units))}
    {:bid nil}))

(defn- collect-barriers
  "Step: once every barrier unit settles, propagate around the barriers."
  [{:keys [event state]}]
  (let [{:keys [plan summary-target pending results leaf-results] :as state}
        (record-outcome state event)]
    (if (seq pending)
      {:bid await-unit-bid :state state :next-step :current}
      {:bid {:request #{(summary-event plan summary-target
                                       (rules/propagate-graph-rule
                                        plan leaf-results (rules/barrier-ids results)))}
             :hot true}
       :state state})))

(defn make-graph-propagator-bthread
  "Wait for all leaf classification units in PLAN to settle, and then for any
   barrier units, then run pure deterministic reachability propagation and emit
   :solon/unit-evaluated (or :solon/unit-skipped on dry-run) for
   (:summary-unit-id plan)."
  [{:keys [rule leaf-units summary-unit-id] :as plan} dry-run?]
  (let [summary-target {:path (str "<graph:" (name (:id rule)) ">")
                        :scope (:scope rule)}]
    (cond
      dry-run?
      (single-bid/make-single-bid-bthread
       {:request #{{:type :solon/unit-skipped
                    :unit-id summary-unit-id
                    :rule-id (:id rule)
                    :target summary-target
                    :reason :dry-run}}
        :hot true})

      (empty? leaf-units)
      (single-bid/make-single-bid-bthread
       {:request #{(summary-event plan summary-target [])}
        :hot true})

      :else
      (b/scenario
       [await-unit-bid
        collect-leaves
        spawn-barrier-units
        collect-barriers]
       {:initial-state (await-units {:plan plan :summary-target summary-target}
                                    (into {} (map (juxt :unit-id :leaf-node-id)) leaf-units))}))))

(defn make-graph-rule-bthreads
  "Compile a planned hybrid transitive graph rule into collaborating bthreads
   and return {:expected-ids #{...} :bthreads {...}}."
  [{:keys [leaf-units error-units summary-unit-id] :as plan} dry-run?]
  (let [leaf-bthreads (into {}
                            (mapcat #(declarative-unit/make-declarative-unit-bthreads
                                       (assoc % :dry-run? dry-run?))
                                    leaf-units))
        err-bthreads (into {}
                           (mapcat #(declarative-unit/make-declarative-unit-bthreads
                                      (assoc % :dry-run? dry-run?))
                                   error-units))
        has-work? (or (seq leaf-units) (seq error-units))
        prop-bthreads (when has-work?
                        {[::graph-propagator summary-unit-id]
                         (make-graph-propagator-bthread plan dry-run?)})
        expected-ids (cond-> (into (set (map :unit-id leaf-units))
                                   (map :unit-id error-units))
                       has-work? (conj summary-unit-id))]
    {:expected-ids expected-ids
     :bthreads (merge leaf-bthreads err-bthreads prop-bthreads)}))
