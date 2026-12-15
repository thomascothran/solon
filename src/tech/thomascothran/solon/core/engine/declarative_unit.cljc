(ns tech.thomascothran.solon.core.engine.declarative-unit
  "Compiles declarative solon.edn rules into per-(rule, target) Pavlov bthreads.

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
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.predicates :as predicates]))

(def ^:private unit-terminal-events
  #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed})

(defn- settled-for?
  [uid event]
  (and (= uid (:unit-id event))
       (contains? unit-terminal-events (:type event))))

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

(defn make-unsupported-scope-bthread
  "Fail closed when a rule targets a scope not yet implemented."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        scope (:scope rule)]
    (b/scenario
     [{:request #{{:type :solon/unit-failed
                   :unit-id unit-id
                   :rule-id rule-id
                   :target target
                   :error {:type :solon/unsupported-scope
                           :rule-id rule-id
                           :target target
                           :scope scope
                           :message (str "Scope " scope " is not supported; expected one of "
                                         (pr-str facts/supported-scopes) ".")}}}
       :hot true}])))

(defn make-extraction-error-bthread
  "Fail closed when fact extraction failed for a matched target (e.g. Clojure parse error)."
  [{:keys [unit-id rule target extraction-error]}]
  (let [rule-id (:id rule)]
    (b/scenario
     [{:request #{{:type :solon/unit-failed
                   :unit-id unit-id
                   :rule-id rule-id
                   :target target
                   :error (merge {:type :solon/parse-error
                                  :rule-id rule-id
                                  :target target}
                                 extraction-error)}}
       :hot true}])))

(defn make-dry-run-bthread
  "Skip a unit immediately during --dry-run without touching cache or model."
  [{:keys [unit-id rule target]}]
  (b/scenario
   [{:request #{{:type :solon/unit-skipped
                 :unit-id unit-id
                 :rule-id (:id rule)
                 :target target
                 :reason :dry-run}}
     :hot true}]))

(defn make-deterministic-unit-bthread
  "Emit deterministic rule evaluation directly with zero cache or decision-model calls.
   Exits cleanly if a custom plugin already settled this unit."
  [{:keys [unit-id rule target findings]}]
  (let [ev {:type :solon/unit-evaluated
            :unit-id unit-id
            :rule-id (:id rule)
            :target target
            :cached? false
            :deterministic? true
            :findings (vec (or findings []))}
        bid {:request #{ev}
             :wait-on unit-terminal-events
             :hot true}]
    (b/scenario
     [bid
      (fn [{:keys [event]}]
        (if (or (= event ev) (settled-for? unit-id event))
          {:bid nil}
          {:bid bid
           :next-step :current}))])))

(defn make-model-failed-bthread
  "Fail closed if pavlov-ai model evaluation fails for this unit; exit cleanly on
   success or external unit settlement."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]
        wait-set (into #{evaluated-type failed-type} unit-terminal-events)]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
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
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))])))

(defn make-model-evaluated-bthread
  "On model success for this unit, normalize wire answers, evaluate predicates,
   store in cache (cold), and emit :solon/unit-evaluated; exit cleanly on failure
   or external unit settlement."
  [{:keys [unit-id rule target content context suppress-findings?]}]
  (let [rule-id (:id rule)
        evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]
        wait-set (into #{evaluated-type failed-type} unit-terminal-events)]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
        (cond
          (settled-for? unit-id event)
          {:bid nil}

          (= evaluated-type (:type event))
          (let [answers (if (contains? event :data)
                          (decisions/normalize-answers rule (:data event))
                          (:answers event))
                findings (predicates/evaluate-rule rule target answers)]
            {:bid {:request #{(cond-> {:type :solon/cache-store
                                       :unit-id unit-id
                                       :rule rule
                                       :target target
                                       :state content
                                       :answers answers}
                                (some? context) (assoc :context context))}}
             :state (cond-> {:answers answers
                             :findings findings}
                      (some? (:usage event)) (assoc :usage (:usage event)))})

          (= failed-type (:type event))
          {:bid nil}

          :else
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))
      (fn [{:keys [state]}]
        {:bid {:request #{(cond-> {:type :solon/unit-evaluated
                                   :unit-id unit-id
                                   :rule-id rule-id
                                   :target target
                                   :cached? false
                                   :answers (:answers state)
                                   :findings (:findings state)}
                            suppress-findings? (assoc :suppress-findings? true)
                            (some? (:usage state)) (assoc :usage (:usage state)))}
               :hot true}})])))

(defn make-budget-exceeded-bthread
  "Fail closed if input exceeds model context budget; exit cleanly when budget is ok
   or unit settles externally."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]
        wait-set (into #{ok-type exceeded-type} unit-terminal-events)]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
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
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))])))

(defn make-budget-ok-bthread
  "When budget check succeeds, request pavlov-ai model evaluation and spawn
   model-outcome bthreads; exit cleanly on budget overflow or external settlement."
  [{:keys [unit-id rule target content context] :as unit}]
  (let [ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]
        wait-set (into #{ok-type exceeded-type} unit-terminal-events)
        eval-ev {:type :solon/evaluate-model
                 :unit-id unit-id
                 :call-id unit-id
                 :input (decisions/build-input {:rule rule
                                                :target target
                                                :state content
                                                :context context})
                 :schema (decisions/build-answer-schema rule)
                 :success-event-type [:solon/model-evaluated unit-id]
                 :failure-event-type [:solon/model-failed unit-id]
                 :provider-options (cond-> {:solon/unit-id unit-id
                                            :solon/rule-id (:id rule)
                                            :solon/target target}
                                     (:model rule) (assoc :model (:model rule)))}
        eval-bid {:request #{eval-ev}
                  :wait-on unit-terminal-events
                  :hot true}]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
        (cond
          (settled-for? unit-id event)
          {:bid nil}

          (= ok-type (:type event))
          {:bid (assoc eval-bid
                       :bthreads {[::model-failed unit-id]    (make-model-failed-bthread unit)
                                  [::model-evaluated unit-id] (make-model-evaluated-bthread unit)})}

          (= exceeded-type (:type event))
          {:bid nil}

          :else
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))
      (fn [{:keys [event]}]
        (if (or (= event eval-ev) (settled-for? unit-id event))
          {:bid nil}
          {:bid eval-bid
           :next-step :current}))])))

(defn make-cache-lookup-bthread
  "Initiate evaluation cache lookup for a live unit. Exits cleanly if a custom
   plugin short-circuits the unit before lookup occurs."
  [{:keys [unit-id rule target content context]}]
  (let [lookup-ev (cond-> {:type :solon/cache-lookup
                           :unit-id unit-id
                           :rule rule
                           :target target
                           :state content}
                    (some? context) (assoc :context context))
        bid {:request #{lookup-ev}
             :wait-on unit-terminal-events
             :hot true}]
    (b/scenario
     [bid
      (fn [{:keys [event]}]
        (if (or (= event lookup-ev) (settled-for? unit-id event))
          {:bid nil}
          {:bid bid
           :next-step :current}))])))

(defn make-cache-hit-bthread
  "On cache hit for this unit, evaluate predicates without calling the model;
   exit cleanly on cache miss or external unit settlement."
  [{:keys [unit-id rule target suppress-findings?]}]
  (let [rule-id (:id rule)
        hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]
        wait-set (into #{hit-type miss-type} unit-terminal-events)]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
        (cond
          (settled-for? unit-id event)
          {:bid nil}

          (= hit-type (:type event))
          (let [answers (:answers event)
                findings (predicates/evaluate-rule rule target answers)]
            {:bid {:request #{(cond-> {:type :solon/unit-evaluated
                                       :unit-id unit-id
                                       :rule-id rule-id
                                       :target target
                                       :cached? true
                                       :answers answers
                                       :findings findings}
                                suppress-findings? (assoc :suppress-findings? true))}
                   :hot true}})

          (= miss-type (:type event))
          {:bid nil}

          :else
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))])))

(defn make-cache-miss-bthread
  "On cache miss for this unit, request pre-flight budget check and spawn
   budget-outcome bthreads; exit cleanly on cache hit or external settlement."
  [{:keys [unit-id rule target content context] :as unit}]
  (let [hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]
        wait-set (into #{hit-type miss-type} unit-terminal-events)
        budget-ev (cond-> {:type :solon/check-budget
                           :unit-id unit-id
                           :rule rule
                           :target target
                           :state content}
                    (some? context) (assoc :context context))
        budget-bid {:request #{budget-ev}
                    :wait-on unit-terminal-events
                    :hot true}]
    (b/scenario
     [{:wait-on wait-set
       :hot true}
      (fn [{:keys [event]}]
        (cond
          (settled-for? unit-id event)
          {:bid nil}

          (= miss-type (:type event))
          {:bid (assoc budget-bid
                       :bthreads {[::budget-exceeded unit-id] (make-budget-exceeded-bthread unit)
                                  [::budget-ok unit-id]       (make-budget-ok-bthread unit)})}

          (= hit-type (:type event))
          {:bid nil}

          :else
          {:bid {:wait-on wait-set :hot true}
           :next-step :current}))
      (fn [{:keys [event]}]
        (if (or (= event budget-ev) (settled-for? unit-id event))
          {:bid nil}
          {:bid budget-bid
           :next-step :current}))])))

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
   [(fn [_]
      {:bid {:bthreads (make-declarative-unit-bthreads unit)}})]))
