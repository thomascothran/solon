(ns tech.thomascothran.solon.core.engine.orchestrator
  "Small, linear Pavlov bthreads coordinating a Solon order-bringing run."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.facts :as facts]))

(defn- record-unit-outcome
  [state event]
  (let [uid (:unit-id event)]
    (if-not (contains? (:expected-ids state) uid)
      state
      (case (:type event)
        :solon/unit-evaluated
        (-> state
            (update :settled-ids conj uid)
            (update :findings into (:findings event))
            (update :evaluated-units conj
                    (cond-> {:unit-id uid
                             :rule-id (:rule-id event)
                             :target (:target event)
                             :cached? (:cached? event)
                             :usage (:usage event)}
                      (some? (:answers event))
                      (assoc :answers (:answers event)))))

        :solon/unit-skipped
        (-> state
            (update :settled-ids conj uid)
            (update :skipped-units conj {:unit-id uid
                                         :rule-id (:rule-id event)
                                         :target (:target event)
                                         :reason (:reason event)}))

        :solon/unit-failed
        (-> state
            (update :settled-ids conj uid)
            (update :errors conj (:error event)))

        state))))

(defn make-fact-extraction-bthread
  "Request fact extraction for the configured root, ignore patterns, required
   context specs, and derived extractor capabilities."
  [config root]
  (b/scenario
   [{:request #{{:type :solon/extract-facts
                 :root root
                 :ignore (:ignore config)
                 :context-specs (config/required-context-specs config)
                 :capabilities (facts/required-capabilities config)}}
     :hot true}]))

(defn make-unit-collector-bthread
  "Wait until every expected evaluation unit settles, then emit :solon/units-settled."
  [expected-ids]
  (b/scenario
   [{:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
     :hot true}
    (fn [{:keys [event state]}]
      (let [next-state (record-unit-outcome state event)]
        (if (= (:settled-ids next-state) (:expected-ids next-state))
          {:bid {:request #{{:type :solon/units-settled
                             :findings (:findings next-state)
                             :errors (:errors next-state)
                             :evaluated-units (:evaluated-units next-state)
                             :skipped-units (:skipped-units next-state)}}
                 :hot true}
           :state next-state}
          {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
                 :hot true}
           :state next-state
           :next-step :current})))]
   {:initial-state {:expected-ids expected-ids
                    :settled-ids #{}
                    :findings []
                    :errors []
                    :evaluated-units []
                    :skipped-units []}}))

(defn make-unit-dispatch-bthread
  "Wait for extracted facts, match configured rules to files, and either settle
   immediately (0 matched units) or spawn the unit bthreads plus a collector."
  [config dry-run?]
  (b/scenario
   [{:wait-on #{:solon/facts-extracted} :hot true}
    (fn [{:keys [event]}]
      (let [units (declarative-unit/match-rule-units (:rules config)
                                                     (cond-> {:files (:files event)
                                                              :contexts (or (:contexts event) {})}
                                                       (some? (:clojure event))
                                                       (assoc :clojure (:clojure event))))]
        (if (empty? units)
          {:bid {:request #{{:type :solon/units-settled
                             :findings []
                             :errors []
                             :evaluated-units []
                             :skipped-units []}}
                 :hot true}}
          (let [expected-ids (set (map :unit-id units))
                unit-bthreads (into {}
                                    (mapcat #(declarative-unit/make-declarative-unit-bthreads
                                               (assoc % :dry-run? dry-run?))
                                            units))]
            {:bid {:bthreads (assoc unit-bthreads
                                    ::unit-collector (make-unit-collector-bthread expected-ids))}}))))]))

(defn make-policy-routing-bthread
  "Wait for all units to settle, then request policy routing."
  ([strict?] (make-policy-routing-bthread strict? nil))
  ([strict? git-scope]
   (b/scenario
    [{:wait-on #{:solon/units-settled} :hot true}
     (fn [{:keys [event]}]
       {:bid {:request #{(cond-> {:type :solon/route-policy
                                  :findings (:findings event)
                                  :errors (:errors event)
                                  :evaluated-units (:evaluated-units event)
                                  :skipped-units (:skipped-units event)
                                  :strict? strict?}
                           git-scope (assoc :git-scope git-scope))}
              :hot true}})])))

(defn make-report-and-complete-bthread
  "Wait for policy routing, request report formatting, then emit terminal :solon/run-completed."
  [config]
  (b/scenario
   [{:wait-on #{:solon/policy-routed} :hot true}
    (fn [{:keys [event]}]
      {:bid {:request #{{:type :solon/format-report
                         :policy-result (:policy-result event)
                         :config config}}
             :hot true}
       :state {:policy-result (:policy-result event)}})
    {:wait-on #{:solon/report-formatted} :hot true}
    (fn [{:keys [event state]}]
      {:bid {:request #{{:type :solon/run-completed
                         :terminal true
                         :policy-result (:policy-result state)
                         :report (:report event)}}}})]))

(defn make-run-bthreads
  "Construct the collaborating bthreads for a single Solon run from :solon/run-started."
  [{:keys [config root dry-run? strict? git-scope]}]
  {::fact-extraction     (make-fact-extraction-bthread config root)
   ::unit-dispatch       (make-unit-dispatch-bthread config (boolean dry-run?))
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
