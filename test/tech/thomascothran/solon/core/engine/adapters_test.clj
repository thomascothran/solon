(ns tech.thomascothran.solon.core.engine.adapters-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bp]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.io :as io]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.cache :as cache]
            [tech.thomascothran.solon.core.engine.provider :as provider]
            [tech.thomascothran.solon.provider.mock :as mock]))

(defn- request-lookup
  [{{:keys [uid rule]} :state}]
  {:bid {:request #{{:type :solon/cache-lookup :unit-id uid :rule rule :state "code"}}}})

(defn- await-lookup-reply
  [{{:keys [uid]} :state}]
  {:bid {:wait-on #{[:solon/cache-miss uid] [:solon/cache-hit uid]}}})

(deftest cache-bthreads-lookup-and-store-test
  (testing "lookup misses initially with addressed event, store persists, subsequent lookup hits"
    (let [uid [:r "a.clj"]
          rule {:id :r :questions {:q {:type :noul :ask "Question?"}}}
          mem (atom {})
          driver (b/scenario
                  [request-lookup
                   await-lookup-reply
                   (fn [{:keys [event] {:keys [uid rule] :as state} :state}]
                     {:bid {:request #{{:type :solon/cache-store
                                        :unit-id uid
                                        :rule rule
                                        :state "code"
                                        :answers {:q {:type :noul :noul 0.1}}}}}
                      :state (assoc state :first-outcome (:type event))})
                   request-lookup
                   await-lookup-reply
                   (fn [{:keys [event state]}]
                     {:bid {:request #{{:type ::done
                                        :terminal true
                                        :first-outcome (:first-outcome state)
                                        :second-outcome (:type event)
                                        :answers (:answers event)}}}})]
                  {:initial-state {:uid uid :rule rule}})
          terminal @(bp/execute! (into [[:driver driver]] (cache/make-noop-cache-bthreads mem))
                                 {:kill-after 5000})]
      (is (= [:solon/cache-miss uid] (:first-outcome terminal)))
      (is (= [:solon/cache-hit uid] (:second-outcome terminal)))
      (is (= {:q {:type :noul :noul 0.1}} (:answers terminal))))))

(deftest budget-and-pavlov-ai-io-adapter-test
  (testing "budget exception produces addressed :solon/budget-exceeded and pavlov-ai failure produces :solon/model-failed"
    (let [rule {:id :r
                :scope :file
                :questions {:q {:type :noul :ask "Question?"}}}
          budget-fn (fn [{:keys [target]}]
                      (if (= "boom.clj" (:path target))
                        (throw (ex-info "Budget boom" {:type :solon/context-budget-exceeded}))
                        {:ok? true}))
          handler (ai/make-handler (mock/make-mock-ai-config {:fail-on #{"ok.clj"}}))
          driver (b/scenario
                  [(fn [{{:keys [rule]} :state}]
                     {:bid {:request #{{:type :solon/check-budget :unit-id :u1 :rule rule :target {:path "boom.clj"} :state "x"}}}})
                   {:wait-on #{[:solon/budget-ok :u1] [:solon/budget-exceeded :u1]}}
                   (fn [{:keys [event] {:keys [rule] :as state} :state}]
                     {:bid {:request #{{:type :solon/check-budget :unit-id :u2 :rule rule :target {:path "ok.clj"} :state "x"}}}
                      :state (assoc state :u1-budget event)})
                   {:wait-on #{[:solon/budget-ok :u2] [:solon/budget-exceeded :u2]}}
                   (fn [{:keys [event] {:keys [rule] :as state} :state}]
                     {:bid {:request #{{:type :solon/evaluate-model
                                        :unit-id :u2
                                        :call-id :u2
                                        :input (decisions/build-input {:rule rule :target {:path "ok.clj"} :state "x"})
                                        :schema (decisions/build-answer-schema rule)
                                        :success-event-type [:solon/model-evaluated :u2]
                                        :failure-event-type [:solon/model-failed :u2]
                                        :provider-options {:solon/rule-id :r :solon/target {:path "ok.clj"}}}}}
                      :state (assoc state :u2-budget event)})
                   {:wait-on #{[:solon/model-evaluated :u2] [:solon/model-failed :u2]}}
                   (fn [{:keys [event state]}]
                     {:bid {:request #{{:type ::done
                                        :terminal true
                                        :u1-budget (:u1-budget state)
                                        :u2-budget (:u2-budget state)
                                        :u2-eval event}}}})]
                  {:initial-state {:rule rule}})
          terminal @(bp/execute! [[:driver driver]
                                  [:budget (provider/make-budget-check-bthread budget-fn)]]
                                 {:subscribers {:ai (io/make-subscriber! {:solon/evaluate-model handler})}
                                  :terminate-on-deadlock false
                                  :kill-after 5000})]
      (is (= [:solon/budget-exceeded :u1] (get-in terminal [:u1-budget :type])))
      (is (= "Budget boom" (get-in terminal [:u1-budget :error :message])))
      (is (= [:solon/budget-ok :u2] (get-in terminal [:u2-budget :type])))
      (is (= [:solon/model-failed :u2] (get-in terminal [:u2-eval :type])))
      (is (= :mock-failure (get-in terminal [:u2-eval :anomaly :kind]))))))
