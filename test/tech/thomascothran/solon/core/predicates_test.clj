(ns tech.thomascothran.solon.core.predicates-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.predicates :as predicates]))

(deftest noul-both-polarities-and-fail-precedence-test
  (let [rule {:id :docstrings
              :questions
              {:states-what {:type :noul :ask "States what?" :warn [:< 0.70] :fail [:< 0.40]}
               :explains-how {:type :noul :ask "Explains how?" :warn [:>= 0.55] :fail [:>= 0.80]}}}
        target {:path "src/a.clj" :scope :file}]
    (testing "both pass -> empty findings"
      (is (= [] (predicates/evaluate-rule rule target
                                          {:states-what {:type :noul :noul 0.90}
                                           :explains-how {:type :noul :noul 0.10}}))))
    (testing "warn threshold only"
      (let [findings (predicates/evaluate-rule rule target
                                               {:states-what {:type :noul :noul 0.55}
                                                :explains-how {:type :noul :noul 0.65}})]
        (is (= #{[:states-what :warn] [:explains-how :warn]}
               (set (map (juxt :question-id :severity) findings))))))
    (testing "fail takes precedence over warn when both match"
      (let [findings (predicates/evaluate-rule rule target
                                               {:states-what {:type :noul :noul 0.20}
                                                :explains-how {:type :noul :noul 0.92}})]
        (is (= #{[:states-what :fail] [:explains-how :fail]}
               (set (map (juxt :question-id :severity) findings))))))))

(deftest score-predicate-test
  (let [target {:path "src/rules.clj" :scope :file}]
    (testing "shorthand numeric vector predicates"
      (let [rule {:id :clarity
                  :questions
                  {:domain-clarity {:type :score
                                    :ask "Clarity?"
                                    :levels ["1" "2" "3" "4" "5"]
                                    :warn [:< 3.5]
                                    :fail [:< 2.0]}}}]
        (is (= [] (predicates/evaluate-rule rule target {:domain-clarity {:type :score :score 4.2}})))
        (is (= [:warn] (mapv :severity (predicates/evaluate-rule rule target {:domain-clarity {:type :score :score 2.8}}))))
        (is (= [:fail] (mapv :severity (predicates/evaluate-rule rule target {:domain-clarity {:type :score :score 1.5}}))))))

    (testing "map predicates gating :warn on moderate confidence and :fail on higher confidence"
      (let [rule {:id :clarity-tiered-confidence
                  :questions
                  {:domain-clarity {:type :score
                                    :ask "Clarity?"
                                    :levels ["1" "2" "3" "4" "5"]
                                    :warn {:score [:< 3.0] :confidence [:>= 0.50]}
                                    :fail {:score [:< 3.0] :confidence [:>= 0.80]}}}}]
        (is (= [] (predicates/evaluate-rule rule target
                                            {:domain-clarity {:type :score :score 2.2 :confidence 0.40}}))
            "Low score with too-low confidence does not trip gate")
        (is (= [] (predicates/evaluate-rule rule target
                                            {:domain-clarity {:type :score :score 2.2}}))
            "Missing confidence does not trip confidence-gated predicate")
        (is (= [:warn] (mapv :severity
                             (predicates/evaluate-rule rule target
                                                       {:domain-clarity {:type :score :score 2.2 :confidence 0.65}}))))
        (is (= [:fail] (mapv :severity
                             (predicates/evaluate-rule rule target
                                                       {:domain-clarity {:type :score :score 2.2 :confidence 0.90}})))
            ":fail takes precedence over :warn at higher confidence")))

    (testing "confidence-only map predicate on :score"
      (let [rule {:id :uncertain-score
                  :questions
                  {:domain-clarity {:type :score
                                    :ask "Clarity?"
                                    :levels ["1" "2" "3" "4" "5"]
                                    :warn {:confidence [:< 0.60]}}}}]
        (is (= [:warn] (mapv :severity
                             (predicates/evaluate-rule rule target
                                                       {:domain-clarity {:type :score :score 4.5 :confidence 0.45}}))))
        (is (= [] (predicates/evaluate-rule rule target
                                            {:domain-clarity {:type :score :score 4.5 :confidence 0.85}})))))))

(deftest choice-predicate-test
  (let [rule {:id :slice
              :questions
              {:owner {:type :choice
                       :ask "Owner?"
                       :options {:ledger "L" :billing "B" :auth "A"}
                       :warn {:not :ledger :p [:>= 0.55]}
                       :fail {:not :ledger :p [:>= 0.80]}}}}
        target {:path "src/domain/ledger/foo.clj" :scope :file}]
    (testing "ledger passes"
      (is (= [] (predicates/evaluate-rule rule target
                                          {:owner {:type :choice
                                                   :choice :ledger
                                                   :probabilities {:ledger 0.90 :billing 0.05 :auth 0.05}
                                                   :confidence 0.90}}))))
    (testing "non-ledger with p=0.65 warns"
      (is (= [:warn]
             (mapv :severity
                   (predicates/evaluate-rule rule target
                                             {:owner {:type :choice
                                                      :choice :billing
                                                      :probabilities {:ledger 0.25 :billing 0.65 :auth 0.10}
                                                      :confidence 0.65}})))))
    (testing "non-ledger with p=0.88 fails"
      (is (= [:fail]
             (mapv :severity
                   (predicates/evaluate-rule rule target
                                             {:owner {:type :choice
                                                      :choice :billing
                                                      :probabilities {:ledger 0.05 :billing 0.88 :auth 0.07}
                                                      :confidence 0.88}})))))
    (testing "confidence predicate"
      (let [conf-rule {:id :uncertain
                       :questions {:owner {:type :choice
                                           :ask "Owner?"
                                           :options {:ledger "L" :billing "B"}
                                           :warn {:confidence [:< 0.60]}}}}]
        (is (= [:warn]
               (mapv :severity
                     (predicates/evaluate-rule conf-rule target
                                               {:owner {:type :choice
                                                        :choice :ledger
                                                        :probabilities {:ledger 0.52 :billing 0.48}
                                                        :confidence 0.52}}))))))))

(deftest compound-verdict-test
  (let [rule {:id :no-io-except-logging
              :questions {:does-io {:type :noul :ask "IO?"}
                          :logging-only {:type :noul :ask "Logging?"}}
              :verdict {:warn [:and [:>= :does-io 0.50] [:< :logging-only 0.70]]
                        :fail [:and [:>= :does-io 0.80] [:< :logging-only 0.50]]}
              :message "No direct I/O other than logging."}
        target {:path "src/service/checkout.clj" :scope :file}]
    (testing "logging-only IO passes"
      (is (= [] (predicates/evaluate-rule rule target
                                          {:does-io {:type :noul :noul 0.90}
                                           :logging-only {:type :noul :noul 0.95}}))))
    (testing "ambiguous IO warns"
      (let [fs (predicates/evaluate-rule rule target
                                         {:does-io {:type :noul :noul 0.65}
                                          :logging-only {:type :noul :noul 0.55}})]
        (is (= 1 (count fs)))
        (is (= :warn (:severity (first fs))))
        (is (nil? (:question-id (first fs))))))
    (testing "direct non-logging IO fails"
      (let [fs (predicates/evaluate-rule rule target
                                         {:does-io {:type :noul :noul 0.95}
                                          :logging-only {:type :noul :noul 0.10}})]
        (is (= 1 (count fs)))
        (is (= :fail (:severity (first fs))))))

    (testing "compound :verdict with :score confidence predicates"
      (let [score-rule {:id :clarity-and-sql
                        :questions {:sql {:type :noul :ask "SQL?"}
                                    :clarity {:type :score :ask "Clarity?" :levels ["1" "2" "3" "4" "5"]}}
                        :verdict {:warn [:and [:>= :sql 0.50] [:score :clarity {:score [:< 3.0] :confidence [:>= 0.55]}]]
                                  :fail [:and [:>= :sql 0.80] [:score :clarity {:score [:< 3.0] :confidence [:>= 0.85]}]]}}]
        (is (= [] (predicates/evaluate-rule score-rule target
                                            {:sql {:type :noul :noul 0.90}
                                             :clarity {:type :score :score 2.0 :confidence 0.40}})))
        (is (= [:warn] (mapv :severity
                             (predicates/evaluate-rule score-rule target
                                                       {:sql {:type :noul :noul 0.85}
                                                        :clarity {:type :score :score 2.0 :confidence 0.70}}))))
        (is (= [:fail] (mapv :severity
                             (predicates/evaluate-rule score-rule target
                                                       {:sql {:type :noul :noul 0.90}
                                                        :clarity {:type :score :score 2.0 :confidence 0.92}}))))))))
