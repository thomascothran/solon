(ns tech.thomascothran.solon.core.engine.plugins-and-graph-test
  "Pavlov model-checking and runtime composition tests proving custom plugin
   bthreads, declarative rules, deterministic rules, hybrid transitive graph
   rules, and custom policy routers compose and short-circuit cleanly."
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.reporter :as engine-reporter]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.provider.mock :as mock]))

;; ---------------------------------------------------------------------------
;; Reusable Model-Checking Environment Stubs
;; ---------------------------------------------------------------------------

(defn- make-mc-extractor
  [facts-event]
  (b/scenario
   [{:wait-on #{:solon/extract-facts}}
    (fn [{{:keys [facts-event]} :state}]
      {:bid {:request #{(assoc facts-event :type :solon/facts-extracted)}}})]
   {:initial-state {:facts-event facts-event}}))

(defn- make-mc-cache
  [hit-answers]
  (b/scenario
   [(fn [{:keys [event state]}]
      (case (:type event)
        :solon/cache-lookup
        (let [uid (:unit-id event)]
          {:bid {:wait-on #{:solon/cache-lookup :solon/cache-store}
                 :bthreads {(keyword "mc-cache" (str (:replies state)))
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/cache-hit uid]
                                          :unit-id uid
                                          :answers (:hit-answers state)}
                                         {:type [:solon/cache-miss uid]
                                          :unit-id uid}}})}}
           :state (update state :replies inc)
           :next-step :current})

        :solon/cache-store
        {:bid {:wait-on #{:solon/cache-lookup :solon/cache-store}}
         :state state
         :next-step :current}

        {:bid {:wait-on #{:solon/cache-lookup :solon/cache-store}}
         :state state
         :next-step :current}))]
   {:initial-state {:hit-answers hit-answers
                    :replies 0}}))

(defn- make-mc-budget
  []
  (b/scenario
   [(fn [{:keys [event state]}]
      (if (= :solon/check-budget (:type event))
        (let [uid (:unit-id event)]
          {:bid {:wait-on #{:solon/check-budget}
                 :bthreads {(keyword "mc-budget" (str state))
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/budget-ok uid]
                                          :unit-id uid}}})}}
           :state (inc state)
           :next-step :current})
        {:bid {:wait-on #{:solon/check-budget}}
         :state state
         :next-step :current}))]
   {:initial-state 0}))

(defn- make-mc-provider
  [answers-fn]
  (b/scenario
   [(fn [{:keys [event state]}]
      (if (= :solon/evaluate-model (:type event))
        (let [uid (:unit-id event)
              ans ((:answers-fn state) event)]
          {:bid {:wait-on #{:solon/evaluate-model}
                 :bthreads {(keyword "mc-prov" (str (:replies state)))
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/model-evaluated uid]
                                          :unit-id uid
                                          :answers ans}
                                         {:type [:solon/model-failed uid]
                                          :unit-id uid
                                          :error {:type :solon/provider-error
                                                  :message "Simulated outage"}}}})}}
           :state (update state :replies inc)
           :next-step :current})
        {:bid {:wait-on #{:solon/evaluate-model}}
         :state state
         :next-step :current}))]
   {:initial-state {:answers-fn answers-fn
                    :replies 0}}))

;; ---------------------------------------------------------------------------
;; Pavlov Model-Checking Suite
;; ---------------------------------------------------------------------------

(deftest plugin-short-circuit-model-check-test
  (testing "Custom guard plugin short-circuits declarative semantic unit without model call or hot-state leak"
    (let [cfg (config/resolve-config
               {:rules [{:id :semantic-rule
                         :files ["src/**/*.clj"]
                         :questions {:impl {:type :noul :ask "Impl?" :fail [:>= 0.80]}}}]})
          uid [:semantic-rule "src/a.clj"]
          ;; Guard plugin blocks :solon/cache-lookup while awaiting facts, then emits :solon/unit-skipped
          short-circuit-plugin
          (b/scenario
           [{:wait-on #{:solon/facts-extracted}
             :block #{:solon/cache-lookup}}
            (fn [{{:keys [uid]} :state}]
              {:bid {:request #{{:type :solon/unit-skipped
                                 :unit-id uid
                                 :rule-id :semantic-rule
                                 :target {:path "src/a.clj" :scope :file}
                                 :reason :plugin-short-circuit}}
                     :block #{:solon/cache-lookup}
                     :hot true}})]
           {:initial-state {:uid uid}})
          safety-no-model-call
          (b/scenario
           [{:wait-on #{:solon/evaluate-model}}
            {:request #{{:type ::model-called-despite-short-circuit
                         :invariant-violated true}}}])
          result (check/check
                  {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                              [:policy (engine-policy/make-policy-bthread)]
                              [:reporter (engine-reporter/make-reporter-bthread)]
                              [:guard-plugin short-circuit-plugin]]
                   :environment-bthreads [[:starter (single-bid/make-single-bid-bthread
                                                     {:request #{{:type :solon/run-started
                                                                   :config cfg
                                                                   :root "."
                                                                   :dry-run? false
                                                                   :strict? false
                                                                   :expected-plugin-ids #{}}}})]
                                          [:extractor (make-mc-extractor {:files [{:path "src/a.clj" :content "(ns a)"}]})]
                                          [:cache (make-mc-cache {:impl {:type :noul :noul 0.1}})]
                                          [:budget (make-mc-budget)]
                                          [:provider (make-mc-provider (constantly {:impl {:type :noul :noul 0.1}}))]]
                   :safety-bthreads [[:no-model-call safety-no-model-call]]
                   :possible #{:solon/unit-skipped :solon/run-completed}})]
      (is (nil? result) (str "Short-circuit model check failed: " (pr-str result))))))

(deftest awaited-plugin-composition-model-check-test
  (testing "Orchestrator never settles before awaited plugin completes and handles both success & failure"
    (let [cfg (config/resolve-config
               {:rules [{:id :det-rule
                         :files ["src/**/*.clj"]
                         :check {:type :forbid-requires :forbid-ns ["**.db.**"]}}]})
          awaited-plugin
          (b/scenario
           [{:wait-on #{:solon/facts-extracted} :hot true}
            {:request #{{:type :solon/plugin-completed
                         :plugin-id :custom-audit
                         :findings [{:rule-id :custom-audit
                                     :target {:path "src/a.clj" :scope :file}
                                     :severity :warn
                                     :message "Audit notice"}]}
                        {:type :solon/plugin-failed
                         :plugin-id :custom-audit
                         :error {:type :solon/plugin-error
                                 :plugin-id :custom-audit
                                 :message "Audit crash"}}}
             :hot true}])
          safety-settled-after-plugin
          (b/scenario
           [{:wait-on #{:solon/plugin-completed :solon/plugin-failed :solon/units-settled}}
            (fn [{:keys [event]}]
              (if (= :solon/units-settled (:type event))
                {:bid {:request #{{:type ::settled-before-plugin
                                   :invariant-violated true}}}}
                {:bid nil}))])
          result (check/check
                  {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                              [:policy (engine-policy/make-policy-bthread)]
                              [:reporter (engine-reporter/make-reporter-bthread)]]
                   :environment-bthreads [[:starter (single-bid/make-single-bid-bthread
                                                     {:request #{{:type :solon/run-started
                                                                   :config cfg
                                                                   :root "."
                                                                   :dry-run? false
                                                                   :strict? false
                                                                   :expected-plugin-ids #{:custom-audit}}}})]
                                          [:extractor (make-mc-extractor
                                                       {:files [{:path "src/a.clj" :content "(ns a)"}]
                                                        :clojure {:namespaces [{:path "src/a.clj" :ns "a" :location {:line 1 :col 1}}]
                                                                  :requires [] :definitions [] :var-usages [] :errors []}})]
                                          [:custom-audit awaited-plugin]]
                   :safety-bthreads [[:settled-after-plugin safety-settled-after-plugin]]
                   :possible #{:solon/plugin-completed
                               :solon/plugin-failed
                               :solon/run-completed}})]
      (is (nil? result) (str "Awaited plugin model check failed: " (pr-str result))))))

(deftest hybrid-graph-rule-model-check-test
  (testing "Hybrid transitive graph rule terminates cleanly across hit/miss/provider-failure/dry-run"
    (let [cfg (config/resolve-config
               {:rules [{:id :domain-no-db
                         :files ["src/domain/*.clj"]
                         :graph {:edges :require
                                 :include-self false}
                         :questions {:db {:type :noul :ask "DB?" :fail [:>= 0.80]}}}]})
          facts-ev {:files [{:path "src/domain/a.clj" :content "(ns domain.a)"}
                            {:path "src/infra/db.clj" :content "(ns infra.db)"}]
                    :clojure {:namespaces [{:path "src/domain/a.clj" :ns "domain.a" :location {:line 1 :col 1}}
                                           {:path "src/infra/db.clj" :ns "infra.db" :location {:line 1 :col 1}}]
                              :requires [{:path "src/domain/a.clj" :from "domain.a" :to "infra.db"
                                          :location {:line 2 :col 10}}]
                              :definitions [] :var-usages [] :errors []}}
          result (check/check
                  {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                              [:policy (engine-policy/make-policy-bthread)]
                              [:reporter (engine-reporter/make-reporter-bthread)]]
                   :environment-bthreads [[:starter (single-bid/make-single-bid-bthread
                                                     {:request #{{:type :solon/run-started
                                                                   :config cfg
                                                                   :root "."
                                                                   :dry-run? false
                                                                   :strict? false
                                                                   :expected-plugin-ids #{}}
                                                                  {:type :solon/run-started
                                                                   :config cfg
                                                                   :root "."
                                                                   :dry-run? true
                                                                   :strict? false
                                                                   :expected-plugin-ids #{}}}})]
                                          [:extractor (make-mc-extractor facts-ev)]
                                          [:cache (make-mc-cache {:db {:type :noul :noul 0.95}})]
                                          [:budget (make-mc-budget)]
                                          [:provider (make-mc-provider (constantly {:db {:type :noul :noul 0.95}}))]]
                   :possible #{:solon/unit-evaluated
                               :solon/unit-failed
                               :solon/unit-skipped
                               :solon/run-completed}})]
      (is (nil? result) (str "Hybrid graph rule model check failed: " (pr-str result))))))

;; ---------------------------------------------------------------------------
;; Runtime Engine Composition Tests
;; ---------------------------------------------------------------------------

(deftest engine-plugin-short-circuit-after-deterministic-failure-test
  (testing "Guard plugin skips semantic rule when deterministic rule fails for the same file (0 model calls)"
    (let [calls (atom [])
          cfg (config/resolve-config
               {:rules [{:id :no-infra
                         :files ["src/**/*.clj"]
                         :check {:type :forbid-requires :forbid-ns ["**.infra.**"]}}
                        {:id :style-check
                         :files ["src/**/*.clj"]
                         :questions {:clean {:type :noul :ask "Clean?" :warn [:< 0.50]}}}]})
          guard-fn (fn [_ctx]
                     ;; Hold :solon/cache-lookup until :no-infra evaluates;
                     ;; if :no-infra produced findings for that file, short-circuit :style-check!
                     (b/scenario
                      [{:wait-on #{:solon/unit-evaluated}
                        :block #{:solon/cache-lookup}}
                       (fn [{:keys [event]}]
                         (if (and (= :no-infra (:rule-id event))
                                  (seq (:findings event)))
                           (let [path (get-in event [:target :path])]
                             {:bid {:request #{{:type :solon/unit-skipped
                                                :unit-id [:style-check path]
                                                :rule-id :style-check
                                                :target {:path path :scope :file}
                                                :reason :blocked-by-deterministic-failure}}
                                    :block #{:solon/cache-lookup}}})
                           {:bid nil}))]))
          res (engine/run!
               {:config cfg
                :root "."
                :extract-fn (constantly
                             {:files [{:path "src/domain/a.clj" :content "(ns domain.a (:require [app.infra.db]))"}]
                              :clojure {:namespaces [{:path "src/domain/a.clj" :ns "domain.a" :location {:line 1 :col 1}}]
                                        :requires [{:path "src/domain/a.clj" :from "domain.a" :to "app.infra.db"
                                                    :location {:line 1 :col 24}}]
                                        :definitions [] :var-usages [] :errors []}})
                :ai-config (mock/make-mock-ai-config {:calls-atom calls})
                :plugins [{:id :short-circuit-guard :bthread-fn guard-fn :await false}]})]
      (is (= 0 (count @calls)) "Semantic model must not be called when short-circuited")
      (is (= :fail (get-in res [:policy-result :verdict])))
      (is (= 1 (count (get-in res [:policy-result :findings]))))
      (is (= :no-infra (:rule-id (first (get-in res [:policy-result :findings])))))
      (is (= :blocked-by-deterministic-failure
             (:reason (first (get-in res [:policy-result :skipped-units]))))))))

(deftest custom-policy-router-test
  (let [cfg (config/resolve-config
             {:rules [{:id :no-infra
                       :files ["src/**/*.clj"]
                       :severity :warn
                       :check {:type :forbid-requires :forbid-ns ["**.infra.**"]}}]})
        facts {:files [{:path "src/a.clj" :content "(ns a)"}]
               :clojure {:namespaces [{:path "src/a.clj" :ns "a" :location {:line 1 :col 1}}]
                         :requires [{:path "src/a.clj" :from "a" :to "app.infra.db" :location {:line 1 :col 10}}]
                         :definitions [] :var-usages [] :errors []}}]
    (testing "Custom policy router can enforce custom escalation thresholds"
      (let [custom-router (fn [results {:keys [default-route config]}]
                            (let [base (default-route results {})]
                              (if (> (get-in base [:counts :warn]) (:max-warns config 0))
                                (assoc base :verdict :fail :exit-code 1 :escalated-by :custom-router)
                                base)))
            res (engine/run! {:config cfg
                              :root "."
                              :extract-fn (constantly facts)
                              :policy-fn custom-router
                              :policy-config {:max-warns 0}})]
        (is (= :fail (get-in res [:policy-result :verdict])))
        (is (= 1 (get-in res [:policy-result :exit-code])))
        (is (= :custom-router (get-in res [:policy-result :escalated-by])))))

    (testing "Custom policy router throwing an exception fails closed cleanly"
      (let [broken-router (fn [_ _] (throw (ex-info "Boom" {})))
            res (engine/run! {:config cfg
                              :root "."
                              :extract-fn (constantly facts)
                              :policy-fn broken-router})]
        (is (= :fail (get-in res [:policy-result :verdict])))
        (is (= 1 (get-in res [:policy-result :exit-code])))
        (is (= :solon/policy-error (:type (first (get-in res [:policy-result :errors])))))))))
