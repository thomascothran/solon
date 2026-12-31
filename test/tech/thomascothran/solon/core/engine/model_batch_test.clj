(ns tech.thomascothran.solon.core.engine.model-batch-test
  "Proves that rules sharing one decision-model state share one call, that state
   is never widened to do so, and that rules stay isolated from each other."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.solon.cache.fs :as cache-fs]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.core.engine.cache :as engine-cache]
            [tech.thomascothran.solon.core.engine.model-batch :as model-batch]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.provider :as provider]
            [tech.thomascothran.solon.core.engine.reporter :as engine-reporter]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.provider.mock :as mock]))

(def files [{:path "src/a.clj" :content "(ns a)"}])

(defn- noul-rule
  [id ask & {:as extra}]
  (merge {:id id
          :files ["src/**/*.clj"]
          :questions {:q {:type :noul :ask ask :fail [:>= 0.80]}}}
         extra))

(defn- resolve-rules
  [& rules]
  (config/resolve-config {:rules (vec rules)}))

(defn- run
  [cfg opts]
  (engine/run! (merge {:config cfg
                       :root "."
                       :extract-fn (constantly files)
                       :kill-after 5000}
                      opts)))

(defn- recording-handler
  "An ai-handler recording each request event. RESPOND returns {:data ...} or
   {:anomaly ...} for a request event."
  [events respond]
  (fn [{:keys [event on-complete!]}]
    (swap! events conj event)
    (let [outcome (respond event)]
      (on-complete! {:event (assoc outcome
                                   :type (if (:data outcome)
                                           (:success-event-type event)
                                           (:failure-event-type event))
                                   :call-id (:call-id event))}))))

(defn- answer-by-ask
  "Answer each noul question from {ask probability}, so answers prove routing."
  [ask->p]
  (fn [event]
    {:data (update-vals (get-in event [:input :questions])
                        (fn [q] {:type :noul :noul (get ask->p (:instructions q))}))}))

(defn- answers-by-rule
  [res]
  (into {} (map (juxt :rule-id #(update-vals (:answers %) :noul)))
        (get-in res [:policy-result :evaluated-units])))

(deftest rules-sharing-a-state-share-one-call-test
  (testing "same file and context: one call, with answers routed back to each rule"
    (let [events (atom [])
          res (run (resolve-rules (noul-rule :docs "Docs ok?")
                                  (noul-rule :errors "Swallows errors?")
                                  (noul-rule :io "Does IO?"))
                {:ai-handler (recording-handler events (answer-by-ask {"Docs ok?" 0.1
                                                                       "Swallows errors?" 0.9
                                                                       "Does IO?" 0.3}))})]
      (is (= 1 (count @events)))
      (is (= {:docs {:q 0.1} :errors {:q 0.9} :io {:q 0.3}} (answers-by-rule res)))
      (is (= [:errors] (map :rule-id (get-in res [:policy-result :findings]))))
      (is (= #{[:docs "src/a.clj"] [:errors "src/a.clj"] [:io "src/a.clj"]}
             (set (:unit-ids (first @events)))))))

  (testing "a rule with extra context keeps its own call and nobody else sees that context"
    (let [events (atom [])]
      (run (resolve-rules (noul-rule :docs "Docs ok?")
                          (noul-rule :errors "Swallows errors?")
                          (noul-rule :layer "Right layer?" :context {:arch {:text "# Architecture"}}))
        {:ai-handler (recording-handler events (answer-by-ask {"Docs ok?" 0.1
                                                               "Swallows errors?" 0.1
                                                               "Right layer?" 0.1}))})
      (is (= {nil #{"Docs ok?" "Swallows errors?"}
              {:arch "# Architecture"} #{"Right layer?"}}
             (into {} (map (fn [{:keys [input]}]
                             [(get-in input [:state :context])
                              (set (map :instructions (vals (:questions input))))]))
                   @events)))))

  (testing "different targets and different models never share a call"
    (let [unit (fn [id path model]
                 {:unit-id [id path]
                  :rule (cond-> {:id id :scope :file :questions {:q {:type :noul :ask "?"}}}
                          model (assoc :model model))
                  :target {:path path :scope :file}
                  :content "(ns a)"})]
      (is (= {} (model-batch/batch-keys [(unit :a "a.clj" nil) (unit :b "b.clj" nil)])))
      (is (= {} (model-batch/batch-keys [(unit :a "a.clj" nil) (unit :b "a.clj" "other")])))
      (is (= {[:a "a.clj"] [:a "a.clj"] [:b "a.clj"] [:a "a.clj"]}
             (model-batch/batch-keys [(unit :a "a.clj" "m") (unit :b "a.clj" "m")]))))))

(deftest fn-and-public-fn-rules-share-calls-for-public-functions-test
  (let [definition (fn [sym private? line]
                     {:path "src/a.clj" :ns "a" :symbol sym :kind :defn
                      :private? private? :callable? true :arglists ["[x]"]
                      :source (str "(defn " sym " [x] x)")
                      :location {:line line :col 1 :end-line line :end-col 20}})
        events (atom [])
        res (run (resolve-rules (noul-rule :all-fns "Errors?" :scope :fn)
                                (noul-rule :public-fns "Docs?" :scope :public-fn))
              {:extract-fn (constantly
                            {:files files
                             :clojure {:namespaces [] :requires [] :var-usages [] :errors []
                                       :definitions [(definition "a/open" false 2)
                                                     (definition "a/hidden" true 3)]}})
               :ai-handler (recording-handler events (answer-by-ask {"Errors?" 0.9 "Docs?" 0.2}))})]
    (testing "findings still report the rule's own scope"
      (is (= #{["a/open" :fn] ["a/hidden" :fn]}
             (set (map (comp (juxt :symbol :scope) :target)
                       (get-in res [:policy-result :findings]))))))
    (testing "the model is told each function's visibility, not the rule's scope"
      (is (= {["a/open" :public-fn] #{"Errors?" "Docs?"}
              ["a/hidden" :fn] #{"Errors?"}}
             (into {} (map (fn [{:keys [input]}]
                             [((juxt :symbol :scope) (get-in input [:state :target]))
                              (set (map :instructions (vals (:questions input))))]))
                   @events))))
    (is (= 2 (count @events)))
    (is (= {:all-fns 2 :public-fns 1}
           (frequencies (map :rule-id (get-in res [:policy-result :evaluated-units])))))))

(deftest call-graph-rules-label-functions-by-visibility-test
  (let [definition (fn [sym private? line]
                     {:path "src/a.clj" :ns "a" :symbol sym :kind :defn
                      :private? private? :callable? true :arglists ["[x]"]
                      :source (str "(defn " sym " [x] x)")
                      :location {:line line :col 1 :end-line line :end-col 20}})
        events (atom [])
        res (run (resolve-rules (noul-rule :pure "IO?" :scope :fn :graph {:edges :call})
                                (noul-rule :docs "Docs?" :scope :public-fn))
              {:extract-fn (constantly
                            {:files files
                             :clojure {:namespaces [] :requires [] :errors []
                                       :var-usages [{:path "src/a.clj" :from-ns "a" :from-var "open"
                                                     :to-ns "a" :to-var "hidden"
                                                     :location {:line 2 :col 5}}]
                                       :definitions [(definition "a/open" false 2)
                                                     (definition "a/hidden" true 3)]}})
               :ai-handler (recording-handler events (answer-by-ask {"IO?" 0.9 "Docs?" 0.2}))})]
    (testing "the model is told each function's visibility, so ordinary rules can share the call"
      (is (= {["a/open" :public-fn] #{"IO?" "Docs?"}
              ["a/hidden" :fn] #{"IO?"}}
             (into {} (map (fn [{:keys [input]}]
                             [((juxt :symbol :scope) (get-in input [:state :target]))
                              (set (map :instructions (vals (:questions input))))]))
                   @events)))
      (is (= 2 (count @events))))
    (testing "findings report the rule's own scope and each function's visibility"
      (is (= #{["a/open" :fn false] ["a/hidden" :fn true]}
             (set (map (comp (juxt :symbol :scope :private?) :target)
                       (get-in res [:policy-result :findings]))))))))

(deftest graph-rules-share-calls-for-the-same-leaf-test
  (let [events (atom [])
        res (run (resolve-rules (noul-rule :no-http "HTTP?" :graph {:edges :require})
                                (noul-rule :no-db "DB?" :graph {:edges :require}))
              {:extract-fn (constantly
                            {:files files
                             :clojure {:namespaces [{:path "src/a.clj" :ns "a" :location {:line 1 :col 1}}]
                                       :requires [] :definitions [] :var-usages [] :errors []}})
               :ai-handler (recording-handler events (answer-by-ask {"HTTP?" 0.1 "DB?" 0.95}))})]
    (is (= 1 (count @events)))
    (is (= [:no-db] (distinct (map :rule-id (get-in res [:policy-result :findings])))))))

(deftest mock-fixtures-address-rules-inside-a-shared-call-test
  (let [calls (atom [])
        res (run (resolve-rules (noul-rule :docs "Docs ok?") (noul-rule :errors "Errors?"))
              {:ai-config (mock/make-mock-ai-config
                           {:calls-atom calls
                            :responses {:docs {:q {:type :noul :noul 0.2}}
                                        [:errors "src/a.clj"] {:q {:type :noul :noul 0.9}}}})})]
    (is (= 1 (count @calls)))
    (is (= #{:docs :errors} (set (:rule-ids (first @calls)))))
    (is (= {:docs {:q 0.2} :errors {:q 0.9}} (answers-by-rule res)))))

(deftest one-bad-question-does-not-fail-its-neighbours-test
  (let [cfg (resolve-rules (noul-rule :good "Good?") (noul-rule :bad "Bad?"))
        asks-bad? (fn [event] (some #(= "Bad?" (:instructions %))
                                    (vals (get-in event [:input :questions]))))
        failing-with (fn [events category]
                       (recording-handler
                        events
                        (fn [event]
                          (if (asks-bad? event)
                            {:anomaly {:cognitect.anomalies/category category
                                       :cognitect.anomalies/message "rejected"}}
                            ((answer-by-ask {"Good?" 0.1}) event)))))]
    (testing "a rejected shared request is asked again rule by rule"
      (let [events (atom [])
            res (run cfg {:ai-handler (failing-with events :cognitect.anomalies/incorrect)})]
        (is (= 3 (count @events)) "one shared call, then one per rule")
        (is (= {:good {:q 0.1}} (answers-by-rule res)))
        (is (= [:bad] (map :rule-id (get-in res [:policy-result :errors]))))
        (is (= :fail (get-in res [:policy-result :verdict])))))

    (testing "an outage fails every rule closed without extra calls"
      (let [events (atom [])
            res (run cfg {:ai-handler (failing-with events :cognitect.anomalies/unavailable)})]
        (is (= 1 (count @events)))
        (is (= #{:good :bad} (set (map :rule-id (get-in res [:policy-result :errors])))))
        (is (= :fail (get-in res [:policy-result :verdict])))))))

(deftest call-size-limits-test
  (let [cfg (apply resolve-rules
                   (map #(noul-rule (keyword (str "r" %)) (str "Question " % "?")) (range 4)))
        sizes (fn [cfg opts]
                (let [events (atom [])
                      res (run cfg (assoc opts :ai-handler
                                          (recording-handler
                                           events
                                           (fn [event]
                                             {:data (update-vals (get-in event [:input :questions])
                                                                 (constantly {:type :noul :noul 0.1}))}))))]
                  (is (= :pass (get-in res [:policy-result :verdict])))
                  (mapv #(count (get-in % [:input :questions])) @events)))]
    (testing "a batch that would break the caller's budget splits instead of failing"
      (is (= [2 2] (sizes cfg {:budget-fn (fn [{:keys [rule]}]
                                            {:ok? (<= (count (:questions rule)) 2)})}))))
    (testing "the 256-question limit splits between rules, never inside one"
      (let [big (fn [id] {:id id
                          :files ["src/**/*.clj"]
                          :questions (into {} (map (fn [i] [(keyword (str "q" i)) {:type :noul :ask "?" :fail [:>= 0.8]}]))
                                           (range 200))})]
        (is (= [200 200] (sizes (resolve-rules (big :a) (big :b)) {})))))
    (testing "pooled question text is capped so a batch cannot outgrow the model's request limit"
      (let [long-ask (apply str (repeat (quot decisions/max-batch-question-bytes 2) "x"))]
        (is (= [1 1] (sizes (resolve-rules (noul-rule :a long-ask) (noul-rule :b long-ask)) {})))))))

(deftest editing-one-question-only-asks-that-question-test
  (let [tmp-dir (str (fs/create-temp-dir {:prefix "solon-question-cache-"}))
        rule (fn [second-ask]
               {:id :r
                :files ["src/**/*.clj"]
                :questions {:a {:type :noul :ask "A?"}
                            :b {:type :noul :ask second-ask}}
                :verdict {:fail [:and [:>= :a 0.5] [:>= :b 0.5]]}
                :message "Both."})
        mem (atom {})
        caches {:disk #(cache-fs/make-fs-cache-bthread {:cache-dir tmp-dir :provider :solon/mock :model "m"})
                :memory #(engine-cache/make-noop-cache-bthread mem)}]
    (try
      (doseq [[label make-cache] caches]
        (testing (str label " cache")
          (let [events (atom [])
                handler (recording-handler events (answer-by-ask {"A?" 0.9 "B?" 0.1 "B, really?" 0.9}))
                asked #(mapv (fn [e] (set (map :instructions (vals (get-in e [:input :questions]))))) @events)
                go #(run (resolve-rules (rule %)) {:ai-handler handler :cache-bthread (make-cache)})]
            (is (= :pass (get-in (go "B?") [:policy-result :verdict])))
            (is (= :fail (get-in (go "B, really?") [:policy-result :verdict]))
                "the verdict combines the cached and the fresh answer")
            (is (= [#{"A?" "B?"} #{"B, really?"}] (asked)))
            (is (= 1 (get-in (go "B, really?") [:policy-result :counts :cached])))
            (is (= 1 (get-in (go "B?") [:policy-result :counts :cached])) "the old answer is still cached")
            (is (= 2 (count @events))))))
      (finally (fs/delete-tree tmp-dir)))))

(deftest guard-plugins-compose-with-batches-test
  (let [cfg (resolve-rules (noul-rule :cheap "Cheap?") (noul-rule :costly "Costly?") (noul-rule :other "Other?"))
        costly-uid [:costly "src/a.clj"]
        skip {:type :solon/unit-skipped :unit-id costly-uid :rule-id :costly
              :target {:path "src/a.clj" :scope :file} :reason :guard}
        respond (answer-by-ask {"Cheap?" 0.1 "Costly?" 0.1 "Other?" 0.1})
        go (fn [events guard]
             (run cfg {:ai-handler (recording-handler events respond)
                       :plugins [{:id :guard :bthread-fn (constantly guard) :await false}]}))
        asked (fn [events] (mapv #(set (map :instructions (vals (get-in % [:input :questions])))) @events))]
    (testing "a unit skipped while its batch is held back is left out of the call"
      (let [events (atom [])
            res (go events (b/scenario
                            [{:wait-on #{:solon/model-batch-closed} :block #{:solon/evaluate-model}}
                             (fn [{{:keys [skip]} :state}]
                               {:bid {:request #{skip} :block #{:solon/evaluate-model}}})]
                            {:initial-state {:skip skip}}))]
        (is (= [#{"Cheap?" "Other?"}] (asked events)))
        (is (= [costly-uid] (map :unit-id (get-in res [:policy-result :skipped-units]))))
        (is (= :pass (get-in res [:policy-result :verdict])))))

    (testing "a guard may hold sibling lookups until one rule settles without deadlocking"
      (let [events (atom [])
            res (go events (b/scenario
                            [{:wait-on #{:solon/cache-lookup}}
                             {:wait-on #{:solon/unit-evaluated} :block #{:solon/cache-lookup}}]))]
        (is (= [1 2] (map count (asked events))))
        (is (= 3 (get-in res [:policy-result :counts :evaluated])))))))

;; ---------------------------------------------------------------------------
;; Model checking: every interleaving of two rules sharing one state
;; ---------------------------------------------------------------------------

(defn- make-mc-cache []
  (b/scenario
   [{:wait-on #{:solon/cache-lookup}}
    (fn [{:keys [event]}]
      (let [uid (:unit-id event)]
        {:bid {:wait-on #{:solon/cache-lookup}
               :bthreads {[::cache uid]
                          (single-bid/make-single-bid-bthread
                           {:request #{{:type [:solon/cache-hit uid] :unit-id uid
                                        :answers {:q {:type :noul :noul 0.1}}}
                                       {:type [:solon/cache-miss uid] :unit-id uid}}})}}
         :next-step :current}))]))

(defn- make-mc-model []
  (b/scenario
   [{:wait-on #{:solon/evaluate-model}}
    (fn [{:keys [event]}]
      (let [failure (fn [category]
                      {:type (:failure-event-type event)
                       :call-id (:call-id event)
                       :anomaly {:cognitect.anomalies/category category}})]
        {:bid {:wait-on #{:solon/evaluate-model}
               :bthreads {[::model (:call-id event)]
                          (single-bid/make-single-bid-bthread
                           {:request #{{:type (:success-event-type event)
                                        :call-id (:call-id event)
                                        :data (update-vals (get-in event [:input :questions])
                                                           (constantly {:type :noul :noul 0.1}))}
                                       (failure :cognitect.anomalies/incorrect)
                                       (failure :cognitect.anomalies/unavailable)}})}}
         :next-step :current}))]))

(defn- make-safety-settles-once []
  (b/scenario
   [{:wait-on #{:solon/unit-evaluated :solon/unit-failed :solon/unit-skipped}}
    (fn [{:keys [event state]}]
      (if (contains? state (:unit-id event))
        {:bid {:request #{{:type ::settled-twice :invariant-violated true}}}}
        {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-failed :solon/unit-skipped}}
         :state (conj state (:unit-id event))
         :next-step :current}))]
   {:initial-state #{}}))

(defn- make-safety-failure-never-passes []
  (b/scenario
   [{:wait-on #{:solon/unit-failed}}
    ;; Not :solon/run-completed: it is terminal, so a violation requested after
    ;; it would never be selected.
    {:wait-on #{:solon/policy-routed}}
    (fn [{:keys [event]}]
      (if (= :fail (get-in event [:policy-result :verdict]))
        {:bid nil}
        {:bid {:request #{{:type ::failed-open :invariant-violated true}}}}))]))

(deftest batcher-alone-model-check-test
  (testing "in every interleaving, even without lowest priority, each unit gets one outcome"
    (let [unit (fn [id]
                 {:unit-id id
                  :batch-key :a
                  :rule {:id id :scope :file :questions {:q {:type :noul :ask (name id)}}}
                  :target {:path "a.clj" :scope :file}
                  :content "(ns a)"})
          outcomes (into #{} (mapcat (fn [id] [[:solon/model-evaluated id] [:solon/model-failed id]])) [:a :b])
          ;; Stands in for a declarative unit: ask, await the outcome, settle.
          asker (fn [id]
                  (b/scenario
                   [(fn [{{:keys [id unit]} :state}]
                      {:bid {:request #{{:type :solon/model-requested :unit-id id :unit unit}} :hot true}})
                    (fn [{{:keys [id]} :state}]
                      {:bid {:wait-on #{[:solon/model-evaluated id] [:solon/model-failed id]} :hot true}})
                    (fn [{:keys [event] {:keys [id]} :state}]
                      {:bid {:request #{{:type (if (= [:solon/model-evaluated id] (:type event))
                                                 :solon/unit-evaluated
                                                 :solon/unit-failed)
                                         :unit-id id}}
                             :hot true}})]
                   {:initial-state {:id id :unit (unit id)}}))
          one-outcome-each (b/scenario
                            [(fn [{{:keys [outcomes]} :state}]
                               {:bid {:wait-on outcomes}})
                             (fn [{:keys [event] {:keys [outcomes seen] :as state} :state}]
                               (let [id (second (:type event))]
                                 (if (contains? seen id)
                                   {:bid {:request #{{:type ::two-outcomes :invariant-violated true}}}}
                                   {:bid {:wait-on outcomes}
                                    :state (update state :seen conj id)
                                    :next-step :current})))]
                            {:initial-state {:outcomes outcomes :seen #{}}})
          finish (b/scenario
                  [{:wait-on #{:solon/unit-evaluated :solon/unit-failed}}
                   {:wait-on #{:solon/unit-evaluated :solon/unit-failed}}
                   {:request #{{:type ::done :terminal true}}}])
          result (check/check
                  {:bthreads {:batcher (model-batch/make-model-batcher-bthread)}
                   :environment-bthreads {:a (asker :a) :b (asker :b)
                                          :model (make-mc-model) :finish finish}
                   :safety-bthreads {:one-outcome-each one-outcome-each}
                   :possible (into #{[:solon/model-evaluated [:solon/batch :a :b]] ::done} outcomes)})]
      (is (nil? result) (pr-str (dissoc result :path))))))

(deftest shared-call-model-check-test
  (let [cfg (resolve-rules (noul-rule :a "A?") (noul-rule :b "B?"))
        uids [[:a "src/a.clj"] [:b "src/a.clj"]]
        call-id (into [:solon/batch] uids)
        result (check/check
                {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                            [:budget (provider/make-budget-check-bthread)]
                            [:policy (engine-policy/make-policy-bthread)]
                            [:reporter (engine-reporter/make-reporter-bthread)]
                            ;; check/check ranks these below the environment, as
                            ;; engine/run! ranks the batcher below everything.
                            [:model-batcher (model-batch/make-model-batcher-bthread)]]
                 :environment-bthreads [[:starter (single-bid/make-single-bid-bthread
                                                   {:request #{{:type :solon/run-started
                                                                :config cfg :root "."
                                                                :dry-run? false :strict? false}}})]
                                        [:extractor (b/scenario
                                                     [{:wait-on #{:solon/extract-facts}}
                                                      {:request #{{:type :solon/facts-extracted :files files}}}])]
                                        [:cache (make-mc-cache)]
                                        [:model (make-mc-model)]]
                 :safety-bthreads [[:settles-once (make-safety-settles-once)]
                                   [:fails-closed (make-safety-failure-never-passes)]]
                 :possible #{[:solon/model-evaluated call-id]
                             [:solon/model-failed call-id]
                             [:solon/model-evaluated (first uids)]
                             [:solon/model-failed (second uids)]
                             :solon/run-completed}})]
    (is (nil? result) (pr-str (select-keys result [:safety-violations :deadlocks :livelocks :liveness-violation :impossible :truncated])))))
