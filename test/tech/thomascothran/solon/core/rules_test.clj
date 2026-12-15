(ns tech.thomascothran.solon.core.rules-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.rules :as rules]))

(deftest ns-and-var-pattern-matching-test
  (testing "Namespace glob matching supports exact, *, intra-segment *, and **"
    (is (true? (rules/ns-matches-pattern? "next.jdbc" "next.jdbc")))
    (is (false? (rules/ns-matches-pattern? "next.jdbc.sql" "next.jdbc")))
    (is (true? (rules/ns-matches-pattern? "next.jdbc" "next.jdbc.**")))
    (is (true? (rules/ns-matches-pattern? "next.jdbc.sql" "next.jdbc.**")))
    (is (true? (rules/ns-matches-pattern? "next.jdbc.result-set.core" "next.jdbc.**")))
    (is (true? (rules/ns-matches-pattern? "app.db.core" "**.db.**")))
    (is (true? (rules/ns-matches-pattern? "db.core" "**.db.**")))
    (is (true? (rules/ns-matches-pattern? "app.db" "**.db.**")))
    (is (false? (rules/ns-matches-pattern? "app.domain.core" "**.db.**")))
    (is (true? (rules/ns-matches-pattern? "app.infra.db" "app.infra.*")))
    (is (false? (rules/ns-matches-pattern? "app.infra.db.pool" "app.infra.*")))
    (is (true? (rules/ns-matches-pattern? "app.orders-test" "app.*-test"))))

  (testing "Qualified var glob matching"
    (is (true? (rules/var-matches-pattern? "clojure.core/eval" "clojure.core/eval")))
    (is (false? (rules/var-matches-pattern? "clojure.core/map" "clojure.core/eval")))
    (is (true? (rules/var-matches-pattern? "next.jdbc.sql/query" "next.jdbc.**")))
    (is (true? (rules/var-matches-pattern? "next.jdbc.sql/query" "next.jdbc.**/*")))
    (is (true? (rules/var-matches-pattern? "next.jdbc/execute!" "next.jdbc/*!")))
    (is (false? (rules/var-matches-pattern? "next.jdbc/get-datasource" "next.jdbc/*!")))))

(deftest parse-module-path-test
  (testing "Extracts module name, facade flag, and relative subpath"
    (is (= {:module "billing" :subpath nil :facade? true}
           (rules/parse-module-path "src/**/domain/*" "src/app/domain/billing.clj")))
    (is (= {:module "billing" :subpath "impl/tax.clj" :facade? false}
           (rules/parse-module-path "src/**/domain/*" "src/app/domain/billing/impl/tax.clj")))
    (is (= {:module "auth" :subpath "api.cljc" :facade? false}
           (rules/parse-module-path "src/**/domain/*" "src/domain/auth/api.cljc")))
    (is (= {:module "billing" :subpath "rules.clj" :facade? false}
           (rules/parse-module-path "domain/*" "domain/billing/rules.clj")))
    (is (nil? (rules/parse-module-path "src/**/domain/*" "src/app/service/billing.clj")))))

(def sample-clojure-facts
  {:namespaces
   [{:path "src/app/domain/billing.clj" :ns "app.domain.billing" :location {:line 1 :col 1 :end-line 3 :end-col 1}}
    {:path "src/app/domain/billing/api.clj" :ns "app.domain.billing.api" :location {:line 1 :col 1 :end-line 3 :end-col 1}}
    {:path "src/app/domain/billing/internal.clj" :ns "app.domain.billing.internal" :location {:line 1 :col 1 :end-line 3 :end-col 1}}
    {:path "src/app/domain/ledger/core.clj" :ns "app.domain.ledger.core" :location {:line 1 :col 1 :end-line 5 :end-col 1}}
    {:path "src/app/service/orders.clj" :ns "app.service.orders" :location {:line 1 :col 1 :end-line 4 :end-col 1}}
    {:path "src/app/infra/db.clj" :ns "app.infra.db" :location {:line 1 :col 1 :end-line 4 :end-col 1}}
    {:path "test/app/domain/billing_test.clj" :ns "app.domain.billing-test" :location {:line 1 :col 1 :end-line 3 :end-col 1}}]
   :requires
   [;; Same-module internal require (allowed)
    {:path "src/app/domain/billing.clj" :from "app.domain.billing" :to "app.domain.billing.internal"
     :location {:line 2 :col 14}}
    ;; Cross-module facade require (allowed)
    {:path "src/app/domain/ledger/core.clj" :from "app.domain.ledger.core" :to "app.domain.billing"
     :location {:line 2 :col 14}}
    ;; Cross-module public api.clj require (allowed when :public ["api.clj"])
    {:path "src/app/domain/ledger/core.clj" :from "app.domain.ledger.core" :to "app.domain.billing.api"
     :location {:line 3 :col 14}}
    ;; Cross-module private internal require (VIOLATION!)
    {:path "src/app/domain/ledger/core.clj" :from "app.domain.ledger.core" :to "app.domain.billing.internal"
     :location {:line 4 :col 14}}
    ;; Domain requiring infra directly (forbid-requires VIOLATION!)
    {:path "src/app/domain/ledger/core.clj" :from "app.domain.ledger.core" :to "app.infra.db"
     :location {:line 5 :col 14}}
    ;; Test requiring internal (allowed via :allow-from)
    {:path "test/app/domain/billing_test.clj" :from "app.domain.billing-test" :to "app.domain.billing.internal"
     :location {:line 2 :col 14}}]
   :var-usages
   [{:path "src/app/domain/ledger/core.clj"
     :from-ns "app.domain.ledger.core" :from-var "bad-eval"
     :to-ns "clojure.core" :to-var "eval"
     :location {:line 10 :col 4}}
    {:path "src/app/service/orders.clj"
     :from-ns "app.service.orders" :from-var "ok-fn"
     :to-ns "clojure.core" :to-var "inc"
     :location {:line 8 :col 4}}]
   :definitions []
   :errors []})

(def sample-files
  (mapv (fn [{:keys [path ns]}]
          {:path path :content (str "(ns " ns ")")})
        (:namespaces sample-clojure-facts)))

(deftest deterministic-rules-evaluation-test
  (testing ":module-encapsulation allows same-module, facade, :public, and :allow-from, and flags cross-module internals"
    (let [cfg (config/resolve-config
               {:rules [{:id :domain-encapsulation
                         :files ["src/**/*.clj" "test/**/*.clj"]
                         :check {:type :module-encapsulation
                                 :module-pattern "src/**/domain/*"
                                 :public ["api.clj"]
                                 :allow-from ["test/**/*.clj"]}
                         :message "Do not import internals of another domain module."}]})
          units (rules/resolve-deterministic-units (:rules cfg)
                                                   {:files sample-files
                                                    :clojure sample-clojure-facts})
          findings (vec (mapcat :findings units))]
      (is (= 1 (count findings)))
      (let [f (first findings)]
        (is (= :domain-encapsulation (:rule-id f)))
        (is (= :fail (:severity f)))
        (is (= :module-encapsulation (:check-type f)))
        (is (= "src/app/domain/ledger/core.clj" (get-in f [:target :path])))
        (is (= {:line 4 :col 14} (get-in f [:target :location])))
        (is (= "billing" (get-in f [:evidence :module])))
        (is (= "ledger" (get-in f [:evidence :caller-module]))))))

  (testing ":forbid-requires enforces namespace and target-file boundaries with allow overrides"
    (let [cfg (config/resolve-config
               {:rules [{:id :domain-no-infra
                         :files ["src/**/domain/**/*.clj"]
                         :severity :warn
                         :check {:type :forbid-requires
                                 :forbid-ns ["**.infra.**"]
                                 :allow-ns ["app.infra.protocol"]}}]})
          units (rules/resolve-deterministic-units (:rules cfg)
                                                   {:files sample-files
                                                    :clojure sample-clojure-facts})
          findings (vec (mapcat :findings units))]
      (is (= 1 (count findings)))
      (is (= :warn (:severity (first findings))))
      (is (= "app.infra.db" (get-in (first findings) [:evidence :to])))
      (is (= {:line 5 :col 14} (get-in (first findings) [:target :location])))))

  (testing ":forbid-var-usages flags forbidden calls with exact location and caller symbol"
    (let [cfg (config/resolve-config
               {:rules [{:id :no-eval
                         :files ["src/**/*.clj"]
                         :check {:type :forbid-var-usages
                                 :forbid ["clojure.core/eval"]}}]})
          units (rules/resolve-deterministic-units (:rules cfg)
                                                   {:files sample-files
                                                    :clojure sample-clojure-facts})
          findings (vec (mapcat :findings units))]
      (is (= 1 (count findings)))
      (is (= "app.domain.ledger.core/bad-eval" (get-in (first findings) [:target :symbol])))
      (is (= "clojure.core/eval" (get-in (first findings) [:evidence :to])))))

  (testing "Parse errors on matched files emit fail-closed extraction-error units"
    (let [cfg (config/resolve-config
               {:rules [{:id :no-infra
                         :files ["src/**/*.clj"]
                         :check {:type :forbid-requires :forbid-ns ["**.infra.**"]}}]})
          units (rules/resolve-deterministic-units
                 (:rules cfg)
                 {:files [{:path "src/app/broken.clj" :content "(ns app.broken ("}]
                  :clojure {:namespaces [] :requires [] :var-usages [] :definitions []
                            :errors [{:path "src/app/broken.clj"
                                      :type :solon/parse-error
                                      :message "EOF while reading"
                                      :location {:line 1 :col 16}}]}})]
      (is (= 1 (count units)))
      (is (some? (:extraction-error (first units)))))))

(deftest hybrid-transitive-graph-rule-test
  (let [graph-files [{:path "src/app/domain/orders.clj" :content "(ns app.domain.orders)"}
                     {:path "src/app/domain/catalog.clj" :content "(ns app.domain.catalog)"}
                     {:path "src/app/service/billing.clj" :content "(ns app.service.billing)"}
                     {:path "src/app/infra/db.clj" :content "(ns app.infra.db)"}]
        graph-clj {:namespaces
                   [{:path "src/app/domain/orders.clj" :ns "app.domain.orders" :location {:line 1 :col 1}}
                    {:path "src/app/domain/catalog.clj" :ns "app.domain.catalog" :location {:line 1 :col 1}}
                    {:path "src/app/service/billing.clj" :ns "app.service.billing" :location {:line 1 :col 1}}
                    {:path "src/app/infra/db.clj" :ns "app.infra.db" :location {:line 1 :col 1}}]
                   :requires
                   [{:path "src/app/domain/orders.clj" :from "app.domain.orders" :to "app.service.billing"
                     :location {:line 2 :col 14}}
                    {:path "src/app/service/billing.clj" :from "app.service.billing" :to "app.infra.db"
                     :location {:line 2 :col 14}}
                    ;; Cycle edge back to service to prove BFS terminates safely
                    {:path "src/app/infra/db.clj" :from "app.infra.db" :to "app.service.billing"
                     :location {:line 3 :col 14}}]
                   :definitions
                   [{:path "src/app/domain/orders.clj" :ns "app.domain.orders" :name "place-order"
                     :symbol "app.domain.orders/place-order" :kind :defn :callable? true :private? false
                     :source "(defn place-order [] (billing/charge))" :location {:line 4 :col 1 :end-line 4 :end-col 39}}
                    {:path "src/app/domain/orders.clj" :ns "app.domain.orders" :name "pure-total"
                     :symbol "app.domain.orders/pure-total" :kind :defn :callable? true :private? false
                     :source "(defn pure-total [xs] (reduce + xs))" :location {:line 6 :col 1 :end-line 6 :end-col 37}}
                    {:path "src/app/service/billing.clj" :ns "app.service.billing" :name "charge"
                     :symbol "app.service.billing/charge" :kind :defn :callable? true :private? false
                     :source "(defn charge [] (db/insert!))" :location {:line 4 :col 1 :end-line 4 :end-col 30}}
                    {:path "src/app/infra/db.clj" :ns "app.infra.db" :name "insert!"
                     :symbol "app.infra.db/insert!" :kind :defn :callable? true :private? false
                     :source "(defn insert! [] :sql)" :location {:line 4 :col 1 :end-line 4 :end-col 23}}]
                   :var-usages
                   [{:path "src/app/domain/orders.clj" :from-ns "app.domain.orders" :from-var "place-order"
                     :to-ns "app.service.billing" :to-var "charge" :location {:line 4 :col 22}}
                    {:path "src/app/service/billing.clj" :from-ns "app.service.billing" :from-var "charge"
                     :to-ns "app.infra.db" :to-var "insert!" :location {:line 4 :col 17}}]
                   :errors []}]

    (testing "Require-graph planning & transitive propagation with shortest trace and cycle safety"
      (let [cfg (config/resolve-config
                 {:rules [{:id :domain-no-db
                           :files ["src/**/domain/**/*.clj"]
                           :graph {:edges :require}
                           :questions {:does-db {:type :noul
                                                 :ask "Does this file perform direct DB/I/O?"
                                                 :fail [:>= 0.80]}}
                           :message "Domain namespaces may not transitively depend on DB/I/O."}]})
            rule (first (:rules cfg))
            plan (rules/plan-graph-rule rule {:files graph-files :clojure graph-clj})
            leaf-paths (set (map :leaf-node-id (:leaf-units plan)))]
        (is (= #{"src/app/domain/orders.clj"
                 "src/app/domain/catalog.clj"
                 "src/app/service/billing.clj"
                 "src/app/infra/db.clj"}
               leaf-paths))
        (is (every? :suppress-findings? (:leaf-units plan)))
        (let [findings (rules/propagate-graph-rule
                        plan
                        {"src/app/infra/db.clj"
                         {:findings [{:severity :fail :predicate [:>= 0.80]}]
                          :answers {:does-db {:type :noul :noul 0.96}}}})]
          (is (= 1 (count findings)))
          (let [f (first findings)]
            (is (= :fail (:severity f)))
            (is (= "src/app/domain/orders.clj" (get-in f [:target :path])))
            (is (= {:line 2 :col 14} (get-in f [:target :location])))
            (is (= ["app.domain.orders" "app.service.billing" "app.infra.db"] (:trace f)))
            (is (= "src/app/infra/db.clj" (get-in f [:leaf :path])))))))

    (testing "Git-scoped require-graph rule pulls in upstream roots when downstream leaf changes"
      (let [cfg (config/resolve-config
                 {:rules [{:id :domain-no-db
                           :files ["src/**/domain/**/*.clj"]
                           :graph {:edges :require}
                           :questions {:does-db {:type :noul :ask "DB?" :fail [:>= 0.80]}}}]})
            rule (first (:rules cfg))
            ;; Only infra/db.clj changed in diff, all-files has full repo
            plan (rules/plan-graph-rule rule {:files [(nth graph-files 3)]
                                              :all-files graph-files
                                              :clojure graph-clj})]
        ;; orders.clj reaches infra/db.clj -> in scope; catalog.clj does not -> excluded!
        (is (= ["src/app/domain/orders.clj"] (:roots plan)))))

    (testing "Call-graph rule traces symbol-level reachability without flagging pure siblings"
      (let [cfg (config/resolve-config
                 {:rules [{:id :pure-domain-fns
                           :files ["src/**/domain/**/*.clj"]
                           :scope :public-fn
                           :graph {:edges :call}
                           :questions {:does-db {:type :noul :ask "Direct DB I/O?" :fail [:>= 0.80]}}}]})
            rule (first (:rules cfg))
            plan (rules/plan-graph-rule rule {:files graph-files :clojure graph-clj})
            findings (rules/propagate-graph-rule
                      plan
                      {"app.infra.db/insert!"
                       {:findings [{:severity :fail :predicate [:>= 0.80]}]
                        :answers {:does-db {:type :noul :noul 0.95}}}})]
        (is (= 1 (count findings)))
        (is (= "app.domain.orders/place-order" (get-in (first findings) [:target :symbol])))
        (is (= ["app.domain.orders/place-order"
                "app.service.billing/charge"
                "app.infra.db/insert!"]
               (:trace (first findings))))))))

(deftest hunk-level-diff-filtering-test
  (let [cfg (config/resolve-config
             {:rules [{:id :fn-quality
                       :files ["src/**/*.clj"]
                       :scope :public-fn
                       :questions {:ok {:type :noul :ask "Good?" :warn [:< 0.5]}}}
                      {:id :doc-quality
                       :files ["src/**/*.clj"]
                       :scope :docstring
                       :questions {:ok {:type :noul :ask "Good doc?" :warn [:< 0.5]}}}]})
        clj-facts {:namespaces [{:path "src/app/a.clj" :ns "app.a" :doc "NS doc"
                                 :location {:line 1 :col 1 :end-line 2 :end-col 1}
                                 :doc-location {:line 2 :col 3 :end-line 2 :end-col 11}}]
                   :definitions [{:path "src/app/a.clj" :ns "app.a" :name "alpha" :symbol "app.a/alpha"
                                  :kind :defn :callable? true :private? false :doc "Alpha doc"
                                  :source "(defn alpha [] 1)"
                                  :location {:line 4 :col 1 :end-line 6 :end-col 5}
                                  :doc-location {:line 5 :col 3 :end-line 5 :end-col 14}}
                                 {:path "src/app/a.clj" :ns "app.a" :name "beta" :symbol "app.a/beta"
                                  :kind :defn :callable? true :private? false :doc "Beta doc"
                                  :source "(defn beta [] 2)"
                                  :location {:line 10 :col 1 :end-line 14 :end-col 5}
                                  :doc-location {:line 11 :col 3 :end-line 11 :end-col 13}}]
                   :requires [] :var-usages [] :errors []}
        files [{:path "src/app/a.clj" :content "..."}]]
    (testing "Only symbols overlapping changed hunks are emitted"
      (let [units (facts/resolve-rule-units (:rules cfg)
                                            {:files files
                                             :clojure clj-facts
                                             :changed-lines {"src/app/a.clj" [[12 13]]}})]
        (is (= ["app.a/beta" "app.a/beta"]
               (mapv #(get-in % [:target :symbol]) units)))))

    (testing ":all changed-lines includes every symbol"
      (let [units (facts/resolve-rule-units (:rules cfg)
                                            {:files files
                                             :clojure clj-facts
                                             :changed-lines {"src/app/a.clj" :all}})]
        (is (= #{"app.a" "app.a/alpha" "app.a/beta"}
               (set (map #(get-in % [:target :symbol]) units))))))))
