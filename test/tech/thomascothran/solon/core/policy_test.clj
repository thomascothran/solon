(ns tech.thomascothran.solon.core.policy-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.policy :as policy]))

(deftest three-tier-routing-and-exit-codes-test
  (testing "clean run passes with exit 0"
    (let [res (policy/route {:findings [] :errors [] :evaluated-units [[:r1 "a.clj"]]})]
      (is (= :pass (:verdict res)))
      (is (= 0 (:exit-code res)))))

  (testing "warn exits 0 normally, 1 under --strict"
    (let [warn-input {:findings [{:severity :warn :rule-id :r1}] :errors []}
          normal (policy/route warn-input {:strict? false})
          strict (policy/route warn-input {:strict? true})]
      (is (= :warn (:verdict normal)))
      (is (= 0 (:exit-code normal)))
      (is (= :warn (:verdict strict)))
      (is (= 1 (:exit-code strict)))))

  (testing "fail exits 1"
    (let [res (policy/route {:findings [{:severity :warn} {:severity :fail}] :errors []})]
      (is (= :fail (:verdict res)))
      (is (= 1 (:exit-code res)))))

  (testing "fail-closed: evaluation error forces :fail and exit 1 even with 0 findings"
    (let [res (policy/route {:findings []
                             :errors [{:type :solon/context-budget-exceeded
                                       :message "Too large"}]})]
      (is (= :fail (:verdict res)))
      (is (= 1 (:exit-code res)))
      (is (= 1 (get-in res [:counts :errors]))))))
