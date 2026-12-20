(ns tech.thomascothran.solon.cli-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.cli :as cli]))

(def example-root "examples/basic")
(def example-mock "examples/basic/mock-responses.edn")

(defn- capture-cli
  [args & [extra-opts]]
  (let [stdout (atom [])
        stderr (atom [])
        code (cli/run-cli args
                          (merge {:out-fn #(swap! stdout conj %)
                                  :err-fn #(swap! stderr conj %)}
                                 extra-opts))]
    {:exit-code code
     :out (str/join "\n" @stdout)
     :err (str/join "\n" @stderr)}))

(defn- make-fake-decisions-http
  [captured-urls]
  (fn [url {:keys [body]}]
    (swap! captured-urls conj url)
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

(deftest cli-end-to-end-example-test
  (testing "--dry-run matches all 5 expected units (excluding *_test.clj) and exits 0"
    (let [{:keys [exit-code out err]} (capture-cli ["--root" example-root "--dry-run"])]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "skipped: 5"))))

  (testing "--mock-responses runs end-to-end against examples/basic and exits 1 on fails"
    (let [{:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--mock-responses" example-mock])]
      (is (= "" err))
      (is (= 1 exit-code))
      (is (str/includes? out "Solon Verdict: FAIL"))
      (is (str/includes? out "src/app/rules/leaky_sql.clj"))
      (is (str/includes? out "src/app/domain/ledger/invoice_dunning.clj"))
      (is (str/includes? out "src/app/service/checkout.clj"))
      (is (not (str/includes? out "leaky_sql_test.clj")) "Negated test file must not appear")
      (is (not (str/includes? out "src/app/rules/pricing.clj")) "Clean pricing.clj must pass")
      (is (not (str/includes? out "src/app/service/audit.clj")) "Logging-only audit.clj must pass")))

  (testing "mock pass-only default exits 1 on ledger-slice-placement"
    (let [{:keys [exit-code out]} (capture-cli ["--root" example-root "--provider" "mock"])]
      ;; Default mock picks first sorted choice (:auth != :ledger), which trips :ledger-slice-placement!
      (is (= 1 exit-code))
      (is (str/includes? out "ledger-slice-placement"))))

  (testing "warn exits 0 normally and 1 with --strict"
    (let [tmp-file (str (fs/create-temp-file {:prefix "solon-warn-" :suffix ".edn"}))]
      (try
        (spit tmp-file
              (pr-str {[:pure-domain-rules "src/app/rules/pricing.clj"]
                       {:impl-language {:type :noul :noul 0.05}
                        :domain-clarity {:type :score :score 4.8 :confidence 0.95}}
                       [:pure-domain-rules "src/app/rules/leaky_sql.clj"]
                       {:impl-language {:type :noul :noul 0.60}
                        :domain-clarity {:type :score :score 4.0 :confidence 0.90}}
                       [:ledger-slice-placement "src/app/domain/ledger/invoice_dunning.clj"]
                       {:owner {:type :choice
                                :choice :ledger
                                :probabilities {:ledger 0.90 :billing 0.05 :auth 0.05}
                                :confidence 0.90}}
                       [:no-io-except-logging "src/app/service/audit.clj"]
                       {:does-io {:type :noul :noul 0.10}
                        :logging-only {:type :noul :noul 0.95}}
                       [:no-io-except-logging "src/app/service/checkout.clj"]
                       {:does-io {:type :noul :noul 0.10}
                        :logging-only {:type :noul :noul 0.95}}}))
        (let [normal (capture-cli ["--root" example-root "--mock-responses" tmp-file])
              strict (capture-cli ["--root" example-root "--mock-responses" tmp-file "--strict"])]
          (is (= 0 (:exit-code normal)))
          (is (str/includes? (:out normal) "Solon Verdict: WARN"))
          (is (= 1 (:exit-code strict)))
          (is (str/includes? (:out strict) "[strict: exit 1]")))
        (finally
          (fs/delete-if-exists tmp-file)))))

  (testing "openrouter provider path end-to-end via pavlov-ai with injected HTTP stub"
    (let [urls (atom [])
          {:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--provider" "openrouter"]
                       {:http-post-fn (make-fake-decisions-http urls)})]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "evaluated: 5"))
      (is (= #{"https://openrouter.ai/api/alpha/decisions"} (set @urls)))))

  (testing "typesafe provider path end-to-end via pavlov-ai with injected HTTP stub"
    (let [urls (atom [])
          {:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--provider" "typesafe"]
                       {:http-post-fn (make-fake-decisions-http urls)})]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "evaluated: 5"))
      (is (= #{"https://api.typesafe.ai/v1/systemone"} (set @urls)))))

  (testing "--format supports markdown, edn, and json; unknown format exits 2"
    (let [md (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "markdown"])
          ed (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "edn"])
          js (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "json"])
          bad (capture-cli ["--root" example-root "--dry-run" "--format" "yaml"])]
      (is (= 1 (:exit-code md)))
      (is (str/includes? (:out md) "## Solon Verdict: **FAIL**"))
      (is (= 1 (:exit-code ed)))
      (is (= :fail (:verdict (edn/read-string (:out ed)))))
      (is (= 1 (:exit-code js)))
      (is (= "fail" (:verdict (json/read-str (:out js)))))
      (is (= 2 (:exit-code bad)))))

  (testing "--cache-dir reuses cached evaluations across CLI runs and --no-cache bypasses it"
    (let [tmp-cache (str (fs/create-temp-dir {:prefix "solon-cli-cache-"}))]
      (try
        (let [urls (atom [])
              stub (make-fake-decisions-http urls)
              r1 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache]
                              {:http-post-fn stub})]
          (is (= 0 (:exit-code r1)))
          (is (= 5 (count @urls)))
          (let [r2 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache]
                                {:http-post-fn stub})]
            (is (= 0 (:exit-code r2)))
            (is (= 5 (count @urls)) "Second CLI run hits disk cache")
            (is (str/includes? (:out r2) "cached: 5")))
          (let [r3 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache "--no-cache"]
                                {:http-post-fn stub})]
            (is (= 0 (:exit-code r3)))
            (is (= 10 (count @urls)) "--no-cache bypasses disk cache")))
        (finally
          (fs/delete-tree tmp-cache)))))

  (testing "CLI parse-args handles git scope flags and rejects invalid combinations"
    (is (= "HEAD" (:commit (cli/parse-args ["--commit" "HEAD"]))))
    (is (= "main...HEAD" (:diff (cli/parse-args ["--diff" "main...HEAD"]))))
    (is (= {:base "main" :working? true}
           (select-keys (cli/parse-args ["--base" "main" "--working"]) [:base :working?])))
    (is (true? (:staged? (cli/parse-args ["--staged"]))))
    (doseq [bad-args [["--commit"]
                      ["--commit" "--staged"]
                      ["--commit" "HEAD" "--working"]
                      ["--base" "main" "--staged"]
                      ["--working" "--staged"]]]
      (let [ex (try (cli/parse-args bad-args) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected cli-error for " bad-args))
        (is (= :solon/cli-error (:type (ex-data ex)))))))

  (testing "--print-schema exits 0 and emits valid Draft 2020-12 JSON Schema"
    (let [{:keys [exit-code out err]} (capture-cli ["--print-schema"])
          parsed (json/read-str out :key-fn identity)]
      (is (= 0 exit-code))
      (is (str/blank? err))
      (is (= "https://json-schema.org/draft/2020-12/schema" (get parsed "$schema")))
      (is (= "#/definitions/Config" (get parsed "$ref")))))

  (testing "CLI auto-discovers solon.json and fails closed with exit 2 when both solon.json and solon.edn exist"
    (let [tmp (fs/create-temp-dir {:prefix "solon-cli-json-"})]
      (try
        (fs/create-dirs (fs/path tmp "src"))
        (spit (str (fs/path tmp "src" "ok.clj")) "(ns ok)\n(defn f [] :ok)\n")
        (spit (str (fs/path tmp "solon.json"))
              (json/write-str
               {"rules" [{"id" "no-todo"
                          "files" ["src/**/*.clj"]
                          "check" {"type" "forbid-patterns" "forbid" ["TODO"]}}]}))
        (let [r1 (capture-cli ["--root" (str tmp)])]
          (is (= 0 (:exit-code r1)))
          (is (str/includes? (:out r1) "PASS")))
        (spit (str (fs/path tmp "solon.edn"))
              "{:rules [{:id :no-todo :files [\"src/**/*.clj\"] :check {:type :forbid-patterns :forbid [\"TODO\"]}}]}")
        (let [r-ambig (capture-cli ["--root" (str tmp)])
              r-explicit (capture-cli ["--root" (str tmp) "--config" (str (fs/path tmp "solon.json"))])]
          (is (= 2 (:exit-code r-ambig)))
          (is (str/includes? (:err r-ambig) "Ambiguous"))
          (is (= 0 (:exit-code r-explicit))))
        (finally
          (fs/delete-tree tmp)))))

  (testing "bad flag or missing config exits 2"
    (is (= 2 (:exit-code (capture-cli ["--unknown-flag"]))))
    (is (= 2 (:exit-code (capture-cli ["--root" "nonexistent-dir-xyz"]))))))
