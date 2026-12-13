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
