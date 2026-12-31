(ns tech.thomascothran.solon.core.engine.model-batch
  "Coalesces decision-model questions from different rules into one call.

   What is combined:
     Questions from units whose decision-model :state is ALREADY identical (same
     target, scope, resolved :context, and model). Decision models evaluate each
     question independently, so sharing a request does not change answers.

   What is never combined:
     State. Every question in a request sees the whole state, and unrelated
     state lowers accuracy, so a unit's state is never widened to make a batch.

   How a batch is formed:
     Units sharing a state carry a :batch-key and announce :solon/model-requested
     instead of calling the model. The batcher bthread runs at the lowest
     bprogram priority (last in the ordered bthread vector), and the closer it
     spawns runs below that, so a batch closes only when no lookup, budget check,
     or plugin can make further progress.
     There is deliberately no wait-for-all-siblings barrier: a plugin may hold
     one unit back until a sibling settles, which a barrier would deadlock."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.facts :as facts]))

(def ^:private unit-terminal-events
  #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed})

(def ^:private batcher-events
  (conj unit-terminal-events :solon/model-requested :solon/model-batch-closed))

(defn- calls-model?
  [{:keys [rule extraction-error deterministic?]}]
  (and (contains? facts/supported-scopes (:scope rule))
       (nil? extraction-error)
       (not deterministic?)))

(defn state-key
  "Identifies the model and exact decision-model state UNIT's questions are asked with."
  [{:keys [rule target content context]}]
  [(:model rule)
   (decisions/format-state {:target target
                            :state content
                            :context context})])

(defn batch-keys
  "Return {unit-id batch-key} for the UNITS that share their model and exact
   decision-model state with at least one other unit. The key is the first such
   unit's id."
  [units]
  (->> units
       (filter calls-model?)
       (group-by state-key)
       vals
       (filter next)
       (into {} (mapcat (fn [group]
                          (let [k (:unit-id (first group))]
                            (map (fn [u] [(:unit-id u) k]) group)))))))

(defn- wire-members
  "Give every question in UNITS a key unique within the shared request."
  [units]
  (vec
   (map-indexed
    (fn [i {:keys [unit-id rule target] :as unit}]
      {:unit-id unit-id
       :rule-id (:id rule)
       :target target
       :wire-keys (into {}
                        (map-indexed
                         (fn [j q-id]
                           [q-id (keyword (str "u" i "q" j "-" (name q-id)))]))
                        (keys (:questions (declarative-unit/asked-rule unit))))})
    units)))

(defn- merged-rule
  "A synthetic rule asking every question of UNITS under its wire key."
  [units members]
  (assoc (select-keys (:rule (first units)) [:scope :model])
         :id :solon/batch
         :questions (into {}
                          (mapcat (fn [unit {:keys [wire-keys]}]
                                    (map (fn [[q-id q]] [(get wire-keys q-id) q])
                                         (:questions (declarative-unit/asked-rule unit))))
                                  units members))))

(defn- merged-request
  [units]
  (let [{:keys [target content context]} (first units)]
    {:rule (merged-rule units (wire-members units))
     :target target
     :state content
     :context context}))

(defn- fits-one-request?
  [budget-fn units]
  (try
    (let [request (merged-request units)]
      (boolean (and (decisions/questions-batchable? (get-in request [:rule :questions]))
                    (:ok? (budget-fn request)))))
    (catch #?(:clj Exception :cljs :default) _ false)))

(defn plan-calls
  "Split UNITS into ordered groups, one per model call. A unit's questions stay
   together. A unit that does not fit beside others goes alone: it has already
   passed its own budget check. Units are sorted first so that the same rules
   always produce the same requests, whatever order they arrived in."
  [budget-fn arrived-units]
  (let [units (sort-by (comp pr-str :unit-id) arrived-units)]
    (into []
            (mapcat (fn [batch-key]
                      (reduce (fn [calls unit]
                                (let [candidate (conj (or (peek calls) []) unit)]
                                  (if (and (seq calls) (fits-one-request? budget-fn candidate))
                                    (conj (pop calls) candidate)
                                    (conj calls [unit]))))
                              []
                              (filter #(= batch-key (:batch-key %)) units))))
            (distinct (map :batch-key units)))))

(defn make-call
  "Build {:units :members :event} for one model call. A lone unit gets its
   ordinary event, whose outcome goes straight back to that unit."
  [units]
  (if-not (next units)
    {:units units
     :event (declarative-unit/evaluate-model-event (first units))}
    (let [members (wire-members units)
          request (merged-request units)
          unit-ids (mapv :unit-id units)
          call-id (into [:solon/batch] unit-ids)]
      {:units units
       :members members
       :event {:type :solon/evaluate-model
               :unit-ids unit-ids
               :call-id call-id
               :input (decisions/build-input request)
               :schema (decisions/build-answer-schema (:rule request))
               :success-event-type [:solon/model-evaluated call-id]
               :failure-event-type [:solon/model-failed call-id]
               :provider-options (cond-> {:solon/members members
                                          :solon/target (:target request)}
                                   (get-in request [:rule :model])
                                   (assoc :model (get-in request [:rule :model])))}})))

(defn- request-content-failure?
  "True when the failure may be caused by one question or answer, or by the size
   of the shared request, rather than by an outage, credentials, or rate limit."
  [{:keys [anomaly]}]
  (contains? #{:cognitect.anomalies/incorrect :cognitect.anomalies/fault}
             (:cognitect.anomalies/category anomaly)))

(defn- unit-outcome
  "Translate the shared call's outcome EVENT into one member unit's own event."
  [event success? first-unit-id {:keys [unit-id wire-keys]}]
  (let [answers-key (if (contains? event :data) :data :answers)]
    (if success?
      (cond-> {:type [:solon/model-evaluated unit-id]
               :unit-id unit-id
               :call-id unit-id
               answers-key (update-vals wire-keys #(get (get event answers-key) %))}
        ;; One call is billed once, so its usage is reported on one unit.
        (and (some? (:usage event)) (= unit-id first-unit-id))
        (assoc :usage (:usage event)))
      (merge {:type [:solon/model-failed unit-id]
              :unit-id unit-id
              :call-id unit-id}
             (select-keys event [:anomaly :error])))))

(defn- ask-alone-bid
  [unit]
  {:request #{(declarative-unit/evaluate-model-event unit)}
   :wait-on unit-terminal-events
   :hot true})

(defn- make-ask-alone-bthread
  "Ask one unit's questions in their own call unless the unit settles first."
  [unit]
  (b/scenario
   [(fn [{{:keys [unit]} :state}]
      {:bid (ask-alone-bid unit)})
    (fn [{:keys [event] {:keys [unit]} :state}]
      (if (and (contains? unit-terminal-events (:type event))
               (not= (:unit-id unit) (:unit-id event)))
        {:bid (ask-alone-bid unit)
         :next-step :current}
        {:bid nil}))]
   {:initial-state {:unit unit}}))

(defn make-call-outcome-bthread
  "Hand a shared call's answers back to each member unit. When the request or a
   response was rejected, ask each unit alone so one bad question cannot fail its
   neighbours; any other failure fails every member closed."
  [{:keys [units members event]}]
  (let [{evaluated-type :success-event-type failed-type :failure-event-type} event]
    (b/scenario
     [(fn [{{:keys [wait-set]} :state}]
        {:bid {:wait-on wait-set :hot true}})
      (fn [{outcome :event state :state}]
        (let [{:keys [units members evaluated-type failed-type wait-set settled]} state
              first-unit-id (:unit-id (first units))
              open? #(not (contains? settled (:unit-id %)))]
          (cond
            (contains? unit-terminal-events (:type outcome))
            {:bid {:wait-on wait-set :hot true}
             :state (update state :settled conj (:unit-id outcome))
             :next-step :current}

            (and (= failed-type (:type outcome)) (request-content-failure? outcome))
            {:bid {:bthreads (into {}
                                   (map (fn [u] [[::ask-alone (:unit-id u)]
                                                 (make-ask-alone-bthread u)]))
                                   (filter open? units))}}

            :else
            {:bid {:bthreads (into {}
                                   (map (fn [m]
                                          [[::unit-outcome (:unit-id m)]
                                           (single-bid/make-single-bid-bthread
                                            {:request #{(unit-outcome outcome
                                                                      (= evaluated-type (:type outcome))
                                                                      first-unit-id
                                                                      m)}
                                             :hot true})]))
                                   (filter open? members))}})))]
     {:initial-state {:units units
                      :members members
                      :evaluated-type evaluated-type
                      :failed-type failed-type
                      :wait-set (conj unit-terminal-events evaluated-type failed-type)
                      :settled #{}}})))

(defn- drop-unit
  "Forget a unit that settled before its question was sent."
  [{:keys [pending calls] :as state} unit-id]
  (let [other? #(not= unit-id (:unit-id %))]
    (assoc state
           :pending (filterv other? pending)
           :calls (into []
                        (keep (fn [{:keys [units] :as call}]
                                (if (every? other? units)
                                  call
                                  (when-let [remaining (seq (filterv other? units))]
                                    (make-call (vec remaining))))))
                        calls))))

(defn- batcher-bid
  [{:keys [pending calls]}]
  (cond
    (seq calls)
    {:request #{(:event (first calls))} :wait-on batcher-events :hot true}

    (seq pending)
    {:wait-on batcher-events :hot true}

    :else
    {:wait-on batcher-events}))

(defn- make-batch-closer-bthread
  "Close the batch whenever a unit is waiting to be asked. Pavlov ranks a spawned
   bthread just below its parent and above its parent's earlier children. The batcher
   spawns this first, so it ranks below the bthreads handing out a shared call's
   answers, and units added in response to those answers can still join one batch."
  []
  (b/scenario
   [(fn [{:keys [event]}]
      {:bid (if (= :solon/model-requested (:type event))
              {:request #{{:type :solon/model-batch-closed}} :hot true}
              {:wait-on #{:solon/model-requested}})
       :next-step :current})]))

(defn- start-batcher
  "Step: spawn the closer and wait for the first unit."
  [_]
  {:bid {:wait-on batcher-events
         :bthreads {::batch-closer (make-batch-closer-bthread)}}})

(defn make-model-batcher-bthread
  "Collect :solon/model-requested units, close the batch once nothing else can
   progress, then request one :solon/evaluate-model per planned call.

   Must be the LAST bthread in an ordered bprogram. In any other position it
   stays correct but may close batches early and make more calls."
  ([] (make-model-batcher-bthread decisions/check-budget))
  ([budget-fn]
   (b/scenario
    [start-batcher
     (fn [{:keys [event state]}]
       (let [call (first (:calls state))
             sent? (and (= :solon/evaluate-model (:type event))
                        (= event (:event call)))
             next-state (cond
                          sent?
                          (update state :calls subvec 1)

                          (= :solon/model-requested (:type event))
                          (update state :pending conj (:unit event))

                          (= :solon/model-batch-closed (:type event))
                          (assoc state
                                 :pending []
                                 :calls (into (:calls state)
                                              (map make-call)
                                              (plan-calls (:budget-fn state) (:pending state))))

                          :else
                          (drop-unit state (:unit-id event)))]
         {:bid (cond-> (batcher-bid next-state)
                 (and sent? (:members call))
                 (assoc :bthreads {[::call-outcome (get-in call [:event :call-id])]
                                   (make-call-outcome-bthread call)}))
          :state next-state
          :next-step :current}))]
    {:initial-state {:budget-fn budget-fn :pending [] :calls []}})))
