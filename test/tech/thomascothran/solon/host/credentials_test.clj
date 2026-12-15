(ns tech.thomascothran.solon.host.credentials-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.host.credentials :as creds]))

(deftest resolve-api-key-test
  (testing "explicit :api-key wins over environment variable"
    (is (= "explicit-or-key"
           (creds/resolve-api-key
            :openrouter-decisions
            {:api-key "explicit-or-key"
             :getenv {"OPENROUTER_API_KEY" "env-or-key"}})))
    (is (= "explicit-ts-key"
           (creds/resolve-api-key
            :typesafe-decisions
            {:api-key "explicit-ts-key"
             :getenv {"TYPESAFE_API_KEY" "env-ts-key"}}))))

  (testing "falls back to provider environment variable"
    (is (= "env-or-key"
           (creds/resolve-api-key
            :openrouter-decisions
            {:getenv {"OPENROUTER_API_KEY" "env-or-key"}})))
    (is (= "env-ts-key"
           (creds/resolve-api-key
            :typesafe-decisions
            {:getenv {"TYPESAFE_API_KEY" "env-ts-key"}})))
    (is (= "env-or-key"
           (creds/resolve-api-key
            :openrouter-decisions
            {:api-key "   "
             :getenv {"OPENROUTER_API_KEY" "env-or-key"}}))))

  (testing "blank :api-key and blank or missing env var return nil"
    (is (nil? (creds/resolve-api-key
               :openrouter-decisions
               {:api-key "   "
                :getenv {"OPENROUTER_API_KEY" "  "}})))
    (is (nil? (creds/resolve-api-key
               :typesafe-decisions
               {:api-key ""
                :getenv (constantly nil)})))
    (is (nil? (creds/resolve-api-key
               :openrouter-decisions
               {:getenv (constantly nil)}))))

  (testing "unknown provider returns nil"
    (is (nil? (creds/resolve-api-key
               :unknown-provider
               {:getenv {"OPENROUTER_API_KEY" "env-or-key"
                         "TYPESAFE_API_KEY" "env-ts-key"}})))))
