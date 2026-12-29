(ns tech.thomascothran.solon.core.engine.declarative-unit-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine.declarative-unit :as declarative-unit]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]))

(def sample-rule
  (-> (config/resolve-config
        {:rules [{:id :pure-rules
                  :files ["src/**/rules/**.clj"]
                  :questions {:impl {:type :noul
                                     :ask "Uses implementation jargon?"
                                     :warn [:>= 0.50]
                                     :fail [:>= 0.80]
                                     :message "Avoid implementation terms."}}}]})
      :rules
      first))

(defn- make-unit
  [path & {:keys [scope dry-run?] :or {scope :file dry-run? false}}]
  {:unit-id [(:id sample-rule) path]
   :rule (assoc sample-rule :scope scope)
   :target {:path path :scope scope}
   :content "(ns app.rules.sample)"
   :dry-run? dry-run?})

(defn- make-unit-terminator
  "Test-only terminator that ends the isolated model check once every expected
   unit-id has emitted a settlement event."
  [expected-ids]
  (b/scenario
   [{:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
     :hot true}
    (fn [{:keys [event state]}]
      (let [next-state (update state :settled conj (:unit-id event))]
        (if (= (:settled next-state) (:expected-ids next-state))
          {:bid {:request #{{:type ::all-units-settled :terminal true}}}
           :state next-state}
          {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}
                 :hot true}
           :state next-state
           :next-step :current})))]
   {:initial-state {:expected-ids expected-ids
                    :settled #{}}}))

(defn- make-env-cache
  [answers]
  (b/scenario
   [{:wait-on #{:solon/cache-lookup}}
    (fn [{:keys [event state]}]
      (let [uid (:unit-id event)]
        {:bid {:wait-on #{:solon/cache-lookup}
               :bthreads {[::env-cache (:replies state)]
                          (single-bid/make-single-bid-bthread
                           {:request #{{:type [:solon/cache-hit uid] :unit-id uid :answers (:answers state)}
                                       {:type [:solon/cache-miss uid] :unit-id uid}}})}}
         :state (update state :replies inc)
         :next-step :current}))]
   {:initial-state {:answers answers
                    :replies 0}}))

(defn- make-env-provider
  [wire-data]
  (b/scenario
   [{:wait-on #{:solon/check-budget :solon/evaluate-model}}
    (fn [{:keys [event state]}]
      (let [uid (:unit-id event)]
        (case (:type event)
          :solon/check-budget
          {:bid {:wait-on #{:solon/check-budget :solon/evaluate-model}
                 :bthreads {[::env-budget (:replies state)]
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type [:solon/budget-ok uid] :unit-id uid}
                                         {:type [:solon/budget-exceeded uid]
                                          :unit-id uid
                                          :error {:message "Over budget"}}}})}}
           :state (update state :replies inc)
           :next-step :current}

          :solon/evaluate-model
          {:bid {:wait-on #{:solon/check-budget :solon/evaluate-model}
                 :bthreads {[::env-eval (:replies state)]
                            (single-bid/make-single-bid-bthread
                             {:request #{{:type (:success-event-type event)
                                          :call-id (:call-id event)
                                          :data (:wire-data state)}
                                         {:type (:failure-event-type event)
                                          :call-id (:call-id event)
                                          :anomaly {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                                                    :cognitect.anomalies/message "HTTP 503"
                                                    :kind :provider-http-error
                                                    :status 503}}}})}}
           :state (update state :replies inc)
           :next-step :current})))]
   {:initial-state {:wire-data wire-data
                    :replies 0}}))

(defn- make-safety-single-settlement-per-unit []
  (b/scenario
   [{:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}}
    (fn [{:keys [event state]}]
      (let [uid (:unit-id event)]
        (if (contains? state uid)
          {:bid {:request #{{:type :invariant/duplicate-unit-settlement
                             :invariant-violated true
                             :unit-id uid}}}}
          {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-skipped :solon/unit-failed}}
           :state (conj state uid)
           :next-step :current})))]
   {:initial-state #{}}))

(defn- make-safety-cache-store-only-after-model-evaluated
  [unit-ids]
  (let [eval-types (set (map (fn [uid] [:solon/model-evaluated uid]) unit-ids))
        wait-set (conj eval-types :solon/cache-store)]
    (b/scenario
     [(fn [{{:keys [wait-set]} :state}]
        {:bid {:wait-on wait-set}})
      (fn [{:keys [event state]}]
        (let [{:keys [wait-set evaluated]} state
              t (:type event)]
          (if (= :solon/cache-store t)
            (let [uid (:unit-id event)]
              (if (contains? evaluated uid)
                {:bid {:wait-on wait-set}
                 :state state
                 :next-step :current}
                {:bid {:request #{{:type :invariant/cache-store-without-model-eval
                                   :invariant-violated true
                                   :unit-id uid}}}}))
            (let [uid (:call-id event)]
              {:bid {:wait-on wait-set}
               :state (update state :evaluated conj uid)
               :next-step :current}))))]
     {:initial-state {:wait-set wait-set
                      :evaluated #{}}})))

(defn- make-safety-no-cache-or-model-events []
  (b/scenario
   [{:wait-on #{:solon/cache-lookup :solon/check-budget :solon/evaluate-model :solon/cache-store}}
    (fn [{:keys [event]}]
      {:bid {:request #{{:type :invariant/unexpected-cache-or-model-event
                         :invariant-violated true
                         :offending-event event}}}})]))

(deftest declarative-unit-model-check-test
  (testing "Unsupported scope fails closed without touching cache or model"
    (let [unit (make-unit "src/app/rules/a.clj" :scope :unknown-scope)
          result (check/check
                   {:bthreads (declarative-unit/make-declarative-unit-bthreads unit)
                    :environment-bthreads {:terminator (make-unit-terminator #{(:unit-id unit)})}
                    :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                      :no-io (make-safety-no-cache-or-model-events)}
                    :possible #{:solon/unit-failed ::all-units-settled}})]
      (is (nil? result) (str "Unsupported scope model check failed: " (pr-str result)))))

  (testing "Extraction error (e.g. Clojure parse error) fails closed without touching cache or model"
    (let [unit (assoc (make-unit "src/app/rules/broken.clj" :scope :public-fn :dry-run? true)
                      :extraction-error {:type :solon/parse-error
                                         :path "src/app/rules/broken.clj"
                                         :message "Unexpected EOF"
                                         :location {:line 2 :col 1}})
          result (check/check
                   {:bthreads (declarative-unit/make-declarative-unit-bthreads unit)
                    :environment-bthreads {:terminator (make-unit-terminator #{(:unit-id unit)})}
                    :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                      :no-io (make-safety-no-cache-or-model-events)}
                    :possible #{:solon/unit-failed ::all-units-settled}})]
      (is (nil? result) (str "Extraction error model check failed: " (pr-str result)))))

  (testing "Symbol-scoped (:public-fn / :fn / :docstring) live units obey cache, budget, and settlement invariants"
    (doseq [sc [:public-fn :fn :docstring]]
      (let [unit (-> (make-unit "src/app/rules/a.clj" :scope sc)
                     (assoc :unit-id [:purity "src/app/rules/a.clj" "app.rules.a/foo"])
                     (update :target assoc :symbol "app.rules.a/foo" :kind :defn :location {:line 4 :col 1}))
            uid (:unit-id unit)
            result (check/check
                     {:bthreads (declarative-unit/make-declarative-unit-bthreads unit)
                      :environment-bthreads {:cache (make-env-cache {:impl {:type :noul :noul 0.10}})
                                             :provider (make-env-provider {:impl {:type :noul :noul 0.90}})
                                             :terminator (make-unit-terminator #{uid})}
                      :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                        :store-only-after-eval (make-safety-cache-store-only-after-model-evaluated #{uid})}
                      :possible #{[:solon/cache-hit uid]
                                  [:solon/cache-miss uid]
                                  [:solon/budget-ok uid]
                                  [:solon/budget-exceeded uid]
                                  [:solon/model-evaluated uid]
                                  [:solon/model-failed uid]
                                  :solon/cache-store
                                  :solon/unit-evaluated
                                  :solon/unit-failed
                                  ::all-units-settled}})]
        (is (nil? result) (str "Symbol scope " sc " model check failed: " (pr-str result))))))

  (testing "Dry-run skips unit without touching cache or model"
    (let [unit (make-unit "src/app/rules/a.clj" :dry-run? true)
          result (check/check
                   {:bthreads (declarative-unit/make-declarative-unit-bthreads unit)
                    :environment-bthreads {:terminator (make-unit-terminator #{(:unit-id unit)})}
                    :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                      :no-io (make-safety-no-cache-or-model-events)}
                    :possible #{:solon/unit-skipped ::all-units-settled}})]
      (is (nil? result) (str "Dry-run model check failed: " (pr-str result)))))

  (testing "Live :file unit covers all 4 branches via single-bthread wrapper and preserves invariants"
    (let [unit (make-unit "src/app/rules/a.clj")
          uid (:unit-id unit)
          result (check/check
                   {:bthreads {:unit (declarative-unit/make-declarative-unit-bthread unit)}
                    :environment-bthreads {:cache (make-env-cache {:impl {:type :noul :noul 0.10}})
                                           :provider (make-env-provider {:impl {:type :noul :noul 0.90}})
                                           :terminator (make-unit-terminator #{uid})}
                    :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                      :store-only-after-eval (make-safety-cache-store-only-after-model-evaluated #{uid})}
                    :possible #{[:solon/cache-hit uid]
                                [:solon/budget-exceeded uid]
                                [:solon/model-failed uid]
                                :solon/cache-store
                                :solon/unit-evaluated
                                :solon/unit-failed
                                ::all-units-settled}})]
      (is (nil? result) (str "Live unit model check failed: " (pr-str result)))))

  (testing "Two concurrent units interleave cleanly without cross-unit leakage"
    (let [unit-a (make-unit "src/app/rules/a.clj")
          unit-b (make-unit "src/app/rules/b.clj")
          uid-a (:unit-id unit-a)
          uid-b (:unit-id unit-b)
          uids #{uid-a uid-b}
          result (check/check
                   {:bthreads (merge (declarative-unit/make-declarative-unit-bthreads unit-a)
                                     (declarative-unit/make-declarative-unit-bthreads unit-b))
                    :environment-bthreads {:cache (make-env-cache {:impl {:type :noul :noul 0.10}})
                                           :provider (make-env-provider {:impl {:type :noul :noul 0.90}})
                                           :terminator (make-unit-terminator uids)}
                    :safety-bthreads {:single-settlement (make-safety-single-settlement-per-unit)
                                      :store-only-after-eval (make-safety-cache-store-only-after-model-evaluated uids)}
                    :possible #{[:solon/cache-hit uid-a]
                                [:solon/budget-exceeded uid-b]
                                [:solon/model-failed uid-a]
                                :solon/cache-store
                                ::all-units-settled}})]
      (is (nil? result) (str "Concurrent units model check failed: " (pr-str result))))))
