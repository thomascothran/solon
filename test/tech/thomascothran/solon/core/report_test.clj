(ns tech.thomascothran.solon.core.report-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.core.policy :as policy]
            [tech.thomascothran.solon.core.report :as report]))

(def sample-fail-policy
  (policy/route
    {:findings [{:rule-id :pure-domain-rules
                 :question-id :impl-language
                 :target {:path "src/rules/a.clj" :scope :file}
                 :severity :fail
                 :predicate [:>= 0.8]
                 :answer {:type :noul :noul 0.92}
                 :message "No SQL in rules."}
                {:rule-id :ledger-slice-placement
                 :question-id :owner
                 :target {:path "src/domain/ledger/b.clj" :scope :file}
                 :severity :warn
                 :predicate {:not :ledger :p [:>= 0.55]}
                 :answer {:type :choice
                          :choice :billing
                          :probabilities {:ledger 0.2 :billing 0.7 :auth 0.1}
                          :confidence 0.7}
                 :message "Belongs in billing."}]
     :errors [{:type :solon/context-budget-exceeded
               :rule-id :pure-domain-rules
               :target {:path "src/rules/huge.clj" :scope :file}
               :message "Exceeds budget"}]
     :evaluated-units [{:unit-id [:pure-domain-rules "src/rules/a.clj"]
                        :rule-id :pure-domain-rules
                        :target {:path "src/rules/a.clj" :scope :file}
                        :cached? true}]}))

(deftest format-terminal-test
  (testing "pass report"
    (let [out (report/format-terminal (policy/route {:findings [] :errors [] :evaluated-units [{}]}))]
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "No violations found."))))

  (testing "dry-run report"
    (let [out (report/format-terminal (policy/route {:findings [] :errors [] :skipped-units [{} {}]}))]
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "Dry run complete: 2 rule/file unit(s) matched"))))

  (testing "fail report with findings, errors, and cached count"
    (let [out (report/format-terminal sample-fail-policy)]
      (is (str/includes? out "Solon Verdict: FAIL"))
      (is (str/includes? out "cached: 1"))
      (is (str/includes? out "[FAIL] src/rules/a.clj"))
      (is (str/includes? out "No SQL in rules."))
      (is (str/includes? out "noul=0.92"))
      (is (str/includes? out "[WARN] src/domain/ledger/b.clj"))
      (is (str/includes? out "[ERROR] src/rules/huge.clj"))
      (is (str/includes? out ":solon/context-budget-exceeded")))))

(deftest format-markdown-test
  (testing "renders GFM heading, summary, findings table, and errors list"
    (let [out (report/format-markdown sample-fail-policy)]
      (is (str/includes? out "## Solon Verdict: **FAIL**"))
      (is (str/includes? out "**Fail:** 1 | **Warn:** 1 | **Errors:** 1 | **Evaluated:** 1 (1 cached)"))
      (is (str/includes? out "### Findings"))
      (is (str/includes? out "| Severity | File | Rule / Question | Message | Evidence |"))
      (is (str/includes? out "| **FAIL** | `src/rules/a.clj` |"))
      (is (str/includes? out "| **WARN** | `src/domain/ledger/b.clj` |"))
      (is (str/includes? out "### Errors (fail-closed)"))
      (is (str/includes? out "**ERROR** `src/rules/huge.clj`"))))

  (testing "renders clean empty state for pass and dry-run"
    (is (str/includes? (report/format-markdown (policy/route {:findings [] :errors [] :evaluated-units [{}]}))
                       "_No violations found._"))
    (is (str/includes? (report/format-markdown (policy/route {:findings [] :errors [] :skipped-units [{}]}))
                       "_Dry run complete: 1 rule/file unit(s) matched"))))

(deftest format-edn-and-json-schema-test
  (testing "EDN format round-trips cleanly and matches schema version 1"
    (let [raw (report/format-edn sample-fail-policy)
          parsed (edn/read-string raw)]
      (is (= 1 (:schema-version parsed)))
      (is (= :fail (:verdict parsed)))
      (is (= 1 (:exit-code parsed)))
      (is (= {:fail 1 :warn 1 :errors 1 :evaluated 1 :cached 1 :skipped 0}
             (:counts parsed)))
      (is (= [:fail :warn] (mapv :severity (:findings parsed))))
      (is (= :solon/context-budget-exceeded (get-in parsed [:errors 0 :type])))))

  (testing "JSON format round-trips cleanly and preserves qualified keywords"
    (let [raw (report/format-json sample-fail-policy)
          parsed (json/read-str raw)]
      (is (= 1 (:schema-version parsed)))
      (is (= "fail" (:verdict parsed)))
      (is (= 1 (:exit-code parsed)))
      (is (= {:fail 1 :warn 1 :errors 1 :evaluated 1 :cached 1 :skipped 0}
             (:counts parsed)))
      (is (= 2 (count (:findings parsed))))
      (is (= "solon/context-budget-exceeded" (get-in parsed [:errors 0 :type])))))

  (testing "all 4 formats include :git-scope metadata when present and omit it otherwise"
    (let [scoped (policy/route {:findings [] :errors [] :evaluated-units [{}]}
                               {:git-scope {:mode :base-working
                                            :base "main"
                                            :source :working-tree
                                            :affected-files 3}})
          unscoped (policy/route {:findings [] :errors [] :evaluated-units [{}]})]
      (is (not (contains? (edn/read-string (report/format-edn unscoped)) :git-scope)))
      (is (str/includes? (report/format-terminal scoped)
                         "Scope: git base main + working tree (source: working-tree, affected files: 3)"))
      (is (str/includes? (report/format-markdown scoped)
                         "- **Scope:** `git base main + working tree` (source: `working-tree`, affected files: 3)"))
      (is (= :base-working (get-in (edn/read-string (report/format-edn scoped)) [:git-scope :mode])))
      (is (= "base-working" (get-in (json/read-str (report/format-json scoped)) [:git-scope :mode])))))

  (testing "format-report rejects unsupported format"
    (let [ex (try
               (report/format-report :yaml sample-fail-policy)
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/invalid-config (:type (ex-data ex)))))))
