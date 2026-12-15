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

  (testing "symbol-level targets render file:line:col (symbol) across terminal, markdown, edn, and json with deterministic sorting"
    (let [pol (policy/route
               {:findings
                [{:rule-id :docstrings
                  :question-id :helpful
                  :target {:path "src/app/ledger.clj"
                           :scope :docstring
                           :symbol "app.ledger/zeta"
                           :kind :defn
                           :missing-docstring? true
                           :location {:line 20 :col 1 :end-line 20 :end-col 20}}
                  :severity :fail
                  :message "Missing docstring."
                  :predicate [:< 3.0]
                  :answer {:type :score :score 1.0 :confidence 0.99}}
                 {:rule-id :docstrings
                  :question-id :helpful
                  :target {:path "src/app/ledger.clj"
                           :scope :docstring
                           :symbol "app.ledger/alpha"
                           :kind :defn
                           :missing-docstring? false
                           :location {:line 6 :col 3 :end-line 6 :end-col 18}}
                  :severity :fail
                  :message "Weak docstring."
                  :predicate [:< 3.0]
                  :answer {:type :score :score 2.0 :confidence 0.92}}]
                :errors
                [{:type :solon/parse-error
                  :rule-id :docstrings
                  :target {:path "src/app/broken.clj"
                           :scope :docstring
                           :location {:line 3 :col 1}}
                  :message "Unexpected EOF"}]
                :evaluated-units
                [{:unit-id [:docstrings "src/app/ledger.clj" "app.ledger/zeta"]
                  :rule-id :docstrings
                  :target {:path "src/app/ledger.clj" :scope :docstring :symbol "app.ledger/zeta" :location {:line 20 :col 1}}
                  :cached? false}
                 {:unit-id [:docstrings "src/app/ledger.clj" "app.ledger/alpha"]
                  :rule-id :docstrings
                  :target {:path "src/app/ledger.clj" :scope :docstring :symbol "app.ledger/alpha" :location {:line 6 :col 3}}
                  :cached? false}]})
          term (report/format-terminal pol)
          md (report/format-markdown pol)
          edn-data (edn/read-string (report/format-edn pol))
          json-data (json/read-str (report/format-json pol))]
      (is (str/includes? term "[FAIL] src/app/ledger.clj:6:3 (app.ledger/alpha) (:docstrings / :helpful)"))
      (is (str/includes? term "[FAIL] src/app/ledger.clj:20:1 (app.ledger/zeta) (:docstrings / :helpful)"))
      (is (str/includes? term "[ERROR] src/app/broken.clj:3:1 (:docstrings) — :solon/parse-error"))
      (is (< (str/index-of term "src/app/ledger.clj:6:3")
             (str/index-of term "src/app/ledger.clj:20:1"))
          "Findings in the same file should sort by line/col")
      (is (str/includes? md "`src/app/ledger.clj:6:3` (`app.ledger/alpha`)"))
      (is (str/includes? md "**ERROR** `src/app/broken.clj:3:1` (`:docstrings`)"))
      (is (= ["app.ledger/alpha" "app.ledger/zeta"]
             (mapv #(get-in % [:target :symbol]) (:findings edn-data))))
      (is (= {:line 6 :col 3 :end-line 6 :end-col 18}
             (get-in edn-data [:findings 0 :target :location])))
      (is (= "app.ledger/alpha" (get-in json-data [:findings 0 :target :symbol])))
      (is (= 6 (get-in json-data [:findings 0 :target :location :line])))))

  (testing "format-report rejects unsupported format"
    (let [ex (try
               (report/format-report :yaml sample-fail-policy)
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/invalid-config (:type (ex-data ex)))))))

(deftest deterministic-and-graph-trace-report-test
  (testing "Terminal, Markdown, EDN, and JSON reports render deterministic evidence and transitive graph traces"
    (let [pr-res {:verdict :fail
                  :exit-code 1
                  :strict? false
                  :counts {:fail 2 :warn 0 :errors 0 :evaluated 3 :cached 0 :skipped 0}
                  :findings [{:rule-id :domain-encapsulation
                              :question-id nil
                              :check-type :module-encapsulation
                              :target {:path "src/app/domain/ledger/core.clj"
                                       :scope :file
                                       :symbol "app.domain.ledger.core"
                                       :location {:line 4 :col 14}}
                              :severity :fail
                              :evidence {:from "app.domain.ledger.core"
                                         :to "app.domain.billing.internal"
                                         :module "billing"}
                              :message "Private module import."}
                             {:rule-id :domain-no-db
                              :question-id nil
                              :graph-rule? true
                              :target {:path "src/app/domain/orders.clj"
                                       :scope :file
                                       :symbol "app.domain.orders"
                                       :location {:line 2 :col 14}}
                              :severity :fail
                              :trace ["app.domain.orders" "app.service.billing" "app.infra.db"]
                              :answers {:db {:type :noul :noul 0.94}}
                              :leaf {:path "src/app/infra/db.clj" :severity :fail}
                              :message "Transitive DB dependency."}]
                  :errors []
                  :evaluated-units []
                  :skipped-units []}
          term (report/format-terminal pr-res)
          md (report/format-markdown pr-res)
          edn-data (edn/read-string (report/format-edn pr-res))
          json-data (json/read-str (report/format-json pr-res))]
      (is (str/includes? term "(:domain-encapsulation / :module-encapsulation)"))
      (is (str/includes? term "Evidence:"))
      (is (str/includes? term "(:domain-no-db / :graph)"))
      (is (str/includes? term "Trace: app.domain.orders -> app.service.billing -> app.infra.db"))
      (is (str/includes? md "Trace: app.domain.orders -> app.service.billing -> app.infra.db"))
      (is (str/includes? md ":domain-encapsulation / :module-encapsulation"))
      (is (= ["app.domain.orders" "app.service.billing" "app.infra.db"]
             (get-in edn-data [:findings 1 :trace])))
      (is (= ["app.domain.orders" "app.service.billing" "app.infra.db"]
             (get-in json-data [:findings 1 :trace]))))))
