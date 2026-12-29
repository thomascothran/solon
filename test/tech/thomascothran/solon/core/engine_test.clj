(ns tech.thomascothran.solon.core.engine-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.core.engine.cache :as engine-cache]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.reporter :as engine-reporter]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.provider.mock :as mock]))

(def sample-config
  (config/resolve-config
    {:rules [{:id :pure-rules
              :files ["src/**/rules/**.clj" "!src/**/rules/**/*_test.clj"]
              :questions {:impl {:type :noul
                                 :ask "Uses implementation jargon?"
                                 :warn [:>= 0.50]
                                 :fail [:>= 0.80]
                                 :message "Avoid implementation terms."}}}]}))

;; ---------------------------------------------------------------------------
;; Pavlov Model-Checking Suite (proves safety & liveness over all interleavings)
;; ---------------------------------------------------------------------------

(defn- make-mc-starter
  [cfg]
  (single-bid/make-single-bid-bthread
   {:request #{{:type :solon/run-started :config cfg :root "." :dry-run? true :strict? false}
               {:type :solon/run-started :config cfg :root "." :dry-run? false :strict? false}}}))

(defn- make-mc-extractor
  [files]
  (b/scenario
   [(fn [{:keys [event] {:keys [files]} :state}]
      (if (= :solon/extract-facts (:type event))
        {:bid {:wait-on #{:solon/extract-facts}
               :bthreads {:mc-facts
                          (single-bid/make-single-bid-bthread
                           {:request #{{:type :solon/facts-extracted :files files}}})}}
         :next-step :current}
        {:bid {:wait-on #{:solon/extract-facts}}
         :next-step :current}))]
   {:initial-state {:files files}}))

(defn- make-mc-cache
  [clean-answers]
  (b/scenario
   [(fn [{:keys [event state]}]
      (case (:type event)
        :solon/cache-lookup
        (let [uid (:unit-id event)]
          {:bid {:wait-on #{:solon/cache-lookup :solon/cache-store}
                 :bthreads {(keyword "mc-cache" (str (:replies state)))
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/cache-hit uid] :unit-id uid :answers (:clean-answers state)}
                                         {:type [:solon/cache-miss uid] :unit-id uid}}})}}
           :state (update state :replies inc)
           :next-step :current})

        {:bid {:wait-on #{:solon/cache-lookup :solon/cache-store}}
         :next-step :current}))]
   {:initial-state {:clean-answers clean-answers
                    :replies 0}}))

(defn- make-mc-provider
  [failing-wire-data]
  (b/scenario
   [(fn [{:keys [event state]}]
      (case (:type event)
        :solon/check-budget
        (let [uid (:unit-id event)]
          {:bid {:wait-on #{:solon/check-budget :solon/evaluate-model}
                 :bthreads {(keyword "mc-budget" (str (:replies state)))
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/budget-ok uid] :unit-id uid}
                                         {:type [:solon/budget-exceeded uid]
                                          :unit-id uid
                                          :error {:type :solon/context-budget-exceeded
                                                  :message "Over budget"}}}})}}
           :state (update state :replies inc)
           :next-step :current})

        :solon/evaluate-model
        {:bid {:wait-on #{:solon/check-budget :solon/evaluate-model}
               :bthreads {(keyword "mc-eval" (str (:replies state)))
                          (single-bid/make-single-bid-bthread
                           {:request #{{:type (:success-event-type event)
                                        :call-id (:call-id event)
                                        :data (:failing-wire-data state)}
                                       {:type (:failure-event-type event)
                                        :call-id (:call-id event)
                                        :anomaly {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                                                  :cognitect.anomalies/message "HTTP 503"
                                                  :kind :provider-http-error
                                                  :status 503}}}})}}
         :state (update state :replies inc)
         :next-step :current}

        {:bid {:wait-on #{:solon/check-budget :solon/evaluate-model}}
         :next-step :current}))]
   {:initial-state {:failing-wire-data failing-wire-data
                    :replies 0}}))

(defn- make-safety-no-model-on-dry-run []
  (b/scenario
   [{:wait-on #{:solon/run-started}}
    (fn [{:keys [event]}]
      (if (:dry-run? event)
        {:bid {:wait-on #{:solon/evaluate-model :solon/cache-lookup}}}
        {:bid nil}))
    (fn [{:keys [event]}]
      {:bid {:request #{{:type :invariant/dry-run-called-model-or-cache
                         :invariant-violated true
                         :offending-event event}}}})]))

(defn- make-safety-no-model-on-cache-hit-or-budget-exceeded
  [unit-ids]
  (let [hit-or-exceeded (into #{}
                              (mapcat (fn [uid]
                                        [[:solon/cache-hit uid]
                                         [:solon/budget-exceeded uid]]))
                              unit-ids)
        wait-set (conj hit-or-exceeded :solon/evaluate-model)]
    (b/scenario
     [(fn [{:keys [event state]}]
        (let [{:keys [hit-or-exceeded wait-set seen]} state
              t (:type event)
              uid (:unit-id event)]
          (cond
            (contains? hit-or-exceeded t)
            {:bid {:wait-on wait-set}
             :state (update state :seen conj uid)
             :next-step :current}

            (and (= :solon/evaluate-model t) (contains? seen uid))
            {:bid {:request #{{:type :invariant/model-called-after-cache-hit-or-budget-exceeded
                               :invariant-violated true
                               :unit-id uid}}}}

            :else
            {:bid {:wait-on wait-set}
             :next-step :current})))]
     {:initial-state {:hit-or-exceeded hit-or-exceeded
                      :wait-set wait-set
                      :seen #{}}})))

(defn- make-safety-fail-closed-on-error
  [unit-ids]
  (let [error-types (into #{}
                          (mapcat (fn [uid]
                                    [[:solon/budget-exceeded uid]
                                     [:solon/model-failed uid]]))
                          unit-ids)
        ;; Not :solon/run-completed: it is terminal, so a violation requested
        ;; after it would never be selected.
        wait-set (conj error-types :solon/policy-routed)]
    (b/scenario
     [(fn [{:keys [event state]}]
        (let [{:keys [error-types wait-set errored?]} state
              t (:type event)]
          (cond
            (contains? error-types t)
            {:bid {:wait-on wait-set}
             :state (assoc state :errored? true)
             :next-step :current}

            (= :solon/policy-routed t)
            (if (and errored? (not= :fail (get-in event [:policy-result :verdict])))
              {:bid {:request #{{:type :invariant/failed-open-despite-error
                                 :invariant-violated true
                                 :verdict (get-in event [:policy-result :verdict])}}}}
              {:bid nil})

            :else
            {:bid {:wait-on wait-set}
             :next-step :current})))]
     {:initial-state {:error-types error-types
                      :wait-set wait-set
                      :errored? false}})))

(deftest pavlov-model-check-core-pipeline-test
  (testing "Single-unit full branching: dry-run, cache-hit, cache-miss + budget ok/exceeded + model ok/fail"
    (let [files [{:path "src/app/rules/a.clj" :content "(ns app.rules.a)"}]
          uid [:pure-rules "src/app/rules/a.clj"]
          result (check/check
                   {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                               [:policy (engine-policy/make-policy-bthread)]
                               [:reporter (engine-reporter/make-reporter-bthread)]]
                    :environment-bthreads [[:starter (make-mc-starter sample-config)]
                                           [:extractor (make-mc-extractor files)]
                                           [:cache (make-mc-cache {:impl {:type :noul :noul 0.05}})]
                                           [:provider (make-mc-provider {:impl {:type :noul :noul 0.90}})]]
                    :safety-bthreads [[:no-model-on-dry-run (make-safety-no-model-on-dry-run)]
                                      [:no-model-on-hit-or-overflow (make-safety-no-model-on-cache-hit-or-budget-exceeded #{uid})]
                                      [:fail-closed (make-safety-fail-closed-on-error #{uid})]]
                    :possible #{:solon/unit-skipped
                                [:solon/cache-hit uid]
                                [:solon/budget-exceeded uid]
                                [:solon/model-failed uid]
                                [:solon/model-evaluated uid]
                                :solon/run-completed}})]
      (is (nil? result) (str "Model check reported violations: " (pr-str result)))))

  (testing "Zero matched files terminates cleanly without deadlocks or hot terminal states"
    (let [result (check/check
                   {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                               [:policy (engine-policy/make-policy-bthread)]
                               [:reporter (engine-reporter/make-reporter-bthread)]]
                    :environment-bthreads [[:starter (make-mc-starter sample-config)]
                                           [:extractor (make-mc-extractor [{:path "src/other.clj" :content ""}])]]
                    :safety-bthreads [[:no-model-on-dry-run (make-safety-no-model-on-dry-run)]]
                    :possible #{:solon/run-completed}})]
      (is (nil? result) (str "Zero-match model check failed: " (pr-str result)))))

  (testing "Multiple concurrent units (2 matched files) preserve all safety & liveness properties"
    (let [files [{:path "src/app/rules/a.clj" :content "(ns app.rules.a)"}
                 {:path "src/app/rules/b.clj" :content "(ns app.rules.b)"}]
          uid-a [:pure-rules "src/app/rules/a.clj"]
          uid-b [:pure-rules "src/app/rules/b.clj"]
          uids #{uid-a uid-b}
          live-starter (b/scenario
                        [{:request #{{:type :solon/run-started
                                      :config sample-config
                                      :root "."
                                      :dry-run? false
                                      :strict? false}}}])
          result (check/check
                   {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                               [:policy (engine-policy/make-policy-bthread)]
                               [:reporter (engine-reporter/make-reporter-bthread)]]
                    :environment-bthreads [[:starter live-starter]
                                           [:extractor (make-mc-extractor files)]
                                           [:cache (make-mc-cache {:impl {:type :noul :noul 0.05}})]
                                           [:provider (make-mc-provider {:impl {:type :noul :noul 0.90}})]]
                    :safety-bthreads [[:no-model-on-hit-or-overflow (make-safety-no-model-on-cache-hit-or-budget-exceeded uids)]
                                      [:fail-closed (make-safety-fail-closed-on-error uids)]]
                    :possible #{[:solon/cache-hit uid-a]
                                [:solon/budget-exceeded uid-b]
                                [:solon/model-failed uid-a]
                                [:solon/model-evaluated uid-b]
                                :solon/run-completed}})]
      (is (nil? result) (str "Multi-unit model check failed: " (pr-str result))))))

;; ---------------------------------------------------------------------------
;; Runtime Engine Execution Tests (via pavlov-ai + pavlov.io)
;; ---------------------------------------------------------------------------

(deftest engine-run-end-to-end-with-mock-provider-test
  (let [files [{:path "src/app/rules/clean.clj" :content "(ns app.rules.clean)"}
               {:path "src/app/rules/dirty.clj" :content "(ns app.rules.dirty)"}
               {:path "src/app/rules/dirty_test.clj" :content "(ns app.rules.dirty-test)"}]
        extract-fn (fn [_] files)]

    (testing "evaluates matched files, skips negated test file, routes fail verdict"
      (let [calls (atom [])
            res (engine/run! {:config sample-config
                              :root "."
                              :extract-fn extract-fn
                              :ai-config (mock/make-mock-ai-config
                                           {:calls-atom calls
                                            :responses {[:pure-rules "src/app/rules/clean.clj"] {:impl {:type :noul :noul 0.05}}
                                                        [:pure-rules "src/app/rules/dirty.clj"] {:impl {:type :noul :noul 0.92}}}})})]
        (is (= :fail (get-in res [:policy-result :verdict])))
        (is (= 1 (get-in res [:policy-result :exit-code])))
        (is (= 2 (count @calls)))
        (is (= ["src/app/rules/dirty.clj"]
               (mapv #(get-in % [:target :path]) (get-in res [:policy-result :findings]))))))

    (testing "dry-run makes zero provider calls and passes"
      (let [calls (atom [])
            res (engine/run! {:config sample-config
                              :root "."
                              :dry-run? true
                              :extract-fn extract-fn
                              :ai-config (mock/make-mock-ai-config {:calls-atom calls})})]
        (is (= :pass (get-in res [:policy-result :verdict])))
        (is (= 0 (count @calls)))
        (is (= 2 (get-in res [:policy-result :counts :skipped])))))

    (testing "budget overflow fails closed without calling pavlov-ai provider"
      (let [calls (atom [])
            res (engine/run! {:config sample-config
                              :root "."
                              :extract-fn extract-fn
                              :budget-fn #(decisions/check-budget % {:max-chars 5})
                              :ai-config (mock/make-mock-ai-config {:calls-atom calls})})]
        (is (= :fail (get-in res [:policy-result :verdict])))
        (is (= 0 (count @calls)))
        (is (= 2 (get-in res [:policy-result :counts :errors])))))

    (testing "provider anomaly fails closed"
      (let [res (engine/run! {:config sample-config
                              :root "."
                              :extract-fn extract-fn
                              :ai-config (mock/make-mock-ai-config {:fail-on #{"src/app/rules/dirty.clj"}})})]
        (is (= :fail (get-in res [:policy-result :verdict])))
        (is (= 1 (get-in res [:policy-result :counts :errors])))))

    (testing "in-memory cache seam skips model call on repeated run"
      (let [calls (atom [])
            cache-atom (atom {})
            ai-cfg (mock/make-mock-ai-config {:calls-atom calls})
            run-once (fn []
                       (engine/run! {:config sample-config
                                     :root "."
                                     :extract-fn extract-fn
                                     :cache-bthread (engine-cache/make-noop-cache-bthread cache-atom)
                                     :ai-config ai-cfg}))]
        (run-once)
        (is (= 2 (count @calls)))
        (run-once)
        (is (= 2 (count @calls)) "Second run should hit cache and make zero new model calls")))

    (testing "external and inline contexts flow into structured :state, cache keys, and budget checks"
      (let [ctx-cfg (config/resolve-config
                      {:contexts {:domains {:file "docs/domains.md"}
                                  :note {:text "Keep domains pure."}}
                       :rules [{:id :domain-check
                                :files ["src/app/rules/clean.clj"]
                                :context [:domains :note]
                                :questions {:impl {:type :noul
                                                   :ask "Uses SQL?"
                                                   :fail [:>= 0.80]}}}]})
            seen-inputs (atom [])
            cache-atom (atom {})
            ai-cfg (mock/make-mock-ai-config
                     {:responses (fn [{:keys [input]}]
                                   (swap! seen-inputs conj input)
                                   {:impl {:type :noul :noul 0.05}})})
            run-with-doc (fn [doc-text budget-fn]
                           (engine/run! (cond-> {:config ctx-cfg
                                                 :root "."
                                                 :extract-fn (fn [_]
                                                               {:files [{:path "src/app/rules/clean.clj"
                                                                         :content "(ns clean)"}]
                                                                :contexts {{:file "docs/domains.md"} doc-text}})
                                                 :cache-bthread (engine-cache/make-noop-cache-bthread cache-atom)
                                                 :ai-config ai-cfg}
                                          budget-fn (assoc :budget-fn budget-fn))))]
        (run-with-doc "# Domains v1" nil)
        (is (= 1 (count @seen-inputs)))
        (is (= {:target {:path "src/app/rules/clean.clj"
                         :scope :file
                         :content "(ns clean)"}
                :context {:domains "# Domains v1"
                          :note "Keep domains pure."}}
               (:state (first @seen-inputs))))

        ;; Identical context hits in-memory cache
        (run-with-doc "# Domains v1" nil)
        (is (= 1 (count @seen-inputs)))

        ;; Updated context invalidates in-memory cache
        (run-with-doc "# Domains v2" nil)
        (is (= 2 (count @seen-inputs)))
        (is (= "# Domains v2" (get-in (second @seen-inputs) [:state :context :domains])))

        ;; Oversized context fails closed in budget check without calling model
        (let [res (run-with-doc (apply str (repeat 400 "x"))
                                #(decisions/check-budget % {:max-chars 200}))]
          (is (= :fail (get-in res [:policy-result :verdict])))
          (is (= 1 (get-in res [:policy-result :counts :errors])))
          (is (= 2 (count @seen-inputs)) "Budget overflow must not call model"))))))

(deftest engine-preserves-answers-and-usage-on-evaluated-units-test
  (testing "evaluated-units retains :answers (live and cached) even when no findings trip, plus :usage when supplied"
    (let [cache-atom (atom {})
          custom-handler (fn [{:keys [event on-complete!]}]
                           (on-complete!
                             {:event {:type (:success-event-type event)
                                      :call-id (:call-id event)
                                      :data {:impl {:type :noul :noul 0.12}}
                                      :usage {:input-tokens 42 :output-tokens 3}}}))
          run-once #(engine/run! {:config sample-config
                                  :root "."
                                  :extract-fn (fn [_] [{:path "src/app/rules/clean.clj" :content "(ns clean)"}])
                                  :cache-bthread (engine-cache/make-noop-cache-bthread cache-atom)
                                  :ai-handler custom-handler})
          r1 (run-once)
          u1 (first (get-in r1 [:policy-result :evaluated-units]))
          r2 (run-once)
          u2 (first (get-in r2 [:policy-result :evaluated-units]))]
      (is (= :pass (get-in r1 [:policy-result :verdict])))
      (is (empty? (get-in r1 [:policy-result :findings])))
      (is (= {:impl {:type :noul :noul 0.12}} (:answers u1)))
      (is (= {:input-tokens 42 :output-tokens 3} (:usage u1)))
      (is (false? (:cached? u1)))
      (is (true? (:cached? u2)))
      (is (= {:impl {:type :noul :noul 0.12}} (:answers u2))))))
