(ns tech.thomascothran.solon.core.decisions-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.pavlov.ai.provider :as ai-provider]
            [tech.thomascothran.solon.core.decisions :as decisions]))

(def sample-rule
  {:id :sample
   :files ["src/**/*.clj"]
   :scope :file
   :questions
   {:impl {:type :noul
           :ask "Uses implementation language?"
           :fail [:>= 0.80]}
    :clarity {:type :score
              :ask "How clear is the domain language?"
              :levels ["Opaque" "Weak" "Mixed" "Clear" "Pure"]
              :warn [:< 3.5]}
    :owner {:type :choice
            :ask "Which domain owns this?"
            :options {:ledger "Accounting" :billing "Invoices"}
            :fail {:not :ledger :p [:>= 0.80]}}}})

(deftest build-input-and-budget-check-test
  (testing "maps Solon :ask/:options/:levels to pavlov-ai Decisions :instructions/:criteria"
    (let [input (decisions/build-input
                 {:rule sample-rule
                  :target {:path "src/a.clj" :scope :file}
                  :state "(ns a)"})
          qs (:questions input)]
      (is (= {:target {:path "src/a.clj"
                       :scope :file
                       :content "(ns a)"}}
             (:state input)))
      (let [input-with-ctx (decisions/build-input
                            {:rule sample-rule
                             :target {:path "src/a.clj" :scope :file}
                             :state "(ns a)"
                             :context {:domains "# Domains"
                                       :all-domains {"docs/domains/billing.md" "# Billing"
                                                     "docs/domains/stocking.md" "# Stocking"}}})]
        (is (= {:target {:path "src/a.clj"
                         :scope :file
                         :content "(ns a)"}
                :context {:domains "# Domains"
                          :all-domains {"docs/domains/billing.md" "# Billing"
                                        "docs/domains/stocking.md" "# Stocking"}}}
               (:state input-with-ctx))))
      (is (= {:type :noul :instructions "Uses implementation language?"}
             (:impl qs)))
      (is (= {:type :score
              :instructions "How clear is the domain language?"
              :criteria ["Opaque" "Weak" "Mixed" "Clear" "Pure"]}
             (:clarity qs)))
      (is (= {:type :choice
              :instructions "Which domain owns this?"
              :criteria {:ledger "Accounting" :billing "Invoices"}}
             (:owner qs)))))

  (testing "pre-flight check-budget fails closed without truncating when exceeding max-bytes"
    (let [res (decisions/check-budget {:rule sample-rule
                                       :target {:path "src/huge.clj" :scope :file}
                                       :state (apply str (repeat 200 "x"))}
                                      {:max-bytes 50})]
      (is (false? (:ok? res)))
      (is (= :solon/context-budget-exceeded (get-in res [:error :type])))))

  (testing "pre-flight check-budget fails closed when exceeding max-chars (including :context)"
    (let [res (decisions/check-budget {:rule sample-rule
                                       :target {:path "src/huge.clj" :scope :file}
                                       :state "0123456789"}
                                      {:max-chars 5})
          small-ok (decisions/check-budget {:rule sample-rule
                                            :target {:path "src/a.clj" :scope :file}
                                            :state "(ns a)"}
                                           {:max-chars 200})
          ctx-too-big (decisions/check-budget {:rule sample-rule
                                               :target {:path "src/a.clj" :scope :file}
                                               :state "(ns a)"
                                               :context {:domains (apply str (repeat 300 "d"))}}
                                              {:max-chars 200})]
      (is (false? (:ok? res)))
      (is (= :solon/context-budget-exceeded (get-in res [:error :type])))
      (is (true? (:ok? small-ok)))
      (is (false? (:ok? ctx-too-big)))
      (is (= :solon/context-budget-exceeded (get-in ctx-too-big [:error :type])))))

  (testing "build-answer-schema produces value-equal schemas across calls (model-checker safe)"
    (is (= (decisions/build-answer-schema sample-rule)
           (decisions/build-answer-schema sample-rule)))))

(deftest pavlov-ai-openrouter-and-typesafe-integration-test
  (let [wire-answers {:impl {:type "noul" :noul 0.85}
                      :clarity {:type "score"
                                :score 2.5
                                :confidence 0.8
                                :legend {:0 "Opaque" :4 "Pure"}
                                :probabilities {:0 0.0 :1 0.1 :2 0.4 :3 0.4 :4 0.1}}
                      :owner {:type "choice"
                              :choice "billing"
                              :confidence 0.88
                              :probabilities {:ledger 0.12 :billing 0.88}}}
        input (decisions/build-input {:rule sample-rule
                                      :target {:path "src/a.clj" :scope :file}
                                      :state "(ns a)"})
        schema (decisions/build-answer-schema sample-rule)]

    (testing "OpenRouter Decisions via pavlov-ai validates and normalizes 0-based score (2.5 -> 3.5)"
      (let [captured (atom nil)
            fake-post (fn [url opts]
                        (reset! captured {:url url :opts opts})
                        {:status 200
                         :body (json/write-str {:answers wire-answers})})
            raw (ai/call! {:provider :openrouter-decisions
                           :provider-options {:model "typesafe/jev-1.14"
                                              :api-key "sk-secret-do-not-echo"
                                              :post! fake-post}
                           :input input
                           :schema schema})
            answers (decisions/normalize-answers sample-rule raw)]
        (is (not (ai-provider/anomaly? raw)))
        (is (= "https://openrouter.ai/api/alpha/decisions" (:url @captured)))
        (let [sent-body (json/read-str (get-in @captured [:opts :body]))]
          (is (= {:path "src/a.clj" :scope "file" :content "(ns a)"}
                 (get-in sent-body [:state :target]))))
        (is (= 0.85 (get-in answers [:impl :noul])))
        (is (= 3.5 (get-in answers [:clarity :score])) "0-based 2.5 maps to 1-based 3.5")
        (is (= 2.5 (get-in answers [:clarity :raw-score])))
        (is (= :billing (get-in answers [:owner :choice])))
        (is (= 0.88 (get-in answers [:owner :probabilities :billing])))))

    (testing "TypeSafe Decisions via pavlov-ai validates and normalizes identically"
      (let [captured (atom nil)
            fake-post (fn [url opts]
                        (reset! captured {:url url :opts opts})
                        {:status 200
                         :body (json/write-str {:answers wire-answers})})
            raw (ai/call! {:provider :typesafe-decisions
                           :provider-options {:model "jev-1.14"
                                              :api-key "ts-secret"
                                              :post! fake-post}
                           :input input
                           :schema schema})
            answers (decisions/normalize-answers sample-rule raw)]
        (is (not (ai-provider/anomaly? raw)))
        (is (= "https://api.typesafe.ai/v1/systemone" (:url @captured)))
        (is (= 3.5 (get-in answers [:clarity :score])))))

    (testing "HTTP 413 anomaly maps to :solon/context-budget-exceeded and never echoes API key"
      (let [secret "sk-super-secret-token-999"
            anomaly (ai/call! {:provider :openrouter-decisions
                               :provider-options {:model "typesafe/jev-1.14"
                                                  :api-key secret
                                                  :post! (fn [_ _] {:status 413 :body "payload too large"})}
                               :input input
                               :schema schema})
            err (decisions/anomaly->error :sample {:path "src/a.clj"} anomaly)]
        (is (ai-provider/anomaly? anomaly))
        (is (= :solon/context-budget-exceeded (:type err)))
        (is (not (str/includes? (:message err) secret)))))

    (testing "OpenRouter's oversized-request rejection maps to :solon/context-budget-exceeded with advice"
      (let [call (fn [message]
                   (decisions/anomaly->error
                     :sample {:path "src/a.clj"}
                     (ai/call! {:provider :openrouter-decisions
                                :provider-options {:model "typesafe/jev-1.14"
                                                   :post! (fn [_ _]
                                                            {:status 400
                                                             :body (json/write-str {:error {:message message :code 400}})})}
                                :input input
                                :schema schema})))
            too-big (call "HTTP 400: {\"detail\":{\"error_type\":\"max_tokens_exceeded\"}}")
            other (call "Unknown model: nope")]
        (is (= :solon/context-budget-exceeded (:type too-big)))
        (is (str/includes? (:message too-big) "narrower scope"))
        (is (str/includes? (:message too-big) "max_tokens_exceeded"))
        (is (= :solon/provider-error (:type other)))
        (is (= "Unknown model: nope" (:message other)))))

    (testing "out-of-range probability fails Malli schema validation and maps to :solon/invalid-response"
      (let [single-rule (update sample-rule :questions select-keys [:impl])
            anomaly (ai/call! {:provider :openrouter-decisions
                               :provider-options {:model "typesafe/jev-1.14"
                                                  :post! (fn [_ _]
                                                           {:status 200
                                                            :body (json/write-str
                                                                    {:answers {:impl {:type "noul" :noul 1.5}}})})}
                               :input (decisions/build-input {:rule single-rule
                                                              :target {:path "src/a.clj" :scope :file}
                                                              :state "(ns a)"})
                               :schema (decisions/build-answer-schema single-rule)})
            err (decisions/anomaly->error :sample {:path "src/a.clj"} anomaly)]
        (is (ai-provider/anomaly? anomaly))
        (is (= :schema-violation (:kind anomaly)))
        (is (= :solon/invalid-response (:type err)))))))

(deftest ad-hoc-decisions-and-criteria-schema-test
  (testing "build-input, check-budget, and build-answer-schema support ad-hoc :state and :instructions/:criteria"
    (let [qs {:sneaky? {:type :noul
                        :instructions "Alters runtime behavior?"}
              :pr-type {:type :choice
                        :instructions "Classify PR."
                        :criteria [:refactor :behavior-change]}
              :clarity {:type :score
                        :instructions "How clear?"
                        :criteria ["Poor" "Good" "Great"]}}
          req {:state {:diff "+ (inc x)" :files ["a.clj"]}
               :questions qs}
          input (decisions/build-input req)
          budget (decisions/check-budget req {:max-bytes 10000})
          schema (decisions/build-answer-schema {:questions qs})
          raw-data (ai/call! {:provider :openrouter-decisions
                              :provider-options
                              {:model "typesafe/jev-1.14"
                               :post! (fn [_ _]
                                        {:status 200
                                         :body (json/write-str
                                                 {:answers
                                                  {:sneaky? {:type "noul" :noul 0.12}
                                                   :pr-type {:type "choice"
                                                             :choice "refactor"
                                                             :confidence 0.94
                                                             :probabilities {:refactor 0.94
                                                                             :behavior-change 0.06}}
                                                   :clarity {:type "score"
                                                             :score 1.5
                                                             :confidence 0.85
                                                             :legend {:0 "Poor" :1 "Good" :2 "Great"}
                                                             :probabilities {:0 0.1 :1 0.4 :2 0.5}}}})})}
                              :input input
                              :schema schema})
          norm (decisions/normalize-answers {:questions qs} raw-data)]
      (is (= {:diff "+ (inc x)" :files ["a.clj"]} (:state input)))
      (is (true? (:ok? budget)))
      (is (= 0.12 (get-in norm [:sneaky? :noul])))
      (is (= :refactor (get-in norm [:pr-type :choice])))
      (is (= 2.5 (get-in norm [:clarity :score])))
      (is (= 1.5 (get-in norm [:clarity :raw-score]))))))

(deftest format-state-symbol-targets-test
  (testing "format-state includes symbol metadata and omits volatile :location"
    (let [st (decisions/format-state
              {:target {:path "src/app/ledger.clj"
                        :scope :public-fn
                        :symbol "app.ledger/post-entry"
                        :kind :defn
                        :arglists ["[ledger entry]"]
                        :location {:line 6 :col 1 :end-line 14 :end-col 20}}
               :state "(defn post-entry [ledger entry] entry)"})]
      (is (= {:target {:path "src/app/ledger.clj"
                       :scope :public-fn
                       :symbol "app.ledger/post-entry"
                       :kind :defn
                       :arglists ["[ledger entry]"]
                       :content "(defn post-entry [ledger entry] entry)"}}
             st))
      (is (not (contains? (:target st) :location)))))

  (testing "format-state preserves :missing-docstring? on :docstring targets"
    (let [st (decisions/format-state
              {:target {:path "src/app/ledger.clj"
                        :scope :docstring
                        :symbol "app.ledger/undocumented"
                        :kind :defn
                        :missing-docstring? true
                        :location {:line 8 :col 1}}
               :state ""})]
      (is (true? (get-in st [:target :missing-docstring?])))
      (is (= "" (get-in st [:target :content])))
      (is (not (contains? (:target st) :location))))))
