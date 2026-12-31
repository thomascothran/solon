(ns tech.thomascothran.solon.api-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.pavlov.bthread]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.host.credentials :as creds]))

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

(deftest model-matches-the-provider-in-use-test
  (doseq [[why provider-config opts expected]
          [["no provider config" nil {} "typesafe/jev-1.14"]
           ["provider chosen by option" nil {:provider :typesafe} "jev-1.16.0"]
           ["provider chosen by config" {:type :typesafe} {} "jev-1.16.0"]
           ["configured model belongs to another provider"
            {:type :openrouter :model "typesafe/jev-1.14"} {:provider :typesafe} "jev-1.16.0"]
           ["configured model belongs to the same provider"
            {:type :typesafe-decisions :model "jev-1.14.0"} {:provider :typesafe} "jev-1.14.0"]
           ["configured model names no provider"
            {:model "jev-1.14.0"} {:provider :typesafe} "jev-1.14.0"]
           ["explicit model wins"
            {:type :openrouter :model "typesafe/jev-1.14"}
            {:provider :typesafe :model "jev-1.13.0"} "jev-1.13.0"]]]
    (testing why
      (let [resolved (api/resolve-config
                       (cond-> {:rules [{:id :r :files ["*.md"]
                                         :questions {:q {:type :noul :ask "Ok?" :fail [:< 0.1]}}}]}
                         provider-config (assoc :provider provider-config)))
            setup (api/build-ai-setup resolved (assoc opts :http-post-fn (fn [_ _] nil)))]
        (is (= expected (:model setup)))
        (is (= expected (get-in setup [:ai-config :provider-options :model])))))))

(defn- git-cmd!
  [dir & args]
  (let [pb (doto (ProcessBuilder. ^java.util.List (into ["git"] args))
             (.directory (java.io.File. (str dir)))
             (.redirectErrorStream true))
        proc (.start pb)
        out (slurp (.getInputStream proc))
        exit (.waitFor proc)]
    (when-not (zero? exit)
      (throw (ex-info (str "git failed: " out) {:args args :exit exit})))
    out))

(deftest symbol-scopes-end-to-end-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-m4-e2e-"})]
    (try
      (fs/create-dirs (fs/path tmp "src" "domain" "ledger"))
      (fs/create-dirs (fs/path tmp ".clj-kondo"))
      (spit (str (fs/path tmp ".clj-kondo" "config.edn"))
            (pr-str {:lint-as {'app.macros/defservice 'clojure.core/defn}}))
      (spit (str (fs/path tmp "src" "domain" "ledger" "core.clj"))
            (str "(ns domain.ledger.core\n"
                 "  \"Ledger posting operations.\"\n"
                 "  (:require [app.macros :refer [defservice]]))\n\n"
                 "(defn post-entry\n"
                 "  \"Posts a balanced entry.\"\n"
                 "  ([ledger entry] (post-entry ledger entry {}))\n"
                 "  ([ledger entry opts] (conj ledger [entry opts])))\n\n"
                 "(defn send-billing-invoice\n"
                 "  [invoice]\n"
                 "  invoice)\n\n"
                 "(defn- private-helper\n"
                 "  [x]\n"
                 "  x)\n\n"
                 "(defmacro with-audit\n"
                 "  \"Wrap ledger operation with audit metadata.\"\n"
                 "  [body]\n"
                 "  body)\n\n"
                 "(def compute-balance\n"
                 "  \"Compute running balance.\"\n"
                 "  (fn [entries] (count entries)))\n\n"
                 "(defservice record-transfer\n"
                 "  \"Record an inter-account transfer.\"\n"
                 "  [ctx req]\n"
                 "  [ctx req])\n\n"
                 "(def max-batch 50)\n"))

      (testing ":docstring evaluates ns + public callables (including missing docstrings) with exact file:line:col locations"
        (let [cfg {:version 1
                   :rules [{:id :docstrings
                            :scope :docstring
                            :files ["src/**/*.clj"]
                            :questions {:helpful
                                        {:type :score
                                         :ask "Does this docstring clearly explain purpose and contract?"
                                         :levels ["Missing/useless" "Vague" "Adequate" "Clear" "Excellent"]
                                         :fail [:< 3.0]
                                         :message "Public symbol needs a clear docstring."}}}]}
              seen (atom [])
              res (api/check!
                   {:root (str tmp)
                    :config cfg
                    :provider :mock
                    :mock-responses
                    (fn [{:keys [target input]}]
                      (swap! seen conj {:target target :state (:state input)})
                      {:helpful {:score (if (:missing-docstring? target) 1.0 4.5)
                                 :confidence 0.95}})})
              symbols (mapv #(get-in % [:target :symbol]) @seen)
              findings (get-in res [:policy-result :findings])]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= #{"domain.ledger.core"
                   "domain.ledger.core/post-entry"
                   "domain.ledger.core/send-billing-invoice"
                   "domain.ledger.core/with-audit"
                   "domain.ledger.core/compute-balance"
                   "domain.ledger.core/record-transfer"}
                 (set symbols))
              "Should include ns, defn, defmacro, def-fn, and custom lint-as defn, excluding defn- and plain def")
          (is (= 6 (count symbols)))
          (is (= ["domain.ledger.core"
                  "domain.ledger.core/post-entry"
                  "domain.ledger.core/send-billing-invoice"
                  "domain.ledger.core/with-audit"
                  "domain.ledger.core/compute-balance"
                  "domain.ledger.core/record-transfer"]
                 (mapv #(get-in % [:target :symbol])
                       (:evaluated-units (edn/read-string (api/format-report :edn (:policy-result res))))))
              "Report data should sort evaluated units deterministically by line/col")
          (is (= 1 (count findings)))
          (is (= "domain.ledger.core/send-billing-invoice" (get-in findings [0 :target :symbol])))
          (is (true? (get-in findings [0 :target :missing-docstring?])))
          (is (= {:line 10 :col 1 :end-line 12 :end-col 11}
                 (get-in findings [0 :target :location])))
          (is (str/includes? (:report res)
                             "[FAIL] src/domain/ledger/core.clj:10:1 (domain.ledger.core/send-billing-invoice)"))))

      (testing ":public-fn :choice vertical-slice placement flags misplaced public function with exact file:line:col"
        (let [cfg {:version 1
                   :catalogs {:domains {:ledger "Ledger entries and balances"
                                        :billing "Invoicing and payment collection"}}
                   :rules [{:id :ledger-slice-placement
                            :scope :public-fn
                            :files ["src/domain/ledger/**/*.clj"]
                            :questions {:domain
                                        {:type :choice
                                         :ask "Which business domain does this function belong to?"
                                         :options :domains
                                         :fail {:not :ledger :confidence [:>= 0.80]}
                                         :message "Public function belongs in another vertical slice."}}}]}
              res (api/check!
                   {:root (str tmp)
                    :config cfg
                    :provider :mock
                    :format :markdown
                    :mock-responses
                    {"domain.ledger.core/send-billing-invoice"
                     {:domain {:choice :billing :confidence 0.94}}
                     :default
                     {:domain {:choice :ledger :confidence 0.96}}}})
              findings (get-in res [:policy-result :findings])]
          (is (= :fail (:verdict res)))
          (is (= 5 (get-in res [:policy-result :counts :evaluated]))
              "5 public callables evaluated; private-helper and max-batch excluded")
          (is (= 1 (count findings)))
          (is (= "domain.ledger.core/send-billing-invoice"
                 (get-in findings [0 :target :symbol])))
          (is (str/includes? (:report res)
                             "`src/domain/ledger/core.clj:10:1` (`domain.ledger.core/send-billing-invoice`)"))))

      (testing ":fn includes private functions as well as public callables"
        (let [cfg {:version 1
                   :rules [{:id :all-fns
                            :scope :fn
                            :files ["src/domain/ledger/**/*.clj"]
                            :questions {:impure? {:type :noul :ask "Is it impure?" :fail [:>= 0.8]}}}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :provider :mock
                               :mock-responses {:default {:impure? {:noul 0.05}}}})]
          (is (= :pass (:verdict res)))
          (is (= 6 (get-in res [:policy-result :counts :evaluated])))
          (is (some #(= "domain.ledger.core/private-helper" (get-in % [:target :symbol]))
                    (get-in res [:policy-result :evaluated-units])))))

      (testing "pure :file config never invokes clj-kondo"
        (let [cfg {:version 1
                   :rules [{:id :file-only
                            :scope :file
                            :files ["src/**/*.clj"]
                            :questions {:ok? {:type :noul :ask "Bad?" :fail [:>= 0.9]}}}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :provider :mock
                               :kondo-runner (fn [_]
                                               (throw (ex-info "clj-kondo must not run for :file rules" {})))
                               :mock-responses {:default {:ok? {:noul 0.05}}}})]
          (is (= :pass (:verdict res)))
          (is (= 1 (get-in res [:policy-result :counts :evaluated])))))

      (testing "syntax error in a sibling Clojure file fails closed without aborting valid files"
        (spit (str (fs/path tmp "src" "domain" "ledger" "broken.clj"))
              "(ns domain.ledger.broken)\n(defn broken [x\n")
        (let [cfg {:version 1
                   :rules [{:id :pub-check
                            :scope :public-fn
                            :files ["src/domain/ledger/**/*.clj"]
                            :questions {:bad? {:type :noul :ask "Bad?" :fail [:>= 0.9]}}}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :provider :mock
                               :mock-responses {:default {:bad? {:noul 0.05}}}})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= 5 (get-in res [:policy-result :counts :evaluated])))
          (is (= 1 (get-in res [:policy-result :counts :errors])))
          (is (= :solon/parse-error (get-in res [:policy-result :errors 0 :type])))
          (is (= "src/domain/ledger/broken.clj" (get-in res [:policy-result :errors 0 :target :path])))
          (is (str/includes? (:report res) "[ERROR] src/domain/ledger/broken.clj:")))
        (fs/delete (fs/path tmp "src" "domain" "ledger" "broken.clj")))

      (testing "Git-scoped (--commit) symbol evaluation reads blobs from Git history and reports exact file:line:col"
        (git-cmd! tmp "init" "-b" "main")
        (git-cmd! tmp "config" "user.name" "Solon Test")
        (git-cmd! tmp "config" "user.email" "solon@example.com")
        (git-cmd! tmp "add" ".")
        (git-cmd! tmp "commit" "-m" "Initial ledger commit")
        ;; Overwrite working tree file so we prove --commit reads from Git blob, not disk!
        (spit (str (fs/path tmp "src" "domain" "ledger" "core.clj"))
              "(ns domain.ledger.core)\n(defn only-in-working-tree [x] x)\n")
        (let [cfg {:version 1
                   :rules [{:id :pub-git
                            :scope :public-fn
                            :files ["src/**/*.clj"]
                            :questions {:bad? {:type :noul :ask "Bad?" :fail [:>= 0.8] :message "Flagged."}}}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :commit "HEAD"
                               :provider :mock
                               :mock-responses {"domain.ledger.core/post-entry" {:bad? {:noul 0.92}}
                                                :default {:bad? {:noul 0.05}}}})]
          (is (= :fail (:verdict res)))
          (is (= :commit (get-in res [:git-scope :mode])))
          (is (= 5 (get-in res [:policy-result :counts :evaluated])))
          (is (= "domain.ledger.core/post-entry"
                 (get-in res [:policy-result :findings 0 :target :symbol])))
          (is (= 5 (get-in res [:policy-result :findings 0 :target :location :line])))))
      (finally
        (fs/delete-tree tmp)))))

(deftest evaluate-missing-credentials-test
  (let [orig-resolve creds/resolve-api-key]
    (with-redefs [creds/resolve-api-key
                  (fn [provider cfg]
                    (orig-resolve provider (assoc cfg :getenv (constantly nil))))]
      (doseq [[provider expected-msg]
              [[:openrouter "OpenRouter API key missing: set OPENROUTER_API_KEY or pass :api-key"]
               [:typesafe "TypeSafe API key missing: set TYPESAFE_API_KEY or pass :api-key"]]]
        (testing (str "evaluate! throws :solon/missing-credentials for " provider)
          (let [err (try
                      (api/evaluate! {:provider provider
                                      :state {:text "hello"}
                                      :questions {:ok? {:type :noul :ask "Ok?"}}})
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
            (is (some? err))
            (is (= :solon/missing-credentials (:type (ex-data err))))
            (is (= expected-msg (ex-message err)))))))))

;; ---------------------------------------------------------------------------
;; Milestone 5 End-to-End Integration Tests (Deterministic, Hybrid Graph, Plugins)
;; ---------------------------------------------------------------------------

(defn sample-solon-edn-plugin
  "Sample plugin referenced by qualified symbol from solon.edn."
  [{:keys [id plugin-config]}]
  (tech.thomascothran.pavlov.bthread/scenario
   [{:wait-on #{:solon/facts-extracted} :hot true}
    (fn [{:keys [event] {:keys [id plugin-config]} :state}]
      (let [paths (mapv :path (:files event))]
        {:bid {:request #{{:type :solon/plugin-completed
                           :plugin-id id
                           :findings (if (seq paths)
                                       [{:rule-id id
                                         :target {:path (first paths) :scope :file}
                                         :severity (or (:severity plugin-config) :warn)
                                         :message (or (:message plugin-config) "Plugin audit finding")}]
                                       [])}}
               :hot true}}))]
   {:initial-state {:id id :plugin-config plugin-config}}))

(defn sample-solon-edn-policy
  "Sample custom policy router referenced by qualified symbol from solon.edn."
  [results {:keys [default-route config]}]
  (let [base (default-route results {})]
    (if (and (:promote-warn? config) (= :warn (:verdict base)))
      (assoc base :verdict :fail :exit-code 1 :routed-by :sample-solon-edn-policy)
      (assoc base :routed-by :sample-solon-edn-policy))))

(deftest end-to-end-deterministic-rules-without-api-key-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-m5-det-"})]
    (try
      (let [write-f (fn [rel content]
                      (let [p (fs/path tmp rel)]
                        (fs/create-dirs (fs/parent p))
                        (spit (str p) content)))]
        (write-f "src/app/domain/billing.clj"
                 "(ns app.domain.billing\n  (:require [app.domain.billing.internal :as internal]))\n(defn invoice [] (internal/calc))\n")
        (write-f "src/app/domain/billing/internal.clj"
                 "(ns app.domain.billing.internal)\n(defn calc [] 42)\n")
        (write-f "src/app/domain/ledger/core.clj"
                 "(ns app.domain.ledger.core\n  (:require [app.domain.billing :as billing]\n            [app.domain.billing.internal :as leak]))\n(defn post [] (+ (billing/invoice) (leak/calc) (eval 1)))\n")
        (let [cfg {:rules [{:id :domain-encapsulation
                            :files ["src/**/*.clj"]
                            :check {:type :module-encapsulation
                                    :module-pattern "src/**/domain/*"}
                            :message "domain/*/** is private to its own domain module."}
                           {:id :no-eval
                            :files ["src/**/*.clj"]
                            :check {:type :forbid-var-usages
                                    :forbid ["clojure.core/eval"]}}]}
              ;; Notice: NO :provider, NO :api-key, NO :mock-responses!
              res (api/check! {:root (str tmp)
                               :config cfg})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (let [findings (get-in res [:policy-result :findings])
                by-rule (group-by :rule-id findings)]
            (is (= 1 (count (:domain-encapsulation by-rule))))
            (is (= "src/app/domain/ledger/core.clj"
                   (get-in (first (:domain-encapsulation by-rule)) [:target :path])))
            (is (= 3 (get-in (first (:domain-encapsulation by-rule)) [:target :location :line])))
            (is (= 1 (count (:no-eval by-rule))))
            (is (= "app.domain.ledger.core/post"
                   (get-in (first (:no-eval by-rule)) [:target :symbol])))
            (is (str/includes? (:report res) "domain-encapsulation / :module-encapsulation")))))
      (finally
        (fs/delete-tree tmp)))))

(defn- closed-over
  "The locals that `:forbid-closed-over-locals` reports for `body`, in order, in
  a project with `kondo-config`, or none when nil."
  ([body] (closed-over body nil))
  ([body {:keys [path kondo-config check] :or {path "src/app/a.clj"}}]
   (let [tmp (fs/create-temp-dir {:prefix "solon-closed-over-"})
         write-f (fn [rel content]
                   (let [p (fs/path tmp rel)]
                     (fs/create-dirs (fs/parent p))
                     (spit (str p) content)))]
     (try
       (write-f path (str "(ns app.a (:require [app.bthread :as b]))\n" body))
       (when kondo-config
         (write-f ".clj-kondo/config.edn" (pr-str kondo-config)))
       (->> (api/check! {:root (str tmp)
                         :config {:rules [{:id :own-locals :files ["src/**"]
                                           :check (merge {:type :forbid-closed-over-locals
                                                          :calls ["app.bthread/scenario"]}
                                                         check)}]}})
            :policy-result :findings
            (mapv #(or (get-in % [:evidence :local])
                       (get-in % [:evidence :problem]))))
       (finally
         (fs/delete-tree tmp))))))

(deftest forbid-closed-over-locals-test
  (testing "reports a local bound outside the item"
    (doseq [[description expected body]
            [["in a literal" ["fact"]
              "(defn f [fact] (b/scenario [{:request #{{:type :saved :fact fact}}}]))"]
             ["in a function, even for a constant" ["table"]
              "(defn f [] (let [table 1] (b/scenario [{:wait-on #{:a}} (fn [_] {:bid table})])))"]
             ["in an anonymous function literal" ["n"]
              "(defn f [n] (b/scenario [#(assoc % :n n)]))"]
             ["when it is called" ["g"]
              "(defn f [g] (b/scenario [(fn [_] {:bid (g)})]))"]
             ["in an :or default" ["fact"]
              "(defn f [fact] (b/scenario [(fn [{:keys [state] :or {state fact}}] {:bid state})]))"]
             ["in the init of a binding that then shadows it" ["fact"]
              "(defn f [fact] (b/scenario [(fn [_] (let [fact fact] {:bid fact}))]))"]
             ["bound by a step around a nested scenario, once" ["event"]
              "(defn f [] (b/scenario [(fn [{:keys [event]}] (b/scenario [{:request #{event}}]))]))"]]]
      (testing description
        (is (= expected (closed-over body))))))

  (testing "reports an argument that is not a vector in the call"
    (doseq [[description body]
            [["a local" "(defn f [steps] (b/scenario steps))"]
             ["a top-level var" "(def steps []) (defn f [] (b/scenario steps {}))"]
             ["a computed vector" "(defn f [x] (b/scenario (into [] x)))"]
             ["one that a macro moves into place" "(defn f [x] (-> x (b/scenario {:until [1]})))"]
             ["one that a macro passes to the bare name" "(defn f [x] (-> x b/scenario))"]]]
      (testing description
        (is (= [:not-a-vector-literal] (closed-over body))))))

  (testing "reports a mention that is not a direct call, once"
    (doseq [body ["(defn f [args] (apply b/scenario args))"
                  "(defn f [steps] (partial b/scenario steps))"
                  "(defn f [xs] (map b/scenario xs))"
                  "(defn f [steps] (let [s b/scenario] (s steps)))"
                  "(defn f [args] (apply #'b/scenario args))"
                  "(def s b/scenario)"]]
      (testing body
        (is (= [:not-called-directly] (closed-over body))))))

  (testing "a :refer is not a mention, but a use of what it refers is"
    (let [refer-ns "(ns app.c\n  (:require [app.bthread\n             :refer [scenario]]))\n"]
      (is (= [] (closed-over (str refer-ns "(defn f [] (scenario [{:wait-on 1}]))"))))
      (is (= [:not-called-directly]
             (closed-over (str refer-ns "(defn f [args] (apply scenario args))"))))
      (is (= [] (closed-over "(require '[app.bthread :refer [scenario]])")))))

  (testing "accepts"
    (doseq [[description body]
            [["the item's own locals, under the same name"
              "(defn f [fact] (b/scenario [(fn [{{:keys [fact]} :state}] {:bid fact})] {:initial-state {:fact fact}}))"]
             ["let, for, and nested functions"
              "(defn f [x y] (b/scenario [(fn [{x :state}] (let [y x] (for [z y] ((fn [y] [x y]) z))))]))"]
             ["top-level vars" "(def busy 1) (defn f [] (b/scenario [{:block busy}]))"]
             ["a top-level function's name" "(defn step [_]) (defn f [] (b/scenario [step]))"]
             ["a call without the argument" "(defn f [] (b/scenario))"]
             ["other arguments" "(defn f [stop] (b/scenario [{:wait-on 1}] {:until #{stop} :v [stop]}))"]
             ["other calls" "(defn f [x] (b/other [x]))"]]]
      (testing description
        (is (= [] (closed-over body))))))

  (testing ":arg selects the argument"
    (is (= ["b"] (closed-over "(defn f [a b] (b/scenario [a] [b]))" {:check {:arg 1}}))))

  (testing ".cljc uses are reported once, in reader conditionals too"
    (is (= ["a" "b" "c"]
           (closed-over "(defn f [a b c] (b/scenario [{:x a} #?(:clj {:x b}) #?@(:cljs [{:x c}])]))"
                        {:path "src/app/a.cljc"}))))

  (testing "a vector in each branch of a reader conditional is checked"
    (is (= ["a"]
           (closed-over "(defn f [a] (b/scenario #?(:clj [{:x a}] :cljs [{:x 1}])))"
                        {:path "src/app/a.cljc"}))))

  (testing "a finding names the enclosing var and where the local is used and bound"
    (let [facts-check (fn [res] (first (get-in res [:policy-result :findings])))
          tmp (fs/create-temp-dir {:prefix "solon-closed-over-"})]
      (try
        (spit (str (fs/path tmp "a.clj"))
              "(ns a (:require [app.bthread :as b]))\n(defn f [fact]\n  (b/scenario [fact]))\n")
        (let [{:keys [target evidence]}
              (facts-check
               (api/check! {:root (str tmp)
                            :config {:rules [{:id :own-locals :files ["a.clj"]
                                              :check {:type :forbid-closed-over-locals
                                                      :calls ["app.bthread/scenario"]}}]}}))]
          (is (= "a/f" (:symbol target)))
          (is (= [3 16] ((juxt :line :col) (:location target))))
          (is (= [2 10] ((juxt :line :col) (:bound-at evidence)))))
        (finally
          (fs/delete-tree tmp)))))

  (testing "does not depend on the project's linter settings"
    (is (= ["fact"]
           (closed-over "(defn f [fact] (b/scenario [{:x fact}]))"
                        {:kondo-config {:linters ^:replace {}}})))))

(deftest forbid-closed-over-locals-mixed-languages-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-closed-over-mixed-"})
        java-calls (atom 0)
        locals-rule {:id :own-locals :files ["src/**"]
                     :check {:type :forbid-closed-over-locals
                             :calls ["app.bthread/scenario"]}}
        check (fn [rules]
                (reset! java-calls 0)
                (api/check! {:root (str tmp)
                             :config {:rules rules}
                             :extractors {:java (fn [_]
                                                  (swap! java-calls inc)
                                                  {:namespaces [] :requires [] :definitions []
                                                   :var-usages [] :errors []})}}))
        locals (fn [res]
                 (->> res :policy-result :findings
                      (filter #(= :own-locals (:rule-id %)))
                      (mapv #(or (get-in % [:evidence :local])
                                 (get-in % [:evidence :problem])))))]
    (try
      (fs/create-dirs (fs/path tmp "src"))
      (spit (str (fs/path tmp "src/a.clj"))
            "(ns a (:require [app.bthread :as b]))\\n(defn f [fact] (b/scenario [fact]))\\n(defn g [xs] (apply b/scenario xs))\\n")
      (spit (str (fs/path tmp "src/App.java")) "public class App {}\\n")

      (testing "files in other languages are skipped without running their extractor"
        (let [res (check [locals-rule])]
          (is (= #{"fact" :not-called-directly} (set (locals res))))
          (is (zero? @java-calls))
          (is (not (str/includes? (pr-str res) "App.java")))))

      (testing "findings survive merging with another language's facts"
        (let [res (check [locals-rule
                          {:id :no-eval :files ["src/**"]
                           :check {:type :forbid-var-usages :forbid ["clojure.core/eval"]}}])]
          (is (= 1 @java-calls))
          (is (= #{"fact" :not-called-directly} (set (locals res))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest end-to-end-hybrid-transitive-graph-rules-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-m5-graph-"})]
    (try
      (let [write-f (fn [rel content]
                      (let [p (fs/path tmp rel)]
                        (fs/create-dirs (fs/parent p))
                        (spit (str p) content)))]
        (write-f "src/app/domain/orders.clj"
                 "(ns app.domain.orders\n  (:require [app.service.billing :as billing]))\n\n(defn place-order [x]\n  (billing/charge x))\n\n(defn pure-total [xs]\n  (reduce + 0 xs))\n")
        (write-f "src/app/service/billing.clj"
                 "(ns app.service.billing\n  (:require [app.infra.db :as db]))\n\n(defn charge [x]\n  (db/insert! x))\n")
        (write-f "src/app/infra/db.clj"
                 "(ns app.infra.db)\n\n(defn insert! [x]\n  [:sql/insert x])\n")

        (testing "Require-graph rule classifies leaves once and propagates shortest trace to domain root"
          (let [cfg {:rules [{:id :domain-no-db
                              :files ["src/**/domain/**/*.clj"]
                              :graph {:edges :require}
                              :questions {:does-db {:type :noul
                                                    :ask "Does this file perform direct DB/I/O?"
                                                    :fail [:>= 0.80]}}
                              :message "Domain namespaces may not transitively reach DB/I/O."}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses {"src/app/infra/db.clj" {:does-db {:noul 0.96}}
                                                  :default {:does-db {:noul 0.04}}}})]
            (is (= :fail (:verdict res)))
            (let [findings (get-in res [:policy-result :findings])]
              ;; Only domain/orders.clj is flagged (NOT infra/db.clj directly!)
              (is (= 1 (count findings)))
              (is (= "src/app/domain/orders.clj" (get-in (first findings) [:target :path])))
              (is (= ["app.domain.orders" "app.service.billing" "app.infra.db"]
                     (:trace (first findings))))
              (is (str/includes? (:report res) "Trace: app.domain.orders -> app.service.billing -> app.infra.db")))))

        (testing "Call-graph rule flags tainted function and spares pure sibling function"
          (let [cfg {:rules [{:id :pure-domain-fns
                              :files ["src/**/domain/**/*.clj"]
                              :scope :public-fn
                              :graph {:edges :call}
                              :questions {:does-db {:type :noul
                                                    :ask "Does this fn perform direct DB/I/O?"
                                                    :fail [:>= 0.80]}}}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses {"app.infra.db/insert!" {:does-db {:noul 0.95}}
                                                  :default {:does-db {:noul 0.03}}}})]
            (is (= :fail (:verdict res)))
            (let [findings (get-in res [:policy-result :findings])]
              (is (= 1 (count findings)))
              (is (= "app.domain.orders/place-order" (get-in (first findings) [:target :symbol])))
              (is (= ["app.domain.orders/place-order"
                      "app.service.billing/charge"
                      "app.infra.db/insert!"]
                     (:trace (first findings))))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest end-to-end-solon-edn-plugins-and-policy-symbols-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-m5-plugins-"})]
    (try
      (let [src-file (fs/path tmp "src/app/a.clj")
            cfg-file (fs/path tmp "solon.edn")]
        (fs/create-dirs (fs/parent src-file))
        (spit (str src-file) "(ns app.a)\n(defn ok [] 1)\n")
        (spit (str cfg-file)
              (pr-str {:plugins [{:id :custom-audit
                                  :bthread 'tech.thomascothran.solon.api-test/sample-solon-edn-plugin
                                  :await true
                                  :config {:severity :warn :message "Custom plugin warning"}}]
                       :policy {:router 'tech.thomascothran.solon.api-test/sample-solon-edn-policy
                                :config {:promote-warn? true}}
                       :rules []}))
        (let [res (api/check! {:root (str tmp) :config (str cfg-file)})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= :sample-solon-edn-policy (get-in res [:policy-result :routed-by])))
          (is (= 1 (count (get-in res [:policy-result :findings]))))
          (is (= :custom-audit (get-in res [:policy-result :findings 0 :rule-id]))))

        (testing "Unresolvable plugin symbol fails closed with :solon/plugin-error"
          (let [bad-cfg (fs/path tmp "bad-plugin.edn")]
            (spit (str bad-cfg)
                  (pr-str {:plugins [{:id :missing
                                      :bthread 'no.such.namespace.here/make-plugin}]
                           :rules []}))
            (let [ex (try
                       (api/check! {:root (str tmp) :config (str bad-cfg)})
                       nil
                       (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex))
              (is (= :solon/plugin-error (:type (ex-data ex))))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest end-to-end-semantic-rule-calls-filter-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-calls-filter-"})]
    (try
      (let [write-f (fn [rel content]
                      (let [p (fs/path tmp rel)]
                        (fs/create-dirs (fs/parent p))
                        (spit (str p) content)))]
        (write-f "src/a/b/aliased.clj"
                 (str "(ns a.b.aliased\n"
                      "  \"Aliased callers.\"\n"
                      "  (:require [foo.bar :as fb]))\n\n"
                      "(defn direct-caller\n"
                      "  \"Calls baz directly.\"\n"
                      "  [x]\n"
                      "  (fb/baz x))\n\n"
                      "(defn higher-order-caller\n"
                      "  [xs]\n"
                      "  (map fb/baz xs))\n\n"
                      "(def fn-val-caller\n"
                      "  (fn [x] (fb/baz x)))\n\n"
                      "(defn- private-caller\n"
                      "  [x]\n"
                      "  (fb/baz x))\n\n"
                      "(defn pure-sibling\n"
                      "  [x]\n"
                      "  (inc x))\n"))
        (write-f "src/a/b/referred.clj"
                 (str "(ns a.b.referred\n"
                      "  (:require [foo.bar :refer [baz]]))\n\n"
                      "(defn refer-caller [x] (baz x))\n"
                      "(defn unrelated [x] x)\n"))
        (write-f "src/other/outside.clj"
                 (str "(ns other.outside\n"
                      "  (:require [foo.bar :as fb]))\n\n"
                      "(defn outside-caller [x] (fb/baz x))\n"))

        (testing "default scope (:fn) evaluates only functions in src/a/b/** calling foo.bar/baz"
          (let [seen (atom [])
                cfg {:rules [{:id :check-baz-callers
                              :files ["src/a/b/**"]
                              :calls ["foo.bar/baz"]
                              :questions {:ok {:type :noul
                                               :ask "Does this function handle baz errors?"
                                               :fail [:< 0.50]}}}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses
                                 (fn [{:keys [target]}]
                                   (swap! seen conj (:symbol target))
                                   {:ok {:noul (if (= "a.b.referred/refer-caller" (:symbol target))
                                                 0.20
                                                 0.95)}})})]
            (is (= :fail (:verdict res)))
            (is (= ["a.b.aliased/direct-caller"
                    "a.b.aliased/fn-val-caller"
                    "a.b.aliased/higher-order-caller"
                    "a.b.aliased/private-caller"
                    "a.b.referred/refer-caller"]
                   (sort @seen)))
            (is (= ["a.b.referred/refer-caller"]
                   (mapv #(get-in % [:target :symbol])
                         (get-in res [:policy-result :findings]))))))

        (testing ":scope :public-fn excludes private callers"
          (let [seen (atom [])
                cfg {:rules [{:id :check-public-baz-callers
                              :files ["src/a/b/aliased.clj"]
                              :scope :public-fn
                              :calls ["foo.bar/baz"]
                              :questions {:ok {:type :noul
                                               :ask "Safe?"
                                               :fail [:< 0.50]}}}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses
                                 (fn [{:keys [target]}]
                                   (swap! seen conj (:symbol target))
                                   {:ok {:noul 0.95}})})]
            (is (= :pass (:verdict res)))
            (is (= ["a.b.aliased/direct-caller"
                    "a.b.aliased/fn-val-caller"
                    "a.b.aliased/higher-order-caller"]
                   (sort @seen)))))

        (testing ":scope :docstring evaluates docstrings only for public callers (not ns)"
          (let [seen (atom [])
                cfg {:rules [{:id :doc-baz-callers
                              :files ["src/a/b/aliased.clj"]
                              :scope :docstring
                              :calls ["foo.bar/baz"]
                              :questions {:docs {:type :noul
                                                 :ask "Mentions baz side effects?"
                                                 :fail [:< 0.50]}}}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses
                                 (fn [{:keys [target input]}]
                                   (swap! seen conj [(:symbol target) (get-in input [:state :target :content])])
                                   {:docs {:noul 0.90}})})]
            (is (= :pass (:verdict res)))
            (is (= [["a.b.aliased/direct-caller" "Calls baz directly."]
                    ["a.b.aliased/fn-val-caller" ""]
                    ["a.b.aliased/higher-order-caller" ""]]
                   (sort-by first @seen)))))

        (testing "parse errors in matched files still fail closed"
          (write-f "src/a/b/broken.clj" "(ns a.b.broken)\n(defn bad [x\n")
          (let [cfg {:rules [{:id :check-baz-callers
                              :files ["src/a/b/**"]
                              :calls ["foo.bar/baz"]
                              :questions {:ok {:type :noul :ask "Safe?" :fail [:< 0.50]}}}]}
                res (api/check! {:root (str tmp)
                                 :config cfg
                                 :provider :mock
                                 :mock-responses {:default {:ok {:noul 0.95}}}})]
            (is (= :fail (:verdict res)))
            (is (= 1 (:exit-code res)))
            (is (= 1 (get-in res [:policy-result :counts :errors])))
            (is (some #(= :solon/parse-error (:type %))
                      (get-in res [:policy-result :errors]))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest check-forbid-patterns-and-names-e2e-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-forbid-patterns-e2e-"})
        write-f (fn [rel content]
                  (let [p (fs/path tmp rel)]
                    (fs/create-dirs (fs/parent p))
                    (spit (str p) content)))]
    (try
      (write-f "docs/domains.md"
               (str "# Loyalty Domain\n\n"
                    "- Members enrol in a programme.\n"
                    "- Open Loyalty compat keeps programme.\n"))
      (write-f "src/app/io.clj"
               (str "(ns app.io\n"
                    "  \"IO handlers.\n"
                    "  TODO: finish docs\")\n\n"
                    "(defn helper [x]\n"
                    "  ;; TODO: fine in body for docstring rule\n"
                    "  (throw (ex-info \"helper\" {:x x})))\n\n"
                    "(defn slack-handler [event]\n"
                    "  (when-not event\n"
                    "    (throw (ex-info \"missing\" {}))))\n\n"
                    "(defn make-bthreads [cfg]\n"
                    "  {:cfg cfg})\n"))

      (testing "Pure :file :forbid-patterns requires zero API key and never invokes clj-kondo"
        (let [cfg {:rules [{:id :american-spelling
                            :files ["docs/**/*.md"]
                            :check {:type :forbid-patterns
                                    :forbid ["(?i)\\benrol\\b" "(?i)\\bprogramme\\b"]
                                    :allow ["Open Loyalty"]}
                            :message "Use American spelling (enroll, program)."}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :kondo-runner (fn [_]
                                               (throw (ex-info "clj-kondo should not run!" {})))})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= 2 (get-in res [:policy-result :counts :fail])))
          (is (= [{:line 3 :col 11 :match "enrol"}
                  {:line 3 :col 22 :match "programme"}]
                 (mapv (fn [f]
                         {:line (get-in f [:target :location :line])
                          :col (get-in f [:target :location :col])
                          :match (get-in f [:evidence :match])})
                       (get-in res [:policy-result :findings]))))))

      (testing "Scoped :forbid-patterns with :names and :docstring works end-to-end via real clj-kondo with zero API key"
        (let [cfg {:rules [{:id :no-throw-in-handlers
                            :files ["src/**/*.clj"]
                            :names ["**/*-handler*"]
                            :check {:type :forbid-patterns
                                    :forbid ["\\(throw\\b"]}
                            :message "Handlers must not throw."}
                           {:id :no-docstring-todos
                            :files ["src/**/*.clj"]
                            :scope :docstring
                            :check {:type :forbid-patterns
                                    :forbid ["(?i)\\bTODO\\b"]}
                            :message "No TODOs in docstrings."}]}
              res (api/check! {:root (str tmp)
                               :config cfg})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= 2 (get-in res [:policy-result :counts :fail])))
          (let [by-rule (into {} (map (juxt :rule-id identity))
                              (get-in res [:policy-result :findings]))]
            (is (= "app.io/slack-handler"
                   (get-in by-rule [:no-throw-in-handlers :target :symbol])))
            (is (= {:line 11 :col 5 :end-line 11 :end-col 11}
                   (get-in by-rule [:no-throw-in-handlers :target :location])))
            (is (= "app.io"
                   (get-in by-rule [:no-docstring-todos :target :symbol])))
            (is (= 3 (get-in by-rule [:no-docstring-todos :target :location :line]))))
          (is (str/includes? (:report res) "src/app/io.clj:11:5 (app.io/slack-handler)"))
          (is (str/includes? (:report res) ":no-throw-in-handlers / :forbid-patterns"))))

      (testing "Semantic rule with :names evaluates only matching functions"
        (let [seen (atom [])
              cfg {:rules [{:id :clean-make-bthreads
                            :files ["src/**/*.clj"]
                            :names ["**/make-bthreads"]
                            :questions {:clean {:type :noul
                                                :ask "Does make-bthreads avoid rewriting commands?"
                                                :fail [:< 0.50]}}}]}
              res (api/check! {:root (str tmp)
                               :config cfg
                               :provider :mock
                               :mock-responses
                               (fn [{:keys [target]}]
                                 (swap! seen conj (:symbol target))
                                 {:clean {:noul 0.95}})})]
          (is (= :pass (:verdict res)))
          (is (= ["app.io/make-bthreads"] @seen))))
      (finally
        (fs/delete-tree tmp)))))

(deftest json-config-discovery-and-execution-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-json-api-"})]
    (try
      (fs/create-dirs (fs/path tmp "src" "app"))
      (spit (str (fs/path tmp "src" "app" "sample.clj"))
            "(ns app.sample)\n(defn f [] \"TODO fix me\")\n")
      (spit (str (fs/path tmp "solon.json"))
            (json/write-str
             {"$schema" "./solon.schema.json"
              "cache" {"enabled" false}
              "rules" [{"id" "no-todo"
                        "files" ["src/**/*.clj"]
                        "check" {"type" "forbid-patterns"
                                 "forbid" ["TODO"]}
                        "message" "Remove TODOs."}]}))

      (testing "load-config and check! auto-discover solon.json"
        (let [cfg (api/load-config {:root (str tmp)})]
          (is (= [:no-todo] (mapv :id (:rules cfg))))
          (is (false? (get-in cfg [:cache :enabled]))))
        (let [res (api/check! {:root (str tmp)})]
          (is (= :fail (:verdict res)))
          (is (= 1 (:exit-code res)))
          (is (= 1 (get-in res [:policy-result :counts :fail])))))

      (testing "Default discovery fails closed when both solon.json and solon.edn exist"
        (spit (str (fs/path tmp "solon.edn"))
              "{:rules [{:id :edn-rule :files [\"src/**/*.clj\"] :check {:type :forbid-patterns :forbid [\"FIXME\"]}}]}")
        (let [ex (try (api/load-config {:root (str tmp)}) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :solon/invalid-config (:type (ex-data ex))))
          (is (= :ambiguous-config (:reason (ex-data ex)))))

        (testing "Explicit :config path resolves ambiguity for both .json and .edn"
          (let [from-json (api/load-config {:root (str tmp) :config (str (fs/path tmp "solon.json"))})
                from-edn  (api/load-config {:root (str tmp) :config (str (fs/path tmp "solon.edn"))})]
            (is (= [:no-todo] (mapv :id (:rules from-json))))
            (is (= [:edn-rule] (mapv :id (:rules from-edn)))))))

      (testing "Unsupported explicit config extension fails closed"
        (let [yaml-path (str (fs/path tmp "solon.yaml"))]
          (spit yaml-path "rules: []\n")
          (let [ex (try (api/load-config yaml-path) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :solon/invalid-config (:type (ex-data ex)))))))

      (testing "config-json-schema returns Draft 2020-12 JSON Schema map"
        (is (= "https://json-schema.org/draft/2020-12/schema"
               (:$schema (api/config-json-schema)))))
      (finally
        (fs/delete-tree tmp)))))


(deftest invalid-config-argument-types-fail-closed-test
  (testing "A :config that is not a map, path string, or nil never falls back to discovery"
    (doseq [bad [:solon.edn 42 false ["solon.edn"] (fs/path example-root "solon.edn")]
            [label f] {"check!"          #(api/check! {:root example-root :config bad :dry-run? true})
                       "load-config opt" #(api/load-config {:root example-root :config bad})
                       "load-config arg" #(api/load-config bad)}]
      (let [ex (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :solon/invalid-config (:type (ex-data ex))) (str label " " (pr-str bad))))))
  (testing "nil still discovers the config under :root"
    (is (seq (:rules (api/load-config {:root example-root :config nil}))))))

(deftest named-files-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-named-files-"})
        write-f (fn [rel content]
                  (fs/create-dirs (fs/parent (fs/path tmp rel)))
                  (spit (str (fs/path tmp rel)) content))
        no-todo {:rules [{:id :no-todo
                          :files ["src/**/*.clj"]
                          :check {:type :forbid-patterns :forbid ["TODO"]}}]}
        flagged (fn [opts]
                  (->> (api/check! (merge {:root (str tmp)} opts))
                       :policy-result
                       :findings
                       (map #(get-in % [:target :path]))
                       set))]
    (try
      (write-f "src/orders.clj" "(ns orders (:require [db]))\n;; TODO\n(defn place [x] (db/insert! x))\n")
      (write-f "src/db.clj" "(ns db)\n;; TODO\n(defn insert! [x] x)\n")
      (write-f "src/other.clj" "(ns other)\n;; TODO\n(defn f [x] x)\n")
      (write-f "notes.md" "TODO")

      (testing "only the named files are checked"
        (is (= #{"src/orders.clj" "src/db.clj" "src/other.clj"} (flagged {:config no-todo})))
        (is (= #{"src/db.clj"} (flagged {:config no-todo :files ["src/db.clj"]})))
        (is (= #{"src/db.clj" "src/other.clj"}
               (flagged {:config no-todo
                         :files ["src/db.clj" (str (fs/path tmp "src/other.clj"))]}))))

      (testing "a file no rule covers passes"
        (is (= :pass (:verdict (api/check! {:root (str tmp)
                                            :config no-todo
                                            :files ["notes.md"]})))))

      (testing "a graph rule reports callers of the named file, and nothing unrelated"
        (is (= #{"src/orders.clj"}
               (flagged {:config {:rules [{:id :no-db
                                           :files ["src/orders.clj" "src/other.clj"]
                                           :graph {:edges :require}
                                           :questions {:db {:type :noul
                                                            :ask "Is this DB code?"
                                                            :fail [:>= 0.8]}}}]}
                         :files ["src/db.clj"]
                         :provider :mock
                         :mock-responses {"src/db.clj" {:db {:noul 0.95}}
                                          :default {:db {:noul 0.02}}}}))))

      (testing "invalid combinations are config errors"
        (doseq [opts [{:files []}
                      {:files ["src/db.clj"] :staged? true}
                      {:files ["src/db.clj"] :base "main" :working? true}
                      {:files ["src/db.clj"] :extract-fn (constantly {:files []})}]]
          (is (= :solon/invalid-config
                 (try (api/check! (merge {:root (str tmp) :config no-todo} opts))
                      nil
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
              (pr-str (keys opts)))))
      (finally
        (fs/delete-tree tmp)))))
