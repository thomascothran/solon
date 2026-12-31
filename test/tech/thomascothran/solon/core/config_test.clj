(ns tech.thomascothran.solon.core.config-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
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
        (is (= :solon/invalid-config (:type (ex-data ex)))))))

  (testing "contexts validation and resolution (file, glob, keyed map, text, rule vector/map)"
    (let [resolved (config/resolve-config
                     {:contexts
                      {:domains {:file "./docs/domains.md"}
                       :domain-specs {:files {:billing "docs/domains/billing.md"
                                              :stocking "./docs/domains/stocking.md"}}
                       :all-domains {:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}
                       :note {:text "Keep domains cleanly separated."}}
                      :rules
                      [{:id :r1
                        :files ["src/domain/billing/**/*.clj"]
                        :context [:domains :all-domains]
                        :questions {:q {:type :noul :ask "Belongs here?" :fail [:< 0.5]}}}
                       {:id :r2
                        :files ["src/domain/stocking/**/*.clj"]
                        :context {:domains :domains
                                  :specs :domain-specs
                                  :local {:file "docs/stocking-local.md"}
                                  :inline {:text "Rule-local note"}}
                        :questions {:q {:type :noul :ask "Belongs here?" :fail [:< 0.5]}}}]})
          r1 (first (:rules resolved))
          r2 (second (:rules resolved))]
      (is (= {:domains {:file "docs/domains.md"}
              :all-domains {:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}}
             (:context r1)))
      (is (= {:domains {:file "docs/domains.md"}
              :specs {:files {:billing "docs/domains/billing.md"
                              :stocking "docs/domains/stocking.md"}}
              :local {:file "docs/stocking-local.md"}
              :inline {:text "Rule-local note"}}
             (:context r2)))
      (is (= [{:file "docs/domains.md"}
              {:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}
              {:files {:billing "docs/domains/billing.md"
                       :stocking "docs/domains/stocking.md"}}
              {:file "docs/stocking-local.md"}
              {:text "Rule-local note"}]
             (config/required-context-specs resolved))
          "required-context-specs deduplicates shared specs across rules")
      (is (= {:inline "Rule-local note"
              :domains "# Domains"
              :specs {:billing "# B" :stocking "# S"}
              :local "# Local"}
             (config/resolve-rule-context
               r2
               {{:file "docs/domains.md"} "# Domains"
                {:files {:billing "docs/domains/billing.md"
                         :stocking "docs/domains/stocking.md"}} {:billing "# B" :stocking "# S"}
                {:file "docs/stocking-local.md"} "# Local"})))
      (let [ex (try
                 (config/resolve-rule-context r1 {})
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (= :solon/context-error (:type (ex-data ex)))))))

  (testing "invalid :contexts and rule :context declarations fail closed with :solon/invalid-config"
    (doseq [bad-cfg [{:contexts "not-a-map"
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:file "../secret.md"}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:file "/etc/passwd"}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:files ["docs/../../secret/*.md"]}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:file "docs/a.md" :text "both"}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:unknown "x"}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:files []}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:files {}}}
                      :rules [{:id :r :files ["a.clj"] :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"] :context [:missing]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:contexts {:d {:text "ok"}}
                      :rules [{:id :r :files ["a.clj"] :context [:d :d]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"] :context []
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"] :context {}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"] :context {:a :missing}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest deterministic-graph-plugins-policy-config-test
  (testing "Valid deterministic, hybrid graph, :plugins, and :policy configs resolve cleanly"
    (let [edn-str (str "{:plugins [{:id :guard :bthread my.ns/make-guard :config {:limit 3}}"
                       "           {:id :audit :bthread my.ns/make-audit :await true :capabilities #{:clojure/symbols}}]"
                       " :policy {:router my.ns/route-policy :config {:max-warns 1}}"
                       " :rules [{:id :encap"
                       "          :files [\"src/**/*.clj\"]"
                       "          :check {:type :module-encapsulation"
                       "                  :module-pattern \"src/**/domain/*\""
                       "                  :public [\"api.clj\"]}}"
                       "         {:id :no-infra"
                       "          :files [\"src/**/domain/**/*.clj\"]"
                       "          :severity :warn"
                       "          :check {:type :forbid-requires"
                       "                  :forbid-ns [\"**.infra.**\"]"
                       "                  :allow-ns [\"app.infra.protocol\"]}}"
                       "         {:id :no-eval"
                       "          :files [\"src/**/*.clj\"]"
                       "          :check {:type :forbid-var-usages"
                       "                  :forbid [\"clojure.core/eval\"]}}"
                       "         {:id :domain-no-db"
                       "          :files [\"src/**/domain/**/*.clj\"]"
                       "          :graph {:edges :require :max-depth 4 :propagate :fail-only}"
                       "          :questions {:db {:type :noul :ask \"DB?\" :fail [:>= 0.8]}}}"
                       "         {:id :pure-fn-graph"
                       "          :files [\"src/**/domain/**/*.clj\"]"
                       "          :graph {:edges :call :include-self false}"
                       "          :questions {:db {:type :noul :ask \"DB?\" :fail [:>= 0.8]}}}]}")
          resolved (config/parse-edn-string edn-str)]
      (is (= 2 (count (:plugins resolved))))
      (is (= 'my.ns/make-guard (get-in resolved [:plugins 0 :bthread])))
      (is (false? (get-in resolved [:plugins 0 :await])))
      (is (true? (get-in resolved [:plugins 1 :await])))
      (is (= #{:clojure/symbols} (get-in resolved [:plugins 1 :capabilities])))
      (is (= 'my.ns/route-policy (get-in resolved [:policy :router])))
      (is (= {:max-warns 1} (get-in resolved [:policy :config])))
      (is (= [:deterministic :deterministic :deterministic :graph :graph]
             (mapv :kind (:rules resolved))))
      (is (= :file (:scope (nth (:rules resolved) 3))))
      (is (= :fn (:scope (nth (:rules resolved) 4))))))

  (testing "Plugin-only config allows empty :rules and shorthand :policy symbol"
    (let [resolved (config/parse-edn-string
                    "{:plugins [{:id :p1 :bthread my.ns/p1 :await true}]
                      :policy my.ns/route}")]
      (is (= [] (:rules resolved)))
      (is (= 'my.ns/route (get-in resolved [:policy :router])))))

  (testing "Invalid deterministic, graph, plugin, and policy configs fail closed"
    (doseq [bad-cfg [{:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-requires :forbid-ns ["a.b"]}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :module-encapsulation :module-pattern "src/domain"}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-requires}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-var-usages :forbid []}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-closed-over-locals}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-closed-over-locals :calls ["a/b"] :arg -1}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :check {:type :forbid-closed-over-locals :calls ["a/b"] :linters [:x]}}]}
                     {:rules [{:id :r :files ["a.clj"] :scope :public-fn
                               :graph {:edges :require}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"] :scope :file
                               :graph {:edges :call}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["a.clj"]
                               :graph {:edges :require :max-depth 0}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:plugins [{:id :p :bthread 'unqualified}]}
                     {:plugins [{:id :p :bthread 'a.b/f1}
                                {:id :p :bthread 'a.b/f2}]}
                     {:rules [{:id :r :files ["a.clj"] :check {:type :forbid-requires :forbid-ns ["x"]}}]
                      :policy {:router "not-a-symbol"}}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest rule-model-and-provider-test
  (let [question {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}
        errors (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:errors (ex-data e)))))]
    (testing "A rule may choose its own :model"
      (is (= "typesafe/jev-1.16"
             (get-in (config/resolve-config
                      {:rules [{:id :r :files ["a.clj"] :model "typesafe/jev-1.16" :questions question}]})
                     [:rules 0 :model])))
      (is (= ["Rule #0 (:r) :model must be a non-blank string"]
             (errors #(config/resolve-config
                       {:rules [{:id :r :files ["a.clj"] :model :jev :questions question}]}))))
      (is (contains? (get-in (config/json-schema) [:$defs "SemanticRule" :properties]) :model)))
    (testing "A rule-level :provider is rejected rather than ignored"
      (doseq [rule [{:id :r :files ["a.clj"] :questions question}
                    {:id :r :files ["a.clj"] :graph {:edges :require} :questions question}
                    {:id :r :files ["a.clj"] :check {:type :forbid-patterns :forbid ["x"]}}]
              :let [errs (errors #(config/resolve-config {:rules [(assoc rule :provider {:type :mock})]}))]]
        (is (= 1 (count errs)))
        (is (re-find #":provider cannot be set on a rule; set it at the top level" (str (first errs)))))
      (is (re-find #":provider cannot be set on a rule"
                   (str (first (errors #(config/parse-json-string
                                         (json/write-str {"rules" [{"id" "r" "files" ["a.clj"]
                                                                   "provider" {"type" "mock"}
                                                                   "questions" {"q" {"type" "noul" "ask" "Q?" "fail" [">=" 0.8]}}}]}))))))))))

(deftest rule-calls-selector-config-test
  (testing "Valid :calls rules default :scope to :fn and allow :fn, :public-fn, and :docstring"
    (let [resolved (config/resolve-config
                    {:rules [{:id :default-scope
                              :files ["src/a/b/**"]
                              :calls ["foo.bar/baz"]
                              :questions {:q {:type :noul :ask "Safe?" :fail [:< 0.5]}}}
                             {:id :pub-scope
                              :files ["src/a/b/**"]
                              :scope :public-fn
                              :calls '("foo.bar/baz" "foo.bar/qux*")
                              :questions {:q {:type :noul :ask "Safe?" :fail [:< 0.5]}}}
                             {:id :doc-scope
                              :files ["src/a/b/**"]
                              :scope :docstring
                              :calls ["next.jdbc.**/*"]
                              :questions {:q {:type :noul :ask "Documented?" :fail [:< 0.5]}}}]})
          [r1 r2 r3] (:rules resolved)]
      (is (= :fn (:scope r1)))
      (is (= ["foo.bar/baz"] (:calls r1)))
      (is (= :public-fn (:scope r2)))
      (is (= ["foo.bar/baz" "foo.bar/qux*"] (:calls r2)))
      (is (= :docstring (:scope r3)))
      (is (= ["next.jdbc.**/*"] (:calls r3)))))

  (testing "Invalid :calls combinations fail closed with :solon/invalid-config"
    (doseq [bad-cfg [{:rules [{:id :r :files ["src/**"] :scope :file
                               :calls ["foo.bar/baz"]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls []
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls "foo.bar/baz"
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls ["foo.bar/baz" "   "]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls ['foo.bar/baz]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls ["foo.bar/baz"]
                               :check {:type :forbid-var-usages :forbid ["clojure.core/eval"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :calls ["foo.bar/baz"]
                               :graph {:edges :call}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest names-selector-validation-test
  (testing ":names defaults :scope to :fn on semantic rules and supports :public-fn, :docstring, and :calls"
    (let [cfg (config/resolve-config
               {:rules [{:id :r-default
                         :files ["src/**/*.clj"]
                         :names ["**/make-bthreads"]
                         :questions {:ok {:type :noul :ask "Ok?" :fail [:< 0.5]}}}
                        {:id :r-public
                         :files ["src/**/*.clj"]
                         :scope :public-fn
                         :names ["*-handler*"]
                         :calls ["tech.thomascothran.pavlov.bthread/step"]
                         :questions {:ok {:type :noul :ask "Ok?" :fail [:< 0.5]}}}
                        {:id :r-doc
                         :files ["src/**/*.clj"]
                         :scope :docstring
                         :names ["make-*"]
                         :questions {:ok {:type :noul :ask "Ok?" :fail [:< 0.5]}}}]})]
      (is (= [:fn :public-fn :docstring] (mapv :scope (:rules cfg))))
      (is (= [["**/make-bthreads"] ["*-handler*"] ["make-*"]]
             (mapv :names (:rules cfg))))))

  (testing "Invalid :names combinations fail closed"
    (doseq [bad-cfg [{:rules [{:id :r :files ["src/**"] :names []
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"] :names ['foo/bar]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"] :scope :file :names ["make-bthreads"]
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"] :names ["make-bthreads"]
                               :graph {:edges :call}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:rules [{:id :r :files ["src/**"] :names ["make-bthreads"]
                               :check {:type :forbid-var-usages :forbid ["clojure.core/eval"]}}]}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest forbid-patterns-validation-test
  (testing ":forbid-patterns supports :file (default), :fn, :public-fn, :docstring, :names, :calls, and :allow"
    (let [cfg (config/resolve-config
               {:rules [{:id :no-todos
                         :files ["src/**/*.clj" "docs/**/*.md"]
                         :severity :warn
                         :check {:type :forbid-patterns
                                 :forbid ["(?i)\\bTODO\\b"]
                                 :allow ["TODO\\(#\\d+\\)"]}}
                        {:id :no-throw-in-handlers
                         :files ["src/**/*.clj"]
                         :names ["**/*-handler*"]
                         :check {:type :forbid-patterns
                                 :forbid ["\\(throw\\b"]}}
                        {:id :no-doc-checklist
                         :files ["src/**/*.clj"]
                         :scope :docstring
                         :check {:type :forbid-patterns
                                 :forbid ["- \\[ \\]"]}}]})]
      (is (= [:deterministic :deterministic :deterministic] (mapv :kind (:rules cfg))))
      (is (= [:file :fn :docstring] (mapv :scope (:rules cfg))))
      (is (= [:warn :fail :fail] (mapv :severity (:rules cfg))))
      (is (= ["**/*-handler*"] (:names (second (:rules cfg)))))))

  (testing "Invalid :forbid-patterns configs (including bad regex syntax) fail closed"
    (doseq [bad-cfg [{:rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid []}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid ["[unclosed"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid ["ok"] :allow ["(unclosed"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid ["ok"] :extra true}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :scope :file
                               :names ["make-bthreads"]
                               :check {:type :forbid-patterns :forbid ["ok"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :scope :bogus
                               :check {:type :forbid-patterns :forbid ["ok"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid ["ok"]}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}]]
      (let [ex (try
                 (config/resolve-config bad-cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest parse-json-config-and-edn-parity-test
  (let [edn-str
        (str "{:ignore [\".git/**\" \"target/**\"]\n"
             " :provider {:type :openrouter\n"
             "            :model \"typesafe/jev-1.14\"\n"
             "            :timeout-ms 45000\n"
             "            :headers {\"HTTP-Referer\" \"https://example.com\"\n"
             "                      \"X-Title\" \"Solon\"}\n"
             "            :extra-body {\"provider\" {\"order\" [\"DeepInfra\"]}}}\n"
             " :cache {:enabled true :dir \".solon-cache\"}\n"
             " :catalogs {:domains {:ledger \"Ledger domain\"\n"
             "                      :billing \"Billing domain\"\n"
             "                      :auth \"Auth domain\"}}\n"
             " :contexts {:arch {:file \"docs/arch.md\"}\n"
             "            :notes {:text \"Keep domain pure\"}\n"
             "            :docs {:files {:overview \"docs/overview.md\"}}\n"
             "            :globs {:files [\"docs/**/*.md\"]}}\n"
             " :plugins [{:id :guard :bthread my.ns/make-guard :config {:max-calls 10 :nested {:retry-count 2}}}\n"
             "           {:id :audit :bthread my.ns/make-audit :await true :capabilities #{:clojure/symbols :clojure/graph}}]\n"
             " :policy {:router my.ns/route-policy :config {:max-warns 3 :nested {:strict-mode true}}}\n"
             " :rules [{:id :pure-domain\n"
             "          :files [\"src/domain/**\" \"!src/domain/test/**\"]\n"
             "          :scope :public-fn\n"
             "          :calls [\"clojure.java.io/*\"]\n"
             "          :names [\"*-handler\"]\n"
             "          :context [:arch :notes]\n"
             "          :questions {:impl {:type :noul :ask \"Mentions SQL?\" :warn [:>= 0.5] :fail [:>= 0.8]}\n"
             "                      :clarity {:type :score :ask \"Clear?\" :levels [\"Bad\" \"OK\" \"Great\"]\n"
             "                                :warn {:score [:< 2.5] :confidence [:>= 0.7]}\n"
             "                                :fail [:< 1.5]}\n"
             "                      :owner {:type :choice :ask \"Owner?\" :options :domains\n"
             "                              :warn {:not :ledger :confidence [:>= 0.6]}\n"
             "                              :fail {:in #{:billing :auth} :p [:>= 0.8]}}}\n"
             "          :verdict {:warn [:or [:>= :impl 0.5] [:score :clarity [:< 2.5]]]\n"
             "                    :fail [:and [:>= :impl 0.8] [:not [:choice :owner {:is :ledger}]]]}}\n"
             "         {:id :inline-ctx-and-opts\n"
             "          :files [\"src/app/**\"]\n"
             "          :context {:arch :arch :local {:text \"Inline guidance\"}}\n"
             "          :questions {:cat {:type :choice :ask \"Kind?\" :options [:a :b] :fail {:is :b}}}}\n"
             "         {:id :encap\n"
             "          :files [\"src/**\"]\n"
             "          :severity :warn\n"
             "          :check {:type :module-encapsulation\n"
             "                  :module-pattern \"src/domain/*\"\n"
             "                  :public [\"api.clj\"]\n"
             "                  :allow-facade false\n"
             "                  :allow-same-module true}}\n"
             "         {:id :no-todo\n"
             "          :files [\"src/**\"]\n"
             "          :scope :docstring\n"
             "          :check {:type :forbid-patterns :forbid [\"TODO\"] :allow [\"TODO\\\\(#\\\\d+\\\\)\"]}}\n"
             "         {:id :transitive-io\n"
             "          :files [\"src/pure/**\"]\n"
             "          :graph {:edges :call :include-self false :max-depth 3 :propagate :fail-only}\n"
             "          :questions {:io {:type :noul :ask \"Does IO?\" :fail [:>= 0.8]}}}]}")
        json-str
        (json/write-str
         {"$schema" "./solon.schema.json"
          "ignore" [".git/**" "target/**"]
          "provider" {"type" "openrouter"
                      "model" "typesafe/jev-1.14"
                      "timeout-ms" 45000
                      "headers" {"HTTP-Referer" "https://example.com"
                                 "X-Title" "Solon"}
                      "extra-body" {"provider" {"order" ["DeepInfra"]}}}
          "cache" {"enabled" true "dir" ".solon-cache"}
          "catalogs" {"domains" {"ledger" "Ledger domain"
                                 "billing" "Billing domain"
                                 "auth" "Auth domain"}}
          "contexts" {"arch" {"file" "docs/arch.md"}
                      "notes" {"text" "Keep domain pure"}
                      "docs" {"files" {"overview" "docs/overview.md"}}
                      "globs" {"files" ["docs/**/*.md"]}}
          "plugins" [{"id" "guard"
                      "bthread" "my.ns/make-guard"
                      "config" {"max-calls" 10 "nested" {"retry-count" 2}}}
                     {"id" "audit"
                      "bthread" "my.ns/make-audit"
                      "await" true
                      "capabilities" ["clojure/symbols" "clojure/graph"]}]
          "policy" {"router" "my.ns/route-policy"
                    "config" {"max-warns" 3 "nested" {"strict-mode" true}}}
          "rules" [{"id" "pure-domain"
                    "files" ["src/domain/**" "!src/domain/test/**"]
                    "scope" "public-fn"
                    "calls" ["clojure.java.io/*"]
                    "names" ["*-handler"]
                    "context" ["arch" "notes"]
                    "questions" {"impl" {"type" "noul" "ask" "Mentions SQL?" "warn" [">=" 0.5] "fail" [">=" 0.8]}
                                 "clarity" {"type" "score" "ask" "Clear?" "levels" ["Bad" "OK" "Great"]
                                            "warn" {"score" ["<" 2.5] "confidence" [">=" 0.7]}
                                            "fail" ["<" 1.5]}
                                 "owner" {"type" "choice" "ask" "Owner?" "options" "domains"
                                          "warn" {"not" "ledger" "confidence" [">=" 0.6]}
                                          "fail" {"in" ["billing" "auth"] "p" [">=" 0.8]}}}
                    "verdict" {"warn" ["or" [">=" "impl" 0.5] ["score" "clarity" ["<" 2.5]]]
                               "fail" ["and" [">=" "impl" 0.8] ["not" ["choice" "owner" {"is" "ledger"}]]]}}
                   {"id" "inline-ctx-and-opts"
                    "files" ["src/app/**"]
                    "context" {"arch" "arch" "local" {"text" "Inline guidance"}}
                    "questions" {"cat" {"type" "choice" "ask" "Kind?" "options" ["a" "b"] "fail" {"is" "b"}}}}
                   {"id" "encap"
                    "files" ["src/**"]
                    "severity" "warn"
                    "check" {"type" "module-encapsulation"
                             "module-pattern" "src/domain/*"
                             "public" ["api.clj"]
                             "allow-facade" false
                             "allow-same-module" true}}
                   {"id" "no-todo"
                    "files" ["src/**"]
                    "scope" "docstring"
                    "check" {"type" "forbid-patterns" "forbid" ["TODO"] "allow" ["TODO\\(#\\d+\\)"]}}
                   {"id" "transitive-io"
                    "files" ["src/pure/**"]
                    "graph" {"edges" "call" "include-self" false "max-depth" 3 "propagate" "fail-only"}
                    "questions" {"io" {"type" "noul" "ask" "Does IO?" "fail" [">=" 0.8]}}}]})
        from-edn  (config/parse-edn-string edn-str)
        from-json (config/parse-json-string json-str)]
    (testing "JSON and EDN produce identical canonical resolved configs"
      (is (= from-edn from-json))
      (is (not (contains? from-json :$schema))))

    (testing "Selective key preservation: :headers and :extra-body keep string keys, plugin/policy :config keywordize"
      (is (every? string? (keys (get-in from-json [:provider :headers]))))
      (is (= "Solon" (get-in from-json [:provider :headers "X-Title"])))
      (is (every? string? (keys (get-in from-json [:provider :extra-body]))))
      (is (= ["DeepInfra"] (get-in from-json [:provider :extra-body "provider" "order"])))
      (is (= {:max-calls 10 :nested {:retry-count 2}}
             (get-in from-json [:plugins 0 :config])))
      (is (= {:max-warns 3 :nested {:strict-mode true}}
             (get-in from-json [:policy :config]))))

    (testing "Policy shorthand string decodes to qualified symbol"
      (let [cfg (config/parse-json-string
                 (json/write-str
                  {"policy" "my.ns/route-policy"
                   "rules" [{"id" "r1" "files" ["src/**"]
                             "check" {"type" "forbid-patterns" "forbid" ["TODO"]}}]}))]
        (is (= {:router 'my.ns/route-policy} (:policy cfg)))))))

(deftest renamed-boolean-keys-reject-question-mark-spellings-test
  (testing "Old ? boolean keys are rejected in EDN"
    (doseq [bad-cfg [{:cache {:enabled? true}
                      :rules [{:id :r :files ["src/**"] :check {:type :forbid-patterns :forbid ["x"]}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :module-encapsulation :module-pattern "src/*" :allow-facade? false}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :check {:type :module-encapsulation :module-pattern "src/*" :allow-same-module? false}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :graph {:edges :require :include-self? false}
                               :questions {:q {:type :noul :ask "Q?" :fail [:>= 0.8]}}}]}
                     {:plugins [{:id :p :bthread 'my.ns/p :await? true}]}]]
      (let [ex (try (config/resolve-config bad-cfg) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected rejection for " (pr-str bad-cfg)))
        (is (= :solon/invalid-config (:type (ex-data ex)))))))

  (testing "Old ? boolean keys are rejected in JSON"
    (doseq [bad-json [(json/write-str {"cache" {"enabled?" false}
                                       "rules" [{"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "check" {"type" "module-encapsulation" "module-pattern" "src/*" "allow-facade?" false}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "graph" {"edges" "require" "include-self?" false}
                                                 "questions" {"q" {"type" "noul" "ask" "Q?" "fail" [">=" 0.8]}}}]})
                      (json/write-str {"plugins" [{"id" "p" "bthread" "my.ns/p" "await?" true}]})]]
      (let [ex (try (config/parse-json-string bad-json) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected rejection for " bad-json))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest parse-json-invalid-and-format-helpers-test
  (testing "Invalid JSON syntax, non-object top-level, invalid $schema, and invalid semantic shapes fail closed"
    (doseq [bad-json ["{not valid json"
                      "[]"
                      "\"hello\""
                      (json/write-str {"$schema" 123
                                       "rules" [{"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"$schema" "   "
                                       "rules" [{"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"policy" "unqualified-fn"
                                       "rules" [{"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"cache" {"enabled" "yes"}
                                       "rules" [{"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "questions" {"q" {"type" "bogus" "ask" "Q?" "fail" [">=" 0.8]}}}]})]]
      (let [ex (try (config/parse-json-string bad-json) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " bad-json))
        (is (= :solon/invalid-config (:type (ex-data ex)))))))

  (testing "config-format-for-path and parse-config-string dispatch by extension/format"
    (is (= :json (config/config-format-for-path "solon.json")))
    (is (= :json (config/config-format-for-path "/tmp/MY.JSON")))
    (is (= :edn  (config/config-format-for-path "solon.edn")))
    (is (nil? (config/config-format-for-path "solon.yaml")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported Solon config format"
                          (config/parse-config-string "{}" :yaml)))))

(deftest json-schema-export-test
  (let [js-map (config/json-schema)
        js-str (config/json-schema-string)
        parsed (json/read-str js-str :key-fn identity)]
    (is (= "https://json-schema.org/draft/2020-12/schema" (:$schema js-map)))
    (is (= "#/$defs/Config" (:$ref js-map)))
    (is (= js-str (config/json-schema-string)) "JSON Schema serialization is deterministic")
    (is (= "https://json-schema.org/draft/2020-12/schema" (get parsed "$schema")))
    (is (= "string" (get-in parsed ["$defs" "Config" "properties" "$schema" "type"])))
    (is (false? (get-in parsed ["$defs" "Cache" "additionalProperties"])))
    (is (some #{"solon/mock"} (get-in parsed ["$defs" "Provider" "properties" "type" "enum"])))
    (is (= ["dir" "enabled"] (vec (sort (keys (get-in parsed ["$defs" "Cache" "properties"])))))
        "Cache schema properties are dir and enabled")
    (is (not (clojure.string/includes? js-str "\\/"))
        "JSON Schema serialization does not escape forward slashes (identical in bb and clj)")
    (testing "Every fixed-arity tuple schema (prefixItems + items:false) includes exact minItems"
      (let [tuples (atom [])]
        (letfn [(walk-schema [path x]
                  (cond
                    (map? x)
                    (do
                      (when (and (vector? (:prefixItems x)) (false? (:items x)))
                        (swap! tuples conj [path x]))
                      (doseq [[k v] x] (walk-schema (conj path k) v)))
                    (sequential? x)
                    (doseq [[i v] (map-indexed vector x)]
                      (walk-schema (conj path i) v))))]
          (walk-schema [] js-map))
        (is (= 5 (count @tuples)))
        (doseq [[path node] @tuples]
          (is (= (count (:prefixItems node)) (:minItems node))
              (str "Tuple at " path " must set :minItems equal to (count :prefixItems)")))))))

(deftest critical-config-validation-bugs-test
  (testing "Corrupt :options maps, sequences, and :catalogs fail closed in JSON and EDN"
    (doseq [bad-json [(json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "questions" {"q" {"type" "choice"
                                                                   "ask" "Pick?"
                                                                   "options" {"a" 123 "b" "ok"}
                                                                   "fail" {"is" "a"}}}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "questions" {"q" {"type" "choice"
                                                                   "ask" "Pick?"
                                                                   "options" {"a" "   " "b" "ok"}
                                                                   "fail" {"is" "a"}}}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "questions" {"q" {"type" "choice"
                                                                   "ask" "Pick?"
                                                                   "options" ["a" 123]
                                                                   "fail" {"is" "a"}}}}]})
                      (json/write-str {"rules" [{"id" "r" "files" ["src/**"]
                                                 "questions" {"q" {"type" "choice"
                                                                   "ask" "Pick?"
                                                                   "options" ["a" "a"]
                                                                   "fail" {"is" "a"}}}}]})
                      (json/write-str {"catalogs" {"domains" {"a" 123 "b" "ok"}}
                                       "rules" [{"id" "r" "files" ["src/**"]
                                                 "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"catalogs" {"domains" ["a" "b"]}
                                       "rules" [{"id" "r" "files" ["src/**"]
                                                 "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})
                      (json/write-str {"catalogs" false
                                       "rules" [{"id" "r" "files" ["src/**"]
                                                 "check" {"type" "forbid-patterns" "forbid" ["x"]}}]})]]
      (let [ex (try (config/parse-json-string bad-json) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " bad-json))
        (is (= :solon/invalid-config (:type (ex-data ex))))))
    (doseq [bad-edn [{:rules [{:id :r :files ["src/**"]
                               :questions {:q {:type :choice :ask "Pick?"
                                               :options {"a" "A" "b" "B"}
                                               :fail {:is :a}}}}]}
                     {:rules [{:id :r :files ["src/**"]
                               :questions {:q {:type :choice :ask "Pick?"
                                               :options {:a 123 :b "B"}
                                               :fail {:is :a}}}}]}
                     {:catalogs {:domains {:a "ok" :b ""}}
                      :rules [{:id :r :files ["src/**"]
                               :check {:type :forbid-patterns :forbid ["x"]}}]}]]
      (let [ex (try (config/resolve-config bad-edn) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected invalid-config for " (pr-str bad-edn)))
        (is (= :solon/invalid-config (:type (ex-data ex)))))))

  (testing "Non-map :provider fails closed with :solon/invalid-config instead of crashing"
    (doseq [bad-prov ["mock" 123 ["mock"] true]]
      (let [ex-json (try (config/parse-json-string
                          (json/write-str {"provider" bad-prov
                                           "rules" [{"id" "r" "files" ["src/**"]
                                                     "check" {"type" "forbid-patterns" "forbid" ["x"]}}]}))
                         nil
                         (catch clojure.lang.ExceptionInfo e e))
            ex-edn  (try (config/resolve-config
                          {:provider bad-prov
                           :rules [{:id :r :files ["src/**"]
                                    :check {:type :forbid-patterns :forbid ["x"]}}]})
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex-json) (str "Expected invalid-config JSON for provider " (pr-str bad-prov)))
        (is (= :solon/invalid-config (:type (ex-data ex-json))))
        (is (some? ex-edn) (str "Expected invalid-config EDN for provider " (pr-str bad-prov)))
        (is (= :solon/invalid-config (:type (ex-data ex-edn))))))))

(defn- json-config-errors
  "Return the :errors reported for JSON config data (or a raw JSON string), or nil
   when it is accepted."
  [data]
  (try
    (config/parse-json-string (if (string? data) data (json/write-str data)))
    nil
    (catch clojure.lang.ExceptionInfo e
      (is (= :solon/invalid-config (:type (ex-data e))))
      (:errors (ex-data e)))))

(defn- semantic-rule
  [overrides]
  {"rules" [(merge {"id" "r" "files" ["src/**"]
                    "questions" {"q" {"type" "noul" "ask" "Q?" "fail" [">=" 0.8]}
                                 "s" {"type" "score" "ask" "S?" "levels" ["a" "b"]}
                                 "c" {"type" "choice" "ask" "C?" "options" ["a" "b"]}}}
                   overrides)]})

(def ^:private check-rule
  {"id" "r" "files" ["src/**"] "check" {"type" "forbid-patterns" "forbid" ["x"]}})

(deftest json-decoding-reports-errors-about-what-was-written-test
  (testing "Malformed verdict expressions are neither nil-padded nor rolled back"
    (doseq [[expr expected]
            {["and"]          "Rule #0 (:r) :verdict :fail :and requires at least 1 sub-expression"
             ["not"]          "Rule #0 (:r) :verdict :fail :not expects exactly 1 sub-expression"
             []               "Rule #0 (:r) :verdict :fail cannot be empty"
             ["bogus" "q"]    "Rule #0 (:r) :verdict :fail has unknown operator :bogus"
             [">=" "q"]       "Rule #0 (:r) :verdict :fail comparison expects [op :question-id number]"
             ["or" [">=" "q" 0.5] ["not"]]
             "Rule #0 (:r) :verdict :fail -> :or :not expects exactly 1 sub-expression"
             ["choice" "c" {"is" "a" "p" [">=" "nan"]}]
             "Rule #0 (:r) :verdict :fail :p must be a comparison vector like [:>= 0.80]"
             ["score" "s" {"score" [">=" "nan"]}]
             "Rule #0 (:r) :verdict :fail :score must be a comparison vector like [:< 3.5]"}]
      (is (= [expected] (json-config-errors (semantic-rule {"verdict" {"fail" expr}})))
          (pr-str expr))))

  (testing "An invalid nested value does not turn its siblings into unknown string keys"
    (is (= [":policy :config must be a map"]
           (json-config-errors {"policy" {"router" "my.ns/r" "config" "nope"} "rules" [check-rule]})))
    (is (= [":policy :router must be a qualified symbol (e.g. my.ns/route-policy) or function"]
           (json-config-errors {"policy" {"router" "unqualified" "config" {"a" 1}} "rules" [check-rule]})))
    (is (= ["Rule #0 (:r) :context :doc :file must be a safe repo-relative path string (got 123)"]
           (json-config-errors (semantic-rule {"context" {"doc" {"file" 123}}}))))
    (is (= ["Rule :r question :s :fail :score must be a comparison vector like [:< 3.5]"]
           (json-config-errors
            (semantic-rule {"questions" {"s" {"type" "score" "ask" "S?" "levels" ["a" "b"]
                                              "fail" {"score" [">=" "oops"]}}}}))))
    (is (= ["Rule :r question :q :fail must be a comparison vector like [:>= 0.80]"]
           (json-config-errors
            (semantic-rule {"questions" {"q" {"type" "noul" "ask" "Q?" "fail" []}}}))))))

(deftest json-content-after-root-test
  (let [valid (json/write-str {"rules" [(assoc check-rule "message" "tricky \" } ] \\ text")]})]
    (testing "Surrounding whitespace and brackets inside strings are accepted"
      (is (nil? (json-config-errors valid)))
      (is (nil? (json-config-errors (str "\n " valid " \r\n\t")))))
    (testing "Any other content after the root value fails closed"
      (doseq [junk ["GARBAGE" " {}" "}" " ]" "," " null" "\n// comment"]]
        (is (= ["Unexpected content after the root JSON value"]
               (json-config-errors (str valid junk)))
            (pr-str junk))))))

(deftest blank-identifiers-fail-closed-test
  (doseq [blank ["" "  "]
          [label data]
          {"rule id"        {"rules" [(assoc check-rule "id" blank)]}
           "semantic id"    (semantic-rule {"id" blank})
           "question id"    (semantic-rule {"questions" {blank {"type" "noul" "ask" "Q?" "fail" [">=" 0.8]}}})
           "context id"     {"contexts" {blank {"text" "hi"}} "rules" [check-rule]}
           "context alias"  (semantic-rule {"context" {blank {"text" "hi"}}})
           "context file"   {"contexts" {"d" {"files" {blank "docs/a.md"}}} "rules" [check-rule]}
           "catalog id"     {"catalogs" {blank {"a" "A" "b" "B"}} "rules" [check-rule]}
           "plugin id"      {"plugins" [{"id" blank "bthread" "my.ns/p"}]}
           "capability"     {"plugins" [{"id" "p" "bthread" "my.ns/p" "capabilities" [blank]}]}}]
    (is (seq (json-config-errors data)) (str label " " (pr-str blank))))
  (testing "EDN configs are held to the same rule"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-blank keyword :id"
                          (config/resolve-config
                           {:rules [{:id (keyword "") :files ["src/**"]
                                     :check {:type :forbid-patterns :forbid ["x"]}}]})))))

(deftest qualified-symbol-whitespace-test
  (is (seq (json-config-errors {"policy" " my.ns/r " "rules" [check-rule]}))
      "Whitespace is rejected at runtime, as the exported schema pattern does"))

(deftest json-schema-constraints-test
  (let [defs (get (json/read-str (config/json-schema-string) :key-fn identity) "$defs")
        prop (fn [d & ks] (get-in defs (into [d "properties"] ks)))]
    (is (not (clojure.string/includes? (config/json-schema-string) "#/definitions/")))
    (is (= {"type" "string" "minLength" 1 "pattern" "\\S"} (prop "DeterministicRule" "id")))
    (is (= 1 (prop "SemanticRule" "files" "minItems")))
    (is (= 1 (prop "SemanticRule" "questions" "minProperties")))
    (is (= {"minLength" 1 "pattern" "\\S"} (prop "SemanticRule" "questions" "propertyNames")))
    (is (= 1 (prop "Graph" "max-depth" "minimum")))
    (is (= 1 (get-in defs ["ChoicePred" "minProperties"])))
    (is (= 1 (prop "ChoicePred" "in" "minItems")))
    (is (= [2 255] ((juxt #(get % "minProperties") #(get % "maxProperties"))
                    (prop "Config" "catalogs" "additionalProperties"))))))

(deftest forbid-closed-over-locals-json-test
  (testing "JSON and EDN resolve to the same config, with and without :arg"
    (doseq [arg [nil 1]]
      (is (= (config/resolve-config
              {:rules [{:id :r :files ["src/**"]
                        :check (cond-> {:type :forbid-closed-over-locals :calls ["a/b"]}
                                 arg (assoc :arg arg))}]})
             (config/parse-json-string
              (json/write-str
               {"rules" [{"id" "r" "files" ["src/**"]
                          "check" (cond-> {"type" "forbid-closed-over-locals" "calls" ["a/b"]}
                                    arg (assoc "arg" arg))}]}))))))

  (testing "the exported JSON Schema describes the check"
    (let [branch (->> (json/read-str (config/json-schema-string) :key-fn identity)
                      (tree-seq coll? #(if (map? %) (vals %) %))
                      (filter #(and (map? %)
                                    (= "forbid-closed-over-locals"
                                       (get-in % ["properties" "type" "const"]))))
                      first)]
      (is (= ["type" "calls"] (get branch "required")))
      (is (false? (get branch "additionalProperties")))
      (is (= 1 (get-in branch ["properties" "calls" "minItems"])))
      (is (= 0 (get-in branch ["properties" "arg" "minimum"]))))))
