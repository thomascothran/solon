(ns tech.thomascothran.solon.api-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.api :as api]))

(def example-root "examples/basic")
(def example-mock "examples/basic/mock-responses.edn")

(defn- make-counting-decisions-http
  [calls-atom]
  (fn [_url {:keys [body]}]
    (swap! calls-atom inc)
    (let [req (json/read-str body)
          qs (:questions req)
          answers (into {}
                        (map (fn [[qid q]]
                               [qid
                                (case (:type q)
                                  "noul" {:type "noul" :noul 0.05}
                                  "score" {:type "score"
                                           :score 4.0
                                           :confidence 0.95
                                           :legend {:0 "a" :4 "e"}
                                           :probabilities {:0 0.0 :1 0.0 :2 0.0 :3 0.0 :4 1.0}}
                                  "choice" {:type "choice"
                                            :choice "ledger"
                                            :confidence 0.95
                                            :probabilities {:ledger 0.95 :billing 0.03 :auth 0.02}})]))
                        qs)]
      {:status 200
       :body (json/write-str {:answers answers})})))

(deftest api-in-memory-programmatic-check-test
  (testing "runs fully in-memory with config map, extract-fn, and mock responses"
    (let [res (api/check! {:config {:rules [{:id :domain-purity
                                             :files ["src/**/*.clj"]
                                             :questions {:sql {:type :noul
                                                               :ask "Contains SQL?"
                                                               :fail [:>= 0.80]
                                                               :message "Keep SQL out."}}}]}
                           :extract-fn (fn [_] [{:path "src/rules.clj" :content "(def q \"SELECT *\")"}])
                           :mock-responses {[:domain-purity "src/rules.clj"]
                                            {:sql {:type :noul :noul 0.95}}}
                           :format :edn})
          parsed (edn/read-string (:report res))]
      (is (= :fail (:verdict res)))
      (is (= 1 (:exit-code res)))
      (is (= :edn (:format res)))
      (is (= :fail (:verdict parsed)))
      (is (= 1 (get-in parsed [:counts :fail]))))))

(deftest api-multi-format-reports-test
  (testing "supports :terminal, :markdown, :edn, and :json formats"
    (doseq [fmt [:terminal :markdown :edn :json]]
      (let [res (api/check! {:root example-root
                             :mock-responses example-mock
                             :format fmt})]
        (is (= :fail (:verdict res)))
        (is (= 1 (:exit-code res)))
        (is (= fmt (:format res)))
        (case fmt
          :terminal (is (str/includes? (:report res) "Solon Verdict: FAIL"))
          :markdown (is (str/includes? (:report res) "## Solon Verdict: **FAIL**"))
          :edn      (is (= :fail (:verdict (edn/read-string (:report res)))))
          :json     (is (= "fail" (:verdict (json/read-str (:report res))))))))))

(deftest api-disk-cache-end-to-end-test
  (let [tmp-cache (str (fs/create-temp-dir {:prefix "solon-api-cache-"}))]
    (try
      (let [http-calls (atom 0)
            http-stub (make-counting-decisions-http http-calls)
            r1 (api/check! {:root example-root
                            :provider :openrouter
                            :cache-dir tmp-cache
                            :http-post-fn http-stub})]
        (is (= :pass (:verdict r1)))
        (is (= 5 @http-calls) "First run executes 5 model calls")
        (is (= 0 (get-in r1 [:policy-result :counts :cached])))

        (let [r2 (api/check! {:root example-root
                              :provider :openrouter
                              :cache-dir tmp-cache
                              :http-post-fn http-stub})]
          (is (= :pass (:verdict r2)))
          (is (= 5 @http-calls) "Second run hits disk cache and makes 0 new model calls")
          (is (= 5 (get-in r2 [:policy-result :counts :cached]))))

        (let [r3 (api/check! {:root example-root
                              :provider :openrouter
                              :cache-dir tmp-cache
                              :cache? false
                              :http-post-fn http-stub})]
          (is (= :pass (:verdict r3)))
          (is (= 10 @http-calls) ":cache? false bypasses disk cache")
          (is (= 0 (get-in r3 [:policy-result :counts :cached])))))
      (finally
        (fs/delete-tree tmp-cache)))))

(deftest api-load-config-and-format-report-test
  (let [cfg (api/load-config {:root example-root})]
    (is (= 3 (count (:rules cfg)))))
  (let [res (api/check! {:root example-root :dry-run? true})]
    (is (str/includes? (api/format-report :markdown (:policy-result res))
                       "## Solon Verdict: **PASS**"))))

(deftest api-structured-state-and-context-cache-invalidation-test
  (let [tmp-proj (fs/create-temp-dir {:prefix "solon-api-ctx-"})
        tmp-cache (str (fs/create-temp-dir {:prefix "solon-api-ctx-cache-"}))]
    (try
      (fs/create-dirs (fs/path tmp-proj "docs/domains"))
      (fs/create-dirs (fs/path tmp-proj "src/billing"))
      (spit (str (fs/path tmp-proj "docs/domains.md")) "# Domains v1")
      (spit (str (fs/path tmp-proj "docs/domains/billing.md")) "# Billing v1")
      (spit (str (fs/path tmp-proj "docs/domains/stocking.md")) "# Stocking v1")
      (spit (str (fs/path tmp-proj "src/billing/invoice.clj")) "(ns billing.invoice)")
      (spit (str (fs/path tmp-proj "solon.edn"))
            (pr-str
             {:provider {:type :openrouter :model "typesafe/jev-1.14"}
              :contexts {:domains {:file "docs/domains.md"}
                         :all-domains {:files ["docs/domains/*.md"]}}
              :rules [{:id :billing-ownership
                       :files ["src/billing/**/*.clj"]
                       :context [:domains :all-domains]
                       :questions {:owns {:type :noul :ask "Belongs to billing?" :fail [:< 0.50]}}}
                      {:id :no-sql
                       :files ["src/billing/**/*.clj"]
                       :questions {:sql {:type :noul :ask "Uses SQL?" :fail [:>= 0.80]}}}]}))

      (let [captured (atom [])
            http-stub (fn [_url {:keys [body]}]
                        (let [req (json/read-str body)
                              qs (:questions req)]
                          (swap! captured conj req)
                          {:status 200
                           :body (json/write-str
                                  {:answers
                                   (into {}
                                         (map (fn [[qid _]]
                                                [qid {:type "noul"
                                                      :noul (if (= qid :owns) 0.95 0.05)}]))
                                         qs)})}))]
        (testing "sends structured :state with :context only on rules that attach it"
          (let [r1 (api/check! {:root (str tmp-proj)
                                :provider :openrouter
                                :cache-dir tmp-cache
                                :http-post-fn http-stub})
                by-q (into {} (map (fn [req] [(first (keys (:questions req))) req])) @captured)]
            (is (= :pass (:verdict r1)))
            (is (= 2 (count @captured)))

            (is (= {:path "src/billing/invoice.clj"
                    :scope "file"
                    :content "(ns billing.invoice)"}
                   (get-in (get by-q :owns) [:state :target])))
            (is (= "# Domains v1"
                   (get-in (get by-q :owns) [:state :context :domains])))
            (is (= "# Billing v1"
                   (get (get-in (get by-q :owns) [:state :context :all-domains])
                        (keyword "docs/domains/billing.md"))))
            (is (= "# Stocking v1"
                   (get (get-in (get by-q :owns) [:state :context :all-domains])
                        (keyword "docs/domains/stocking.md"))))
            (is (nil? (get-in (get by-q :sql) [:state :context]))
                "Unrelated rule must not receive :context")))

        (testing "editing a referenced context doc invalidates ONLY rules attaching it"
          (let [r2 (api/check! {:root (str tmp-proj)
                                :provider :openrouter
                                :cache-dir tmp-cache
                                :http-post-fn http-stub})]
            (is (= 2 (count @captured)) "Repeat run hits cache for both rules")
            (is (= 2 (get-in r2 [:policy-result :counts :cached]))))

          (spit (str (fs/path tmp-proj "docs/domains/billing.md")) "# Billing v2 — updated")
          (let [r3 (api/check! {:root (str tmp-proj)
                                :provider :openrouter
                                :cache-dir tmp-cache
                                :http-post-fn http-stub})]
            (is (= 3 (count @captured)) "Only :billing-ownership should miss cache")
            (is (= 1 (get-in r3 [:policy-result :counts :cached])) ":no-sql remains cached")
            (is (= "# Billing v2 — updated"
                   (get (get-in (last @captured) [:state :context :all-domains])
                        (keyword "docs/domains/billing.md"))))))

        (testing "missing context file fails closed even during --dry-run"
          (fs/delete (fs/path tmp-proj "docs/domains.md"))
          (let [ex (try
                     (api/check! {:root (str tmp-proj)
                                  :dry-run? true})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :solon/context-error (:type (ex-data ex)))))))
      (finally
        (fs/delete-tree tmp-proj)
        (fs/delete-tree tmp-cache)))))

(deftest api-check-preserves-evaluated-unit-answers-test
  (testing "check! preserves normalized :answers on :evaluated-units (live, cached, and in EDN report)"
    (let [tmp-cache (fs/create-temp-dir {:prefix "solon-api-ans-cache-"})
          calls (atom 0)
          cfg {:rules [{:id :io-check
                        :files ["src/**/*.clj"]
                        :questions {:does-io {:type :noul
                                              :ask "Performs direct I/O?"
                                              :fail [:>= 0.70]}
                                    :layer {:type :choice
                                            :ask "Architectural layer?"
                                            :options {:domain "Pure business rules"
                                                      :io "I/O adapter"}
                                            :warn {:is :io :p [:>= 0.99]}}}}]}
          http-stub (fn [_url _opts]
                      (swap! calls inc)
                      {:status 200
                       :body (json/write-str
                               {:answers {:does-io {:type "noul" :noul 0.08}
                                          :layer {:type "choice"
                                                  :choice "domain"
                                                  :confidence 0.93
                                                  :probabilities {:domain 0.93 :io 0.07}}}})})]
      (try
        (let [run-once #(api/check! {:config cfg
                                     :extract-fn (fn [_] [{:path "src/billing.clj" :content "(ns billing)"}])
                                     :provider :openrouter
                                     :cache-dir (str tmp-cache)
                                     :http-post-fn http-stub
                                     :format :edn})
              r1 (run-once)
              r2 (run-once)
              expected-answers {:does-io {:type :noul :noul 0.08}
                                :layer {:type :choice
                                        :choice :domain
                                        :confidence 0.93
                                        :probabilities {:domain 0.93 :io 0.07}}}
              parsed (edn/read-string (:report r2))]
          (is (= :pass (:verdict r1)))
          (is (= 1 @calls))
          (is (= expected-answers (get-in r1 [:policy-result :evaluated-units 0 :answers])))
          (is (true? (get-in r2 [:policy-result :evaluated-units 0 :cached?])))
          (is (= expected-answers (get-in r2 [:policy-result :evaluated-units 0 :answers])))
          (is (= expected-answers (get-in parsed [:evaluated-units 0 :answers]))))
        (finally
          (fs/delete-tree tmp-cache))))))

(deftest api-evaluate-ad-hoc-test
  (testing "evaluate! runs a single ad-hoc decision call via HTTP stub with :instructions/:criteria"
    (let [seen (atom nil)
          res (api/evaluate!
                {:state {:title "Refactor pricing" :diff "- a
+ b"}
                 :questions {:pr-type {:type :choice
                                       :instructions "Classify PR."
                                       :criteria {:refactor "Behavior-preserving refactor"
                                                  :behavior-change "Changes behavior"}}
                             :sneaky? {:type :noul
                                       :instructions "Hidden behavior change?"}
                             :quality {:type :score
                                       :instructions "Code quality?"
                                       :criteria ["Bad" "Okay" "Good" "Great"]}}
                 :provider :openrouter
                 :http-post-fn (fn [_url {:keys [body]}]
                                 (reset! seen (json/read-str body))
                                 {:status 200
                                  :body (json/write-str
                                          {:answers
                                           {:pr-type {:type "choice"
                                                      :choice "refactor"
                                                      :confidence 0.96
                                                      :probabilities {:refactor 0.96
                                                                      :behavior-change 0.04}}
                                            :sneaky? {:type "noul" :noul 0.04}
                                            :quality {:type "score"
                                                      :score 2.4
                                                      :confidence 0.88
                                                      :legend {:0 "Bad" :1 "Okay" :2 "Good" :3 "Great"}
                                                      :probabilities {:0 0.0 :1 0.1 :2 0.5 :3 0.4}}}})})})]
      (is (= :openrouter-decisions (:provider res)))
      (is (= {:title "Refactor pricing" :diff "- a
+ b"} (:state @seen)))
      (is (= :refactor (get-in res [:answers :pr-type :choice])))
      (is (= 0.04 (get-in res [:answers :sneaky? :noul])))
      (is (= 3.4 (get-in res [:answers :quality :score])))
      (is (= 2.4 (get-in res [:answers :quality :raw-score])))))

  (testing "evaluate! supports flat :mock-responses maps"
    (let [res (api/evaluate!
                {:state {:diff "+ (def x 1)"}
                 :questions {:sneaky? {:type :noul :ask "Hidden change?"}}
                 :mock-responses {:sneaky? {:noul 0.77}}})]
      (is (= :solon/mock (:provider res)))
      (is (= 0.77 (get-in res [:answers :sneaky? :noul])))))

  (testing "evaluate! fails closed on pre-flight budget overflow without calling HTTP"
    (let [called? (atom false)
          ex (try
               (api/evaluate!
                 {:state {:diff (apply str (repeat 500 "x"))}
                  :questions {:q {:type :noul :ask "Ok?"}}
                  :max-bytes 100
                  :provider :openrouter
                  :http-post-fn (fn [_ _] (reset! called? true) {:status 200 :body "{}"})})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (false? @called?))
      (is (= :solon/context-budget-exceeded (:type (ex-data ex))))))

  (testing "evaluate! maps HTTP 413 provider errors to :solon/context-budget-exceeded"
    (let [ex (try
               (api/evaluate!
                 {:state {:diff "hi"}
                  :questions {:q {:type :noul :ask "Ok?"}}
                  :provider :openrouter
                  :http-post-fn (fn [_ _] {:status 413 :body "Payload too large"})})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/context-budget-exceeded (:type (ex-data ex)))))))
