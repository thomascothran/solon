(ns tech.thomascothran.solon.core.engine.graph-rule
  "Compiles a planned hybrid transitive graph rule into Pavlov bthreads:
   standard declarative leaf-classification bthreads plus a linear deterministic
   graph-propagator bthread that awaits leaf settlement and emits transitive
   boundary findings with shortest dependency traces."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.rules :as rules]))

(defn make-graph-propagator-bthread
  "Wait for all leaf classification units in PLAN to settle, then run pure
   deterministic reachability propagation and emit :solon/unit-evaluated (or
   :solon/unit-skipped on dry-run) for (:summary-unit-id plan)."
  [{:keys [rule leaf-units summary-unit-id] :as plan} dry-run?]
  (let [rule-id (:id rule)
        summary-target {:path (str "<graph:" (name rule-id) ">")
                        :scope (:scope rule)}]
    (cond
      dry-run?
      (single-bid/make-single-bid-bthread
       {:request #{{:type :solon/unit-skipped
                    :unit-id summary-unit-id
                    :rule-id rule-id
                    :target summary-target
                    :reason :dry-run}}
        :hot true})

      (empty? leaf-units)
      (single-bid/make-single-bid-bthread
       {:request #{{:type :solon/unit-evaluated
                    :unit-id summary-unit-id
                    :rule-id rule-id
                    :target summary-target
                    :cached? false
                    :graph-propagation? true
                    :findings []}}
        :hot true})

      :else
      (let [uid->node-id (into {} (map (fn [u] [(:unit-id u) (:leaf-node-id u)])) leaf-units)
            expected-uids (set (keys uid->node-id))]
        (b/scenario
         [{:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
           :hot true}
          (fn [{:keys [event state]}]
            (let [{:keys [plan summary-target uid->node-id expected-uids]} state
                  uid (:unit-id event)]
              (if-not (contains? expected-uids uid)
                {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
                       :hot true}
                 :state state
                 :next-step :current}
                (let [node-id (get uid->node-id uid)
                      next-settled (conj (:settled state) uid)
                      next-results (if (= :solon/unit-evaluated (:type event))
                                     (assoc (:leaf-results state) node-id
                                            {:findings (vec (or (:findings event) []))
                                             :answers (:answers event)})
                                     (:leaf-results state))
                      next-state (assoc state
                                        :settled next-settled
                                        :leaf-results next-results)]
                  (if (= next-settled expected-uids)
                    (let [propagated (rules/propagate-graph-rule plan next-results)]
                      {:bid {:request #{{:type :solon/unit-evaluated
                                         :unit-id (:summary-unit-id plan)
                                         :rule-id (:id (:rule plan))
                                         :target summary-target
                                         :cached? false
                                         :graph-propagation? true
                                         :findings propagated}}
                             :hot true}
                       :state next-state})
                    {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
                           :hot true}
                     :state next-state
                     :next-step :current})))))]
         {:initial-state {:plan plan
                          :summary-target summary-target
                          :uid->node-id uid->node-id
                          :expected-uids expected-uids
                          :settled #{}
                          :leaf-results {}}})))))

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
