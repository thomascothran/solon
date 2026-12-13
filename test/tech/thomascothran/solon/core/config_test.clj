(ns tech.thomascothran.solon.core.config-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.config :as config]))

(deftest resolve-valid-config-with-catalogs-test
  (let [raw {:ignore [".git/**" "target/**"]
             :catalogs {:domains {:ledger "Ledger stuff"
                                  :billing "Billing stuff"
                                  :auth "Auth stuff"}}
             :rules [{:id :slice-check
                      :files ["src/domain/ledger/**/*.clj"]
                      :questions
                      {:owner {:type :choice
                               :ask "Which domain owns this?"
                               :options :domains
                               :warn {:not :ledger :p [:>= 0.55]}
                               :fail {:not :ledger :p [:>= 0.80]}}}}
                     {:id :io-check
                      :files ["src/service/**/*.clj"]
                      :questions
                      {:does-io {:type :noul :ask "Does I/O?"}
                       :logging {:type :noul :ask "Logging only?"}}
                      :verdict
                      {:warn [:and [:>= :does-io 0.5] [:< :logging 0.7]]
                       :fail [:and [:>= :does-io 0.8] [:< :logging 0.5]]}}]}
        resolved (config/resolve-config raw)]
    (is (= :file (get-in resolved [:rules 0 :scope])))
    (is (= {:ledger "Ledger stuff" :billing "Billing stuff" :auth "Auth stuff"}
           (get-in resolved [:rules 0 :questions :owner :options])))
    (is (= :openrouter (get-in resolved [:provider :type])))))

(deftest invalid-config-errors-test
  (testing "unknown catalog reference fails with :solon/invalid-config"
    (let [ex (try
               (config/resolve-config
                 {:rules [{:id :r1
                           :files ["src/**/*.clj"]
                           :questions {:owner {:type :choice
                                               :ask "Owner?"
                                               :options :missing-catalog
                                               :fail {:not :a}}}}]})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/invalid-config (:type (ex-data ex))))))

  (testing "duplicate rule IDs fail"
    (let [ex (try
               (config/resolve-config
                 {:rules [{:id :dup :files ["a.clj"] :questions {:q {:type :noul :ask "A?" :fail [:>= 0.8]}}}
                          {:id :dup :files ["b.clj"] :questions {:q {:type :noul :ask "B?" :fail [:>= 0.8]}}}]})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (= :solon/invalid-config (:type (ex-data ex))))))

  (testing "rule without any warn or fail gate fails"
    (let [ex (try
               (config/resolve-config
                 {:rules [{:id :no-gate
                           :files ["src/**/*.clj"]
                           :questions {:q {:type :noul :ask "Anything?"}}}]})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (= :solon/invalid-config (:type (ex-data ex))))))

  (testing "verdict referencing unknown question fails"
    (let [ex (try
               (config/resolve-config
                 {:rules [{:id :bad-verdict
                           :files ["src/**/*.clj"]
                           :questions {:q1 {:type :noul :ask "Q1?"}}
                           :verdict {:fail [:>= :nonexistent 0.8]}}]})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (= :solon/invalid-config (:type (ex-data ex))))))

  (testing ":score map predicates (inline and in :verdict) validate valid and invalid forms"
    (let [valid (config/resolve-config
                  {:rules [{:id :score-inline
                            :files ["src/**/*.clj"]
                            :questions {:clarity {:type :score
                                                  :ask "Clarity?"
                                                  :levels ["Low" "Mid" "High"]
                                                  :warn {:score [:< 2.5] :confidence [:>= 0.50]}
                                                  :fail {:score [:< 2.5] :confidence [:>= 0.80]}}}}
                           {:id :score-verdict
                            :files ["src/**/*.clj"]
                            :questions {:clarity {:type :score
                                                  :ask "Clarity?"
                                                  :levels ["Low" "Mid" "High"]}
                                        :sql {:type :noul :ask "SQL?"}}
                            :verdict {:warn [:score :clarity {:confidence [:< 0.50]}]
                                      :fail [:and
                                             [:>= :sql 0.80]
                                             [:score :clarity {:score [:< 2.0] :confidence [:>= 0.75]}]]}}]})]
      (is (= 2 (count (:rules valid)))))

    (doseq [bad-cfg [{:rules [{:id :empty-score-map
                               :files ["src/**/*.clj"]
                               :questions {:q {:type :score :ask "Q?" :levels ["A" "B"] :warn {}}}}]}
                     {:rules [{:id :unknown-score-key
                               :files ["src/**/*.clj"]
                               :questions {:q {:type :score :ask "Q?" :levels ["A" "B"] :fail {:p [:>= 0.8]}}}}]}
                     {:rules [{:id :bad-score-conf
                               :files ["src/**/*.clj"]
                               :questions {:q {:type :score :ask "Q?" :levels ["A" "B"] :fail {:confidence 0.8}}}}]}
                     {:rules [{:id :verdict-score-on-noul
                               :files ["src/**/*.clj"]
                               :questions {:q {:type :noul :ask "Q?"}}
                               :verdict {:fail [:score :q {:score [:< 2.0]}]}}]}
                     {:rules [{:id :verdict-score-unknown-q
                               :files ["src/**/*.clj"]
                               :questions {:q {:type :score :ask "Q?" :levels ["A" "B"]}}
                               :verdict {:fail [:score :missing {:score [:< 2.0]}]}}]}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))
