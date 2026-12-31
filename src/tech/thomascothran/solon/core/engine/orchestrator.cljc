(ns tech.thomascothran.solon.core.engine.orchestrator
  "Small, linear Pavlov bthreads coordinating a Solon order-bringing run across
   declarative semantic rules, deterministic rules, hybrid transitive graph
   rules, and custom Pavlov plugin bthreads."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.engine.graph-rule :as graph-rule]
            [tech.thomascothran.solon.core.engine.model-batch :as model-batch]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.rules :as rules]))

(defn- record-unit-outcome
  [state event]
  (case (:type event)
    :solon/units-added
    (update state :expected-ids into (:unit-ids event))

    :solon/unit-evaluated
    (let [uid (:unit-id event)]
      (if-not (contains? (:expected-ids state) uid)
        state
        (cond-> (-> state
                    (update :settled-ids conj uid)
                    (update :evaluated-units conj
                            (cond-> {:unit-id uid
                                     :rule-id (:rule-id event)
                                     :target (:target event)
                                     :cached? (:cached? event)
                                     :usage (:usage event)}
                              (true? (:deterministic? event))
                              (assoc :deterministic? true)
                              (true? (:graph-propagation? event))
                              (assoc :graph-propagation? true)
                              (some? (:answers event))
                              (assoc :answers (:answers event)))))
          (not (:suppress-findings? event))
          (update :findings into (or (:findings event) [])))))

    :solon/unit-skipped
    (let [uid (:unit-id event)]
      (if-not (contains? (:expected-ids state) uid)
        state
        (-> state
            (update :settled-ids conj uid)
            (update :skipped-units conj {:unit-id uid
                                         :rule-id (:rule-id event)
                                         :target (:target event)
                                         :reason (:reason event)}))))

    :solon/unit-failed
    (let [uid (:unit-id event)]
      (if-not (contains? (:expected-ids state) uid)
        state
        (-> state
            (update :settled-ids conj uid)
            (update :errors conj (:error event)))))

    :solon/finding
    (if-let [f (:finding event)]
      (update state :findings conj f)
      state)

    :solon/error
    (if-let [e (:error event)]
      (update state :errors conj e)
      state)

    :solon/plugin-completed
    (let [pid (:plugin-id event)]
      (if-not (contains? (:expected-plugin-ids state) pid)
        state
        (cond-> (update state :settled-plugin-ids conj pid)
          (seq (:findings event))        (update :findings into (:findings event))
          (seq (:errors event))          (update :errors into (:errors event))
          (seq (:evaluated-units event)) (update :evaluated-units into (:evaluated-units event))
          (seq (:skipped-units event))   (update :skipped-units into (:skipped-units event)))))

    :solon/plugin-failed
    (let [pid (:plugin-id event)
          err (or (:error event)
                  {:type :solon/plugin-error
                   :plugin-id pid
                   :message (str "Plugin " pid " failed closed.")})]
      (if (contains? (:expected-plugin-ids state) pid)
        (-> state
            (update :settled-plugin-ids conj pid)
            (update :errors conj err))
        (update state :errors conj err)))

    state))

(def ^:private collector-wait-events
  #{:solon/units-added
    :solon/unit-evaluated
    :solon/unit-skipped
    :solon/unit-failed
    :solon/finding
    :solon/error
    :solon/plugin-completed
    :solon/plugin-failed})

(defn make-fact-extraction-bthread
  "Request fact extraction for the configured root, ignore patterns, required
   context specs, and derived extractor capabilities."
  [config root]
  (single-bid/make-single-bid-bthread
   {:request #{{:type :solon/extract-facts
                :root root
                :ignore (:ignore config)
                :context-specs (config/required-context-specs config)
                :capabilities (facts/required-capabilities config)}}
    :hot true}))

(defn make-unit-collector-bthread
  "Wait until every expected evaluation unit AND every awaited plugin settles,
   then emit :solon/units-settled. :solon/units-added adds units to wait for; it must
   come from a bthread whose own unit has not settled yet."
  ([expected-ids]
   (make-unit-collector-bthread expected-ids #{}))
  ([expected-ids expected-plugin-ids]
   (let [exp-units (set expected-ids)
         exp-plugins (set expected-plugin-ids)]
     (b/scenario
      [{:wait-on collector-wait-events
        :hot true}
       (fn [{:keys [event state]}]
         (let [next-state (record-unit-outcome state event)]
           (if (and (= (:settled-ids next-state) (:expected-ids next-state))
                    (= (:settled-plugin-ids next-state) (:expected-plugin-ids next-state)))
             {:bid {:request #{{:type :solon/units-settled
                                :findings (:findings next-state)
                                :errors (:errors next-state)
                                :evaluated-units (:evaluated-units next-state)
                                :skipped-units (:skipped-units next-state)}}
                    :hot true}
              :state next-state}
             {:bid {:wait-on collector-wait-events
                    :hot true}
              :state next-state
              :next-step :current})))]
      {:initial-state {:expected-ids exp-units
                       :settled-ids #{}
                       :expected-plugin-ids exp-plugins
                       :settled-plugin-ids #{}
                       :findings []
                       :errors []
                       :evaluated-units []
                       :skipped-units []}}))))

(defn make-unit-dispatch-bthread
  "Wait for extracted facts, expand semantic, deterministic, and hybrid graph
   rules, and either settle immediately (0 matched units and 0 awaited plugins)
   or spawn the unit/graph bthreads plus a collector."
  ([config dry-run?]
   (make-unit-dispatch-bthread config dry-run? #{}))
  ([config dry-run? expected-plugin-ids]
   (b/scenario
    [{:wait-on #{:solon/facts-extracted} :hot true}
     (fn [{:keys [event state]}]
       (let [{:keys [config dry-run? expected-plugin-ids]} state
             extracted-facts (cond-> {:files (:files event)
                                      :contexts (or (:contexts event) {})}
                               (some? (:code event))          (assoc :code (:code event))
                               (some? (:clojure event))       (assoc :clojure (:clojure event))
                               (some? (:all-files event))     (assoc :all-files (:all-files event))
                               (some? (:changed-lines event)) (assoc :changed-lines (:changed-lines event)))
             semantic-units (declarative-unit/match-rule-units (:rules config) extracted-facts)
             det-units (rules/resolve-deterministic-units (:rules config) extracted-facts)
             graph-plans (mapv #(rules/plan-graph-rule % extracted-facts)
                               (filter rules/graph-rule? (:rules config)))
             unit->batch-key (if dry-run?
                               {}
                               (model-batch/batch-keys
                                (into (vec semantic-units) (mapcat :leaf-units) graph-plans)))
             with-batch-key (fn [unit]
                              (if-let [k (get unit->batch-key (:unit-id unit))]
                                (assoc unit :batch-key k)
                                unit))
             graph-compiled (mapv #(graph-rule/make-graph-rule-bthreads
                                    (update % :leaf-units (partial mapv with-batch-key))
                                    dry-run?)
                                  graph-plans)
             all-direct-units (into (mapv with-batch-key semantic-units) det-units)
             direct-bthreads (into {}
                                   (mapcat #(declarative-unit/make-declarative-unit-bthreads
                                              (assoc % :dry-run? dry-run?))
                                           all-direct-units))
             graph-bthreads (apply merge {} (map :bthreads graph-compiled))
             expected-ids (into (set (map :unit-id all-direct-units))
                                (mapcat :expected-ids graph-compiled))]
         (if (and (empty? expected-ids) (empty? expected-plugin-ids))
           {:bid {:request #{{:type :solon/units-settled
                              :findings []
                              :errors []
                              :evaluated-units []
                              :skipped-units []}}
                  :hot true}}
           {:bid {:bthreads (assoc (merge direct-bthreads graph-bthreads)
                                   ::unit-collector
                                   (make-unit-collector-bthread expected-ids expected-plugin-ids))}})))]
    {:initial-state {:config config
                     :dry-run? (boolean dry-run?)
                     :expected-plugin-ids (set expected-plugin-ids)}})))

(defn make-policy-routing-bthread
  "Wait for all units to settle, then request policy routing."
  ([strict?] (make-policy-routing-bthread strict? nil))
  ([strict? git-scope]
   (b/scenario
    [{:wait-on #{:solon/units-settled} :hot true}
     (fn [{:keys [event] {:keys [strict? git-scope]} :state}]
       {:bid {:request #{(cond-> {:type :solon/route-policy
                                  :findings (:findings event)
                                  :errors (:errors event)
                                  :evaluated-units (:evaluated-units event)
                                  :skipped-units (:skipped-units event)
                                  :strict? strict?}
                           git-scope (assoc :git-scope git-scope))}
              :hot true}})]
    {:initial-state {:strict? strict?
                     :git-scope git-scope}})))

(defn make-report-and-complete-bthread
  "Wait for policy routing, request report formatting, then emit terminal :solon/run-completed."
  [config]
  (b/scenario
   [{:wait-on #{:solon/policy-routed} :hot true}
    (fn [{:keys [event state]}]
      {:bid {:request #{{:type :solon/format-report
                         :policy-result (:policy-result event)
                         :config (:config state)}}
             :hot true}
       :state (assoc state :policy-result (:policy-result event))})
    {:wait-on #{:solon/report-formatted} :hot true}
    (fn [{:keys [event state]}]
      {:bid {:request #{{:type :solon/run-completed
                         :terminal true
                         :policy-result (:policy-result state)
                         :report (:report event)}}}})]
   {:initial-state {:config config}}))

(defn make-run-bthreads
  "Construct the collaborating bthreads for a single Solon run from :solon/run-started."
  [{:keys [config root dry-run? strict? git-scope expected-plugin-ids]}]
  {::fact-extraction     (make-fact-extraction-bthread config root)
   ::unit-dispatch       (make-unit-dispatch-bthread config (boolean dry-run?) expected-plugin-ids)
   ::policy-routing      (make-policy-routing-bthread (boolean strict?) git-scope)
   ::report-and-complete (make-report-and-complete-bthread config)})

(defn make-run-orchestrator
  "Trigger bthread waiting on :solon/run-started and spawning the run's
   collaborating orchestration bthreads."
  []
  (b/scenario
   [{:wait-on #{:solon/run-started}}
    (fn [{:keys [event]}]
      {:bid {:bthreads (make-run-bthreads event)}})]))
