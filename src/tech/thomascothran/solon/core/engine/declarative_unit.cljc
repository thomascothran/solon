(ns tech.thomascothran.solon.core.engine.declarative-unit
  "Compiles declarative config rules into per-(rule, target) Pavlov bthreads.

   What it does:
     Matches declarative rules (file globs, scope, typed questions, and verdict
     gates) against extracted facts to produce evaluation units, then compiles
     each unit into small, linear collaborating bthreads covering its lifecycle:
     unsupported-scope fail-closed, --dry-run short-circuit, deterministic unit
     emission, cache lookup, pre-flight context-budget check, pavlov-ai model
     evaluation, cold cache storage, and deterministic predicate evaluation.

   Short-circuit composability:
     Every live per-unit bthread also observes terminal unit events
     (:solon/unit-skipped, :solon/unit-evaluated, :solon/unit-failed) matching
     its :unit-id and terminates cleanly if a custom Pavlov plugin bthread
     short-circuits the unit before cache lookup, budget check, or model call."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.predicates :as predicates]))

(def ^:private unit-terminal-events
  #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed})

(defn- settled-for?
  [uid event]
  (and (= uid (:unit-id event))
       (contains? unit-terminal-events (:type event))))

(defn asked-rule
  "UNIT's rule narrowed to the questions the model must still answer. The full
   rule stays on :rule because its gates need cached and fresh answers together."
  [unit]
  (or (:asked-rule unit) (:rule unit)))

(defn- ask-only-uncached
  "Narrow UNIT to the questions missing from CACHED-ANSWERS."
  [{:keys [rule] :as unit} cached-answers]
  (let [cached (select-keys cached-answers (keys (:questions rule)))
        uncached (reduce dissoc (:questions rule) (keys cached))]
    (if (or (empty? cached) (empty? uncached))
      unit
      (assoc unit
             :asked-rule (assoc rule :questions uncached)
             :cached-answers cached))))

(defn- check-budget-event
  "The pre-flight budget check for one unit's unanswered questions."
  [{:keys [unit-id target content context] :as unit}]
  (cond-> {:type :solon/check-budget
           :unit-id unit-id
           :rule (asked-rule unit)
           :target target
           :state content}
    (some? context) (assoc :context context)))

(defn evaluate-model-event
  "The decision-model request for one unit's unanswered questions."
  [{:keys [unit-id rule target content context] :as unit}]
  {:type :solon/evaluate-model
   :unit-id unit-id
   :unit-ids [unit-id]
   :call-id unit-id
   :input (decisions/build-input {:rule (asked-rule unit)
                                  :target target
                                  :state content
                                  :context context})
   :schema (decisions/build-answer-schema (asked-rule unit))
   :success-event-type [:solon/model-evaluated unit-id]
   :failure-event-type [:solon/model-failed unit-id]
   :provider-options (cond-> {:solon/unit-id unit-id
                              :solon/rule-id (:id rule)
                              :solon/target target}
                       (:model rule) (assoc :model (:model rule)))})

(defn match-rule-units
  "Match configured semantic rules against normalized facts
   ({:files :contexts :clojure :changed-lines}) or legacy (rules files) /
   (rules files resolved-contexts) arguments, returning an ordered vector of
   evaluation units."
  ([rules files-or-facts]
   (if (map? files-or-facts)
     (facts/resolve-rule-units rules files-or-facts)
     (facts/resolve-rule-units rules {:files files-or-facts :contexts {}})))
  ([rules files resolved-contexts]
   (facts/resolve-rule-units rules {:files files :contexts resolved-contexts}))
  ([rules files resolved-contexts clojure-facts]
   (facts/resolve-rule-units rules {:files files
                                    :contexts resolved-contexts
                                    :clojure clojure-facts})))

;; ---------------------------------------------------------------------------
;; Shared scenario steps (everything a step needs is read from bthread state)
;; ---------------------------------------------------------------------------

(defn- await-outcome
  "Step: wait on the :wait-set held in state."
  [{{:keys [wait-set]} :state}]
  {:bid {:wait-on wait-set :hot true}})

(defn- keep-waiting
  "Result: wait again on the :wait-set held in STATE, staying on this step."
  [{:keys [wait-set]}]
  {:bid {:wait-on wait-set :hot true}
   :next-step :current})

(defn- request-bid
  "Result: a hot request for EVENT that also observes external settlement."
  [event]
  {:request #{event}
   :wait-on unit-terminal-events
   :hot true})

(defn- request-event
  "Step: request the :request-event held in state."
  [{{:keys [request-event]} :state}]
  {:bid (request-bid request-event)})

(defn- finish-when-requested-or-settled
  "Step: finish once :request-event was selected or the unit settled externally;
   otherwise request it again."
  [{:keys [event] {:keys [unit-id request-event]} :state}]
  (if (or (= event request-event) (settled-for? unit-id event))
    {:bid nil}
    {:bid (request-bid request-event)
     :next-step :current}))

(defn make-unsupported-scope-bthread
  "Fail closed when a rule targets a scope not yet implemented."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        scope (:scope rule)]
    (single-bid/make-single-bid-bthread
     {:request #{{:type :solon/unit-failed
                  :unit-id unit-id
                  :rule-id rule-id
                  :target target
                  :error {:type :solon/unsupported-scope
                          :rule-id rule-id
                          :target target
                          :scope scope
                          :message (str "Scope " scope " is not supported; expected one of "
                                        (pr-str facts/supported-scopes) ".")}}}
      :hot true})))

(defn make-extraction-error-bthread
  "Fail closed when fact extraction failed for a matched target (e.g. Clojure parse error)."
  [{:keys [unit-id rule target extraction-error]}]
  (let [rule-id (:id rule)]
    (single-bid/make-single-bid-bthread
     {:request #{{:type :solon/unit-failed
                  :unit-id unit-id
                  :rule-id rule-id
                  :target target
                  :error (merge {:type :solon/parse-error
                                 :rule-id rule-id
                                 :target target}
                                extraction-error)}}
      :hot true})))

(defn make-dry-run-bthread
  "Skip a unit immediately during --dry-run without touching cache or model."
  [{:keys [unit-id rule target]}]
  (single-bid/make-single-bid-bthread
   {:request #{{:type :solon/unit-skipped
                :unit-id unit-id
                :rule-id (:id rule)
                :target target
                :reason :dry-run}}
    :hot true}))

(defn make-deterministic-unit-bthread
  "Emit deterministic rule evaluation directly with zero cache or decision-model calls.
   Exits cleanly if a custom plugin already settled this unit."
  [{:keys [unit-id rule target findings]}]
  (b/scenario
   [request-event
    finish-when-requested-or-settled]
   {:initial-state {:unit-id unit-id
                    :request-event {:type :solon/unit-evaluated
                                    :unit-id unit-id
                                    :rule-id (:id rule)
                                    :target target
                                    :cached? false
                                    :deterministic? true
                                    :findings (vec (or findings []))}}}))

(defn make-model-failed-bthread
  "Fail closed if pavlov-ai model evaluation fails for this unit; exit cleanly on
   success or external unit settlement."
  [{:keys [unit-id rule target]}]
  (let [evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit-id rule-id target evaluated-type failed-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= failed-type (:type event))
            (let [error (if (contains? event :anomaly)
                          (decisions/anomaly->error rule-id target (:anomaly event))
                          (merge {:type :solon/provider-error
                                  :rule-id rule-id
                                  :target target}
                                 (:error event)))]
              {:bid {:request #{{:type :solon/unit-failed
                                 :unit-id unit-id
                                 :rule-id rule-id
                                 :target target
                                 :error error}}
                     :hot true}})

            (= evaluated-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))]
     {:initial-state {:unit-id unit-id
                      :rule-id (:id rule)
                      :target target
                      :evaluated-type evaluated-type
                      :failed-type failed-type
                      :wait-set (into #{evaluated-type failed-type} unit-terminal-events)}})))

(defn make-model-evaluated-bthread
  "On model success for this unit, normalize wire answers, combine them with any
   answers already cached, evaluate predicates, store the fresh answers in cache
   (cold), and emit :solon/unit-evaluated; exit cleanly on failure or external
   unit settlement."
  [{:keys [unit-id rule target content context suppress-findings? cached-answers]
    :as unit}]
  (let [evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit-id rule asked-rule cached-answers target content context evaluated-type failed-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= evaluated-type (:type event))
            (let [fresh-answers (if (contains? event :data)
                                  (decisions/normalize-answers asked-rule (:data event))
                                  (:answers event))
                  answers (merge cached-answers fresh-answers)
                  findings (predicates/evaluate-rule rule target answers)]
              {:bid {:request #{(cond-> {:type :solon/cache-store
                                         :unit-id unit-id
                                         :rule asked-rule
                                         :target target
                                         :state content
                                         :answers fresh-answers}
                                  (some? context) (assoc :context context))}}
               :state (cond-> (assoc state
                                     :answers answers
                                     :findings findings)
                        (some? (:usage event)) (assoc :usage (:usage event)))})

            (= failed-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))
      (fn [{:keys [state]}]
        {:bid {:request #{(cond-> {:type :solon/unit-evaluated
                                   :unit-id (:unit-id state)
                                   :rule-id (:id (:rule state))
                                   :target (:target state)
                                   :cached? false
                                   :answers (:answers state)
                                   :findings (:findings state)}
                            (:suppress-findings? state) (assoc :suppress-findings? true)
                            (some? (:usage state)) (assoc :usage (:usage state)))}
               :hot true}})]
     {:initial-state {:unit-id unit-id
                      :rule rule
                      :asked-rule (asked-rule unit)
                      :cached-answers cached-answers
                      :target target
                      :content content
                      :context context
                      :suppress-findings? suppress-findings?
                      :evaluated-type evaluated-type
                      :failed-type failed-type
                      :wait-set (into #{evaluated-type failed-type} unit-terminal-events)}})))

(defn make-budget-exceeded-bthread
  "Fail closed if input exceeds model context budget; exit cleanly when budget is ok
   or unit settles externally."
  [{:keys [unit-id rule target]}]
  (let [ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit-id rule-id target ok-type exceeded-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= exceeded-type (:type event))
            {:bid {:request #{{:type :solon/unit-failed
                               :unit-id unit-id
                               :rule-id rule-id
                               :target target
                               :error (merge {:type :solon/context-budget-exceeded
                                              :rule-id rule-id
                                              :target target}
                                             (:error event))}}
                   :hot true}}

            (= ok-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))]
     {:initial-state {:unit-id unit-id
                      :rule-id (:id rule)
                      :target target
                      :ok-type ok-type
                      :exceeded-type exceeded-type
                      :wait-set (into #{ok-type exceeded-type} unit-terminal-events)}})))

(defn make-budget-ok-bthread
  "When budget check succeeds, request pavlov-ai model evaluation and spawn
   model-outcome bthreads; exit cleanly on budget overflow or external settlement.
   A unit with a :batch-key shares its state with other units, so it hands its
   questions to the model batcher instead of calling the model itself."
  [{:keys [unit-id batch-key] :as unit}]
  (let [ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]
        eval-ev (if batch-key
                  {:type :solon/model-requested
                   :unit-id unit-id
                   :unit unit}
                  (evaluate-model-event unit))]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit unit-id request-event ok-type exceeded-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= ok-type (:type event))
            {:bid (assoc (request-bid request-event)
                         :bthreads {[::model-failed unit-id]    (make-model-failed-bthread unit)
                                    [::model-evaluated unit-id] (make-model-evaluated-bthread unit)})}

            (= exceeded-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))
      finish-when-requested-or-settled]
     {:initial-state {:unit unit
                      :unit-id unit-id
                      :request-event eval-ev
                      :ok-type ok-type
                      :exceeded-type exceeded-type
                      :wait-set (into #{ok-type exceeded-type} unit-terminal-events)}})))

(defn make-cache-lookup-bthread
  "Initiate evaluation cache lookup for a live unit. Exits cleanly if a custom
   plugin short-circuits the unit before lookup occurs."
  [{:keys [unit-id rule target content context]}]
  (b/scenario
   [request-event
    finish-when-requested-or-settled]
   {:initial-state {:unit-id unit-id
                    :request-event (cond-> {:type :solon/cache-lookup
                                            :unit-id unit-id
                                            :rule rule
                                            :target target
                                            :state content}
                                     (some? context) (assoc :context context))}}))

(defn make-cache-hit-bthread
  "On cache hit for this unit, evaluate predicates without calling the model;
   exit cleanly on cache miss or external unit settlement."
  [{:keys [unit-id rule target suppress-findings?]}]
  (let [hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit-id rule target suppress-findings? hit-type miss-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= hit-type (:type event))
            (let [answers (:answers event)
                  findings (predicates/evaluate-rule rule target answers)]
              {:bid {:request #{(cond-> {:type :solon/unit-evaluated
                                         :unit-id unit-id
                                         :rule-id (:id rule)
                                         :target target
                                         :cached? true
                                         :answers answers
                                         :findings findings}
                                  suppress-findings? (assoc :suppress-findings? true))}
                     :hot true}})

            (= miss-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))]
     {:initial-state {:unit-id unit-id
                      :rule rule
                      :target target
                      :suppress-findings? suppress-findings?
                      :hit-type hit-type
                      :miss-type miss-type
                      :wait-set (into #{hit-type miss-type} unit-terminal-events)}})))

(defn make-cache-miss-bthread
  "On cache miss for this unit, request pre-flight budget check and spawn
   budget-outcome bthreads; exit cleanly on cache hit or external settlement.
   A miss may carry :answers for the questions that were cached; only the rest
   are asked."
  [{:keys [unit-id] :as unit}]
  (let [hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]]
    (b/scenario
     [await-outcome
      (fn [{:keys [event state]}]
        (let [{:keys [unit unit-id hit-type miss-type]} state]
          (cond
            (settled-for? unit-id event)
            {:bid nil}

            (= miss-type (:type event))
            (let [asking (ask-only-uncached unit (:answers event))
                  request-event (check-budget-event asking)]
              {:bid (assoc (request-bid request-event)
                           :bthreads {[::budget-exceeded unit-id] (make-budget-exceeded-bthread asking)
                                      [::budget-ok unit-id]       (make-budget-ok-bthread asking)})
               :state (assoc state :request-event request-event)})

            (= hit-type (:type event))
            {:bid nil}

            :else
            (keep-waiting state))))
      finish-when-requested-or-settled]
     {:initial-state {:unit unit
                      :unit-id unit-id
                      :hit-type hit-type
                      :miss-type miss-type
                      :wait-set (into #{hit-type miss-type} unit-terminal-events)}})))

(defn make-declarative-unit-bthreads
  "Compile a single declarative (rule, target) evaluation unit into a map of
   small, linear collaborating Pavlov bthreads."
  [{:keys [unit-id rule dry-run? extraction-error deterministic?] :as unit}]
  (cond
    (not (contains? facts/supported-scopes (:scope rule)))
    {[::unsupported-scope unit-id] (make-unsupported-scope-bthread unit)}

    (some? extraction-error)
    {[::extraction-error unit-id] (make-extraction-error-bthread unit)}

    dry-run?
    {[::dry-run unit-id] (make-dry-run-bthread unit)}

    deterministic?
    {[::deterministic unit-id] (make-deterministic-unit-bthread unit)}

    :else
    {[::cache-lookup unit-id] (make-cache-lookup-bthread unit)
     [::cache-hit unit-id]    (make-cache-hit-bthread unit)
     [::cache-miss unit-id]   (make-cache-miss-bthread unit)}))

(defn make-declarative-unit-bthread
  "Single-bthread wrapper spawning the collaborating bthreads for a declarative unit."
  [unit]
  (b/scenario
   [(fn [{:keys [state]}]
      {:bid {:bthreads (make-declarative-unit-bthreads state)}})]
   {:initial-state unit}))
