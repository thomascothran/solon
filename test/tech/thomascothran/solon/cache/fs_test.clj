(ns tech.thomascothran.solon.cache.fs-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.cache.fs :as cache-fs]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.provider.mock :as mock]))

(defn- make-rule
  [& {:keys [ask warn fail message]
      :or {ask "Uses implementation language?"
           warn [:>= 0.50]
           fail [:>= 0.80]
           message "Keep rules in domain language."}}]
  (-> (config/resolve-config
        {:rules [{:id :pure-rules
                  :files ["src/**/*.clj"]
                  :questions {:impl {:type :noul
                                     :ask ask
                                     :warn warn
                                     :fail fail
                                     :message message}}}]})
      :rules
      first))

(defn- only-key
  "The cache key of a single-question rule's question."
  [req]
  (let [ks (vals (cache-fs/question-keys req))]
    (assert (= 1 (count ks)))
    (first ks)))

(deftest cache-key-invalidation-semantics-test
  (let [base-rule (make-rule)
        base-req {:rule base-rule
                  :target {:path "src/a.clj" :scope :file}
                  :state "(ns a)"
                  :provider :openrouter-decisions
                  :model "typesafe/jev-1.14"}
        base-key (only-key base-req)]

    (testing "key is deterministic 64-char hex SHA-256"
      (is (= 64 (count base-key)))
      (is (= base-key (only-key base-req))))

    (testing "changing only :warn / :fail / :message gates preserves cache key"
      (let [tweaked-rule (make-rule :warn [:>= 0.65] :fail [:>= 0.90] :message "Updated message")]
        (is (= base-key (only-key (assoc base-req :rule tweaked-rule))))))

    (testing "changing code content, path, context, question ask, provider, or model invalidates key"
      (is (not= base-key (only-key (assoc base-req :state "(ns a) (def x 1)"))))
      (is (not= base-key (only-key (assoc base-req :target {:path "src/b.clj" :scope :file}))))
      (is (not= base-key (only-key (assoc base-req :context {:domains "# v1"}))))
      (is (not= (only-key (assoc base-req :context {:domains "# v1"}))
                (only-key (assoc base-req :context {:domains "# v2"}))))
      (is (= (only-key (assoc base-req :context {:a "1" :b "2"}))
             (only-key (assoc base-req :context {:b "2" :a "1"}))))
      (is (not= base-key (only-key (assoc base-req :rule (make-rule :ask "Different question?")))))
      (is (not= base-key (only-key (assoc base-req :provider :typesafe-decisions))))
      (is (not= base-key (only-key (assoc base-req :model "typesafe/jev-1.15")))))))

(deftest fs-cache-engine-integration-and-corruption-resilience-test
  (let [tmp-dir (str (fs/create-temp-dir {:prefix "solon-fs-cache-"}))]
    (try
      (let [files [{:path "src/a.clj" :content "(ns a)"}
                   {:path "src/b.clj" :content "(ns b)"}]
            cfg-v1 (config/resolve-config
                     {:rules [{:id :pure-rules
                               :files ["src/**/*.clj"]
                               :questions {:impl {:type :noul
                                                  :ask "Uses SQL?"
                                                  :warn [:>= 0.50]
                                                  :fail [:>= 0.80]
                                                  :message "No SQL."}}}]})
            cfg-v2 (config/resolve-config
                     {:rules [{:id :pure-rules
                               :files ["src/**/*.clj"]
                               :questions {:impl {:type :noul
                                                  :ask "Uses SQL?"
                                                  :warn [:>= 0.50]
                                                  :fail [:>= 0.60]
                                                  :message "Stricter fail gate."}}}]})
            calls (atom [])
            ai-cfg (mock/make-mock-ai-config
                     {:calls-atom calls
                      :responses {[:pure-rules "src/a.clj"] {:impl {:type :noul :noul 0.10}}
                                  [:pure-rules "src/b.clj"] {:impl {:type :noul :noul 0.70}}}})
            run-with (fn [cfg extract-files model]
                       (engine/run! {:config cfg
                                     :root "."
                                     :extract-fn (fn [_] extract-files)
                                     :cache-bthread (cache-fs/make-fs-cache-bthread
                                                      {:cache-dir tmp-dir
                                                       :provider :solon/mock
                                                       :model model})
                                     :ai-config ai-cfg}))]

        (testing "first run populates disk cache; second run hits disk cache with 0 model calls"
          (let [r1 (run-with cfg-v1 files "mock/v1")
                r2 (run-with cfg-v1 files "mock/v1")]
            (is (= :warn (get-in r1 [:policy-result :verdict])))
            (is (= 0 (get-in r1 [:policy-result :counts :cached])))
            (is (= 2 (count @calls)))
            (is (= :warn (get-in r2 [:policy-result :verdict])))
            (is (= 2 (get-in r2 [:policy-result :counts :cached])))
            (is (= 2 (count @calls)) "Second run must not call model")))

        (testing "tightening :fail gate re-evaluates from disk cache without model calls"
          (let [r3 (run-with cfg-v2 files "mock/v1")]
            (is (= :fail (get-in r3 [:policy-result :verdict])))
            (is (= 2 (get-in r3 [:policy-result :counts :cached])))
            (is (= 2 (count @calls)) "Gate tweak must reuse cached probabilities")))

        (testing "changing one file invalidates only that file's cache entry"
          (let [updated-files [{:path "src/a.clj" :content "(ns a) ;; edited"}
                               {:path "src/b.clj" :content "(ns b)"}]
                r4 (run-with cfg-v1 updated-files "mock/v1")]
            (is (= 1 (get-in r4 [:policy-result :counts :cached])))
            (is (= 3 (count @calls)) "Only modified file a.clj should call model")))

        (testing "changing model version invalidates cache"
          (let [r5 (run-with cfg-v1 files "mock/v2")]
            (is (= 0 (get-in r5 [:policy-result :counts :cached])))
            (is (= 5 (count @calls)))))

        (testing "corrupt cache file falls back cleanly to cache miss and heals on rewrite"
          (let [k (only-key {:rule (first (:rules cfg-v1))
                                       :target {:path "src/a.clj" :scope :file}
                                       :state "(ns a)"
                                       :provider :solon/mock
                                       :model "mock/v1"})
                p (cache-fs/entry-path tmp-dir k)]
            (spit p "{:corrupted edn [")
            (let [r6 (run-with cfg-v1 files "mock/v1")
                  r7 (run-with cfg-v1 files "mock/v1")]
              (is (= 1 (get-in r6 [:policy-result :counts :cached])) "b.clj hits, corrupted a.clj misses")
              (is (= 6 (count @calls)))
              (is (= 2 (get-in r7 [:policy-result :counts :cached])) "a.clj healed after rewrite")
              (is (= 6 (count @calls)))))))
      (finally
        (fs/delete-tree tmp-dir)))))

(deftest symbol-target-line-shift-cache-stability-test
  (testing "shifting a symbol's line/col does not invalidate its SHA-256 cache key"
    (let [rule {:id :purity
                :scope :public-fn
                :questions {:impure? {:type :noul :ask "Is this impure?"}}}
          k1 (only-key
              {:rule rule
               :target {:path "src/app/ledger.clj"
                        :scope :public-fn
                        :symbol "app.ledger/post-entry"
                        :kind :defn
                        :arglists ["[ledger entry]"]
                        :location {:line 6 :col 1 :end-line 9 :end-col 15}}
               :state "(defn post-entry [ledger entry] entry)"
               :provider :solon/mock
               :model "mock/v1"})
          k2 (only-key
              {:rule rule
               :target {:path "src/app/ledger.clj"
                        :scope :public-fn
                        :symbol "app.ledger/post-entry"
                        :kind :defn
                        :arglists ["[ledger entry]"]
                        :location {:line 42 :col 1 :end-line 45 :end-col 15}}
               :state "(defn post-entry [ledger entry] entry)"
               :provider :solon/mock
               :model "mock/v1"})
          k3 (only-key
              {:rule rule
               :target {:path "src/app/ledger.clj"
                        :scope :public-fn
                        :symbol "app.ledger/other-fn"
                        :kind :defn
                        :arglists ["[ledger entry]"]
                        :location {:line 42 :col 1 :end-line 45 :end-col 15}}
               :state "(defn post-entry [ledger entry] entry)"
               :provider :solon/mock
               :model "mock/v1"})]
      (is (= k1 k2) "Moving a function to another line must preserve cache key")
      (is (not= k1 k3) "Different symbol name must produce a distinct cache key"))))
