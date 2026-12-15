(ns tech.thomascothran.solon.core.engine.declarative-unit
  "Compiles declarative solon.edn rules into per-(rule, target) Pavlov bthreads.

   What it does:
     Matches declarative rules (file globs, scope, typed questions, and verdict
     gates) against extracted facts to produce evaluation units, then compiles
     each unit into small, linear collaborating bthreads covering its lifecycle:
     unsupported-scope fail-closed, --dry-run short-circuit, cache lookup,
     pre-flight context-budget check, pavlov-ai model evaluation, cold cache
     storage, and deterministic predicate evaluation.

   Why it matters:
     Most Solon rules are authored as plain data in solon.edn rather than custom
     bthreads. Compiling each unit into pure bthreads using addressed event types
     ([:solon/cache-hit unit-id], [:solon/model-evaluated unit-id], etc.) keeps
     every bthread linear with zero cross-unit filtering boilerplate, keeps
     per-unit safety and liveness invariants independently model-checkable, and
     integrates directly with pavlov-ai's make-handler / pavlov.io seam.

   What happens without it:
     Either users would have to hand-write Pavlov bthreads for every rule, or
     per-unit branching (dry-run, cache, budget, provider anomalies, predicate
     scoring) would collapse into the run orchestrator as an untestable
     monolith that cannot compose or short-circuit alongside custom rule
     bthreads."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.predicates :as predicates]))

(defn match-rule-units
  "Match configured rules against normalized facts ({:files :contexts :clojure})
   or legacy (rules files) / (rules files resolved-contexts) arguments, returning
   an ordered vector of evaluation units."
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

(defn make-model-failed-bthread
  "Fail closed if pavlov-ai model evaluation fails for this unit; exit cleanly on success."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]]
    (b/scenario
     [{:wait-on #{evaluated-type failed-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= failed-type (:type event))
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
          {:bid nil}))])))

(defn make-model-evaluated-bthread
  "On model success for this unit, normalize wire answers, evaluate predicates,
   store in cache (cold), and emit :solon/unit-evaluated; exit cleanly on failure."
  [{:keys [unit-id rule target content context]}]
  (let [rule-id (:id rule)
        evaluated-type [:solon/model-evaluated unit-id]
        failed-type [:solon/model-failed unit-id]]
    (b/scenario
     [{:wait-on #{evaluated-type failed-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= evaluated-type (:type event))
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
          {:bid nil}))
      (fn [{:keys [state]}]
        {:bid {:request #{(cond-> {:type :solon/unit-evaluated
                                   :unit-id unit-id
                                   :rule-id rule-id
                                   :target target
                                   :cached? false
                                   :answers (:answers state)
                                   :findings (:findings state)}
                            (some? (:usage state)) (assoc :usage (:usage state)))}
               :hot true}})])))

(defn make-budget-exceeded-bthread
  "Fail closed if input exceeds model context budget; exit cleanly when budget is ok."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]]
    (b/scenario
     [{:wait-on #{ok-type exceeded-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= exceeded-type (:type event))
          {:bid {:request #{{:type :solon/unit-failed
                             :unit-id unit-id
                             :rule-id rule-id
                             :target target
                             :error (merge {:type :solon/context-budget-exceeded
                                            :rule-id rule-id
                                            :target target}
                                           (:error event))}}
                 :hot true}}
          {:bid nil}))])))

(defn make-budget-ok-bthread
  "When budget check succeeds, request pavlov-ai model evaluation and spawn
   model-outcome bthreads; exit cleanly on budget overflow."
  [{:keys [unit-id rule target content context] :as unit}]
  (let [ok-type [:solon/budget-ok unit-id]
        exceeded-type [:solon/budget-exceeded unit-id]]
    (b/scenario
     [{:wait-on #{ok-type exceeded-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= ok-type (:type event))
          {:bid {:request #{{:type :solon/evaluate-model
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
                                                 (:model rule) (assoc :model (:model rule)))}}
                 :bthreads {[::model-failed unit-id]    (make-model-failed-bthread unit)
                            [::model-evaluated unit-id] (make-model-evaluated-bthread unit)}
                 :hot true}}
          {:bid nil}))])))

(defn make-cache-lookup-bthread
  "Initiate evaluation cache lookup for a live unit."
  [{:keys [unit-id rule target content context]}]
  (b/scenario
   [{:request #{(cond-> {:type :solon/cache-lookup
                         :unit-id unit-id
                         :rule rule
                         :target target
                         :state content}
                  (some? context) (assoc :context context))}
     :hot true}]))

(defn make-cache-hit-bthread
  "On cache hit for this unit, evaluate predicates without calling the model;
   exit cleanly on cache miss."
  [{:keys [unit-id rule target]}]
  (let [rule-id (:id rule)
        hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]]
    (b/scenario
     [{:wait-on #{hit-type miss-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= hit-type (:type event))
          (let [answers (:answers event)
                findings (predicates/evaluate-rule rule target answers)]
            {:bid {:request #{{:type :solon/unit-evaluated
                               :unit-id unit-id
                               :rule-id rule-id
                               :target target
                               :cached? true
                               :answers answers
                               :findings findings}}
                   :hot true}})
          {:bid nil}))])))

(defn make-cache-miss-bthread
  "On cache miss for this unit, request pre-flight budget check and spawn
   budget-outcome bthreads; exit cleanly on cache hit."
  [{:keys [unit-id rule target content context] :as unit}]
  (let [hit-type [:solon/cache-hit unit-id]
        miss-type [:solon/cache-miss unit-id]]
    (b/scenario
     [{:wait-on #{hit-type miss-type}
       :hot true}
      (fn [{:keys [event]}]
        (if (= miss-type (:type event))
          {:bid {:request #{(cond-> {:type :solon/check-budget
                                     :unit-id unit-id
                                     :rule rule
                                     :target target
                                     :state content}
                              (some? context) (assoc :context context))}
                 :bthreads {[::budget-exceeded unit-id] (make-budget-exceeded-bthread unit)
                            [::budget-ok unit-id]       (make-budget-ok-bthread unit)}
                 :hot true}}
          {:bid nil}))])))

(defn make-declarative-unit-bthreads
  "Compile a single declarative (rule, target) evaluation unit into a map of
   small, linear collaborating Pavlov bthreads."
  [{:keys [unit-id rule dry-run? extraction-error] :as unit}]
  (cond
    (not (contains? facts/supported-scopes (:scope rule)))
    {[::unsupported-scope unit-id] (make-unsupported-scope-bthread unit)}

    (some? extraction-error)
    {[::extraction-error unit-id] (make-extraction-error-bthread unit)}

    dry-run?
    {[::dry-run unit-id] (make-dry-run-bthread unit)}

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
