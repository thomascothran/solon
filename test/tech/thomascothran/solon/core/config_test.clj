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
                       "           {:id :audit :bthread my.ns/make-audit :await? true :capabilities #{:clojure/symbols}}]"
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
                       "          :graph {:edges :call :include-self? false}"
                       "          :questions {:db {:type :noul :ask \"DB?\" :fail [:>= 0.8]}}}]}")
          resolved (config/parse-edn-string edn-str)]
      (is (= 2 (count (:plugins resolved))))
      (is (= 'my.ns/make-guard (get-in resolved [:plugins 0 :bthread])))
      (is (false? (get-in resolved [:plugins 0 :await?])))
      (is (true? (get-in resolved [:plugins 1 :await?])))
      (is (= #{:clojure/symbols} (get-in resolved [:plugins 1 :capabilities])))
      (is (= 'my.ns/route-policy (get-in resolved [:policy :router])))
      (is (= {:max-warns 1} (get-in resolved [:policy :config])))
      (is (= [:deterministic :deterministic :deterministic :graph :graph]
             (mapv :kind (:rules resolved))))
      (is (= :file (:scope (nth (:rules resolved) 3))))
      (is (= :fn (:scope (nth (:rules resolved) 4))))))

  (testing "Plugin-only config allows empty :rules and shorthand :policy symbol"
    (let [resolved (config/parse-edn-string
                    "{:plugins [{:id :p1 :bthread my.ns/p1 :await? true}]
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
