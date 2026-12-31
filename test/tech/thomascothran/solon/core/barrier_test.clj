(ns tech.thomascothran.solon.core.barrier-test
  "The :barrier of a :graph rule: which paths it allows, which questions it asks,
   and that it never hides a violation when an answer is missing."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.core.engine.model-batch :as model-batch]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.provider :as provider]
            [tech.thomascothran.solon.core.engine.reporter :as engine-reporter]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.report :as report]
            [tech.thomascothran.solon.core.rules :as rules]))

;; ---------------------------------------------------------------------------
;; Fixtures: graphs written as {from [to ...]}
;; ---------------------------------------------------------------------------

(defn- path-of [ns-str] (str "src/" (str/replace ns-str "." "/") ".clj"))

(defn- call-facts
  "Facts for functions \"ns/name\" calling each other. A callee that is not a key is
   external: it has a usage but no definition."
  [calls]
  (let [split #(str/split % #"/")]
    {:files (mapv (fn [n] {:path (path-of n) :content (str "(ns " n ")")})
                  (distinct (map (comp first split) (keys calls))))
     :clojure {:namespaces [] :requires [] :errors []
               :definitions (vec (for [f (keys calls) :let [[n v] (split f)]]
                                   {:path (path-of n) :ns n :name v :symbol f :kind :defn
                                    :callable? true :private? false :source (str "(defn " v ")")}))
               :var-usages (vec (for [[f callees] calls, c callees
                                      :let [[n v] (split f) [to-ns to-var] (split c)]]
                                  {:path (path-of n) :from-ns n :from-var v
                                   :to-ns to-ns :to-var to-var}))}}))

(defn- require-facts
  [requires]
  {:files (mapv (fn [n] {:path (path-of n) :content (str "(ns " n ")")}) (keys requires))
   :clojure {:namespaces (mapv (fn [n] {:path (path-of n) :ns n}) (keys requires))
             :requires (vec (for [[n deps] requires, d deps] {:path (path-of n) :from n :to d}))
             :definitions [] :var-usages [] :errors []}})

(defn- rule
  [edges barrier & {:as graph}]
  {:id :no-db
   :files ["src/web.clj"]
   :graph (merge {:edges edges :barrier barrier} graph)
   :questions {:db {:type :noul :ask "DB?" :fail [:>= 0.8]}}})

(def ^:private boundary {:type :noul :ask "Boundary?" :when [:>= 0.8]})

(defn- plan
  [rule facts]
  (rules/plan-graph-rule (first (:rules (config/resolve-config {:rules [rule]}))) facts))

(defn- violating [& ids]
  (into {} (map (fn [id] [id {:findings [{:severity :fail}]}])) ids))

(defn- violating* [ids] (apply violating ids))

(defn- traces
  ([p leaves] (traces p leaves #{}))
  ([p leaves blocked]
   (mapv :trace (rules/propagate-graph-rule p leaves (violating* blocked)))))

;; ---------------------------------------------------------------------------
;; Deterministic barriers
;; ---------------------------------------------------------------------------

(deftest call-barrier-test
  (let [facts (call-facts {"web/delete-user"  ["auth/require-role!" "db/delete!"]
                           "web/export-users" ["db/query"]
                           "db/delete!" [] "db/query" []})
        barrier {:calls ["auth/require-role!"]}]
    (testing "a function calling the guard is allowed, even when the guard is not in the repository"
      (let [p (plan (rule :call barrier) facts)]
        (is (= [["web/export-users" "db/query"]]
               (traces p (violating "db/query" "db/delete!"))))
        (is (= #{"web/export-users" "db/query"} (set (map :leaf-node-id (:leaf-units p))))
            "nothing reachable only through a barrier is classified")))
    (testing "an approved wrapper is reached through its caller, which calls it"
      (is (= [] (traces (plan (rule :call barrier)
                              (call-facts {"web/delete-user" ["auth/require-role!"]
                                           "auth/require-role!" ["db/delete!"]
                                           "db/delete!" []}))
                        (violating "db/delete!")))))))

(deftest unguarded-path-is-reported-test
  (testing "a longer path around the barrier is reported, with its own trace"
    (doseq [[edges facts barrier ids]
            [[:call
              (call-facts {"web/save" ["svc/guarded" "svc/a"] "svc/guarded" ["db/write"]
                           "svc/a" ["svc/b"] "svc/b" ["db/write"] "db/write" []})
              {:names ["guarded"]}
              ["web/save" "svc/a" "svc/b" "db/write"]]
             [:require
              (require-facts {"web" ["gateway" "svc.a"] "gateway" ["db"]
                              "svc.a" ["svc.b"] "svc.b" ["db"] "db" []})
              {:ns ["gateway"]}
              ["web" "svc.a" "svc.b" "db"]]]
            :let [leaf (if (= :call edges) (last ids) (path-of (last ids)))]]
      (is (= [ids] (traces (plan (rule edges barrier) facts) (violating leaf))))
      (is (= [] (traces (plan (rule edges barrier :max-depth 2) facts) (violating leaf)))
          "the unguarded path is longer than :max-depth"))))

(deftest cycles-test
  (doseq [guarded? [true false]
          :let [facts (call-facts {"web/a" ["svc/b"]
                                   "svc/b" (cond-> ["svc/c" "web/a"] guarded? (conj "auth/check"))
                                   "svc/c" ["svc/b" "db/q"]
                                   "db/q" ["svc/c"]})
                p (plan (rule :call {:calls ["auth/check"]}) facts)]]
    (is (= (if guarded? [] [["web/a" "svc/b" "svc/c" "db/q"]])
           (traces p (violating "db/q"))))))

(deftest barrier-matchers-test
  (let [facts (call-facts {"web/x" ["app.gate/save"] "app.gate/save" ["db/q" "auth/check"] "db/q" []})
        allowed? (fn [barrier] (empty? (traces (plan (rule :call barrier) facts) (violating "db/q"))))]
    (testing "each key matches"
      (doseq [barrier [{:calls ["auth/*"]} {:names ["app.gate/*"]} {:names ["save"]}
                       {:ns ["app.*"]} {:files ["src/app/**"]}]]
        (is (allowed? barrier) (pr-str barrier))))
    (testing "every key given must match the same function"
      (is (allowed? {:calls ["auth/check"] :files ["src/app/**"]}))
      (is (not (allowed? {:calls ["auth/check"] :files ["src/other/**"]})))
      (is (not (allowed? {:calls ["auth/check"] :names ["x"]}))))
    (testing "the start and the end of a path count too"
      (is (allowed? {:names ["web/x"]}))
      (is (allowed? {:names ["db/q"]})))))

(deftest every-definition-must-call-the-guard-test
  (testing "a guard in only one reader-conditional branch does not make a barrier"
    (let [facts (call-facts {"web/x" ["auth/check" "db/q"] "db/q" []})
          unguarded (first (get-in facts [:clojure :definitions]))
          on-line (fn [m line] (assoc m :location {:line line :col 1 :end-line line :end-col 50}))
          facts (-> facts
                    (update-in [:clojure :definitions]
                               #(into [(on-line unguarded 1) (on-line unguarded 9)] (rest %)))
                    (update-in [:clojure :var-usages] (partial mapv #(on-line % 1))))]
      (is (= "web/x" (:symbol unguarded)))
      (is (= [["web/x" "db/q"]]
             (traces (plan (rule :call {:calls ["auth/check"]}) facts) (violating "db/q")))))))

(deftest git-scope-test
  (testing "a change behind a barrier does not bring in the functions in front of it"
    (let [facts (call-facts {"web/a" ["gate/g"] "web/b" ["db/q"] "gate/g" ["db/q"] "db/q" []})
          p (plan (rule :call {:ns ["gate"]})
                  (assoc facts
                         :all-files (:files facts)
                         :files (filterv #(= "src/db.clj" (:path %)) (:files facts))))]
      (is (= ["web/b"] (:roots p))))))

;; ---------------------------------------------------------------------------
;; Barriers with a :question
;; ---------------------------------------------------------------------------

(def ^:private diamond
  (call-facts {"web/save" ["svc/guarded" "svc/open" "svc/unrelated"]
               "svc/guarded" ["db/write"] "svc/open" ["db/write"]
               "svc/unrelated" [] "db/write" []}))

(deftest barrier-question-candidates-test
  (let [asked (fn [barrier leaves & graph]
                (mapv :barrier-node-id
                      (rules/barrier-units (plan (apply rule :call barrier graph) diamond) leaves)))
        leaves (violating "db/write")]
    (testing "asks about every function between a root and a violating leaf, and no others"
      (is (= ["db/write" "svc/guarded" "svc/open" "web/save"] (asked {:question boundary} leaves))))
    (testing "asks nothing when no leaf violates, or none is within reach"
      (is (= [] (asked {:question boundary} {"db/write" {:findings []}})))
      (is (= [] (asked {:question boundary} leaves :max-depth 1))))
    (testing "other keys narrow which functions are asked about"
      (is (= ["svc/guarded" "svc/open"] (asked {:ns ["svc"] :question boundary} leaves))))
    (testing "patterns alone do not make a barrier when there is a question"
      (is (seq (traces (plan (rule :call {:ns ["**"] :question boundary}) diamond) leaves))))))

(defn- run
  "Run RULES over FACTS. ANSWER takes [symbol-or-path ask] and returns a probability,
   or nil to fail the call. Returns {:result :asked}."
  [rules facts answer]
  (let [asked (atom [])
        res (engine/run!
             {:config (config/resolve-config {:rules rules})
              :root "."
              :kill-after 5000
              :extract-fn (constantly facts)
              :ai-handler
              (fn [{:keys [event on-complete!]}]
                (let [target (get-in event [:input :state :target])
                      id (or (:symbol target) (:path target))
                      questions (get-in event [:input :questions])
                      answers (update-vals questions #(answer [id (:instructions %)]))]
                  (swap! asked conj [id (sort (map :instructions (vals questions)))])
                  (on-complete!
                   {:event (if (some nil? (vals answers))
                             {:type (:failure-event-type event) :call-id (:call-id event)
                              :error {:type :solon/provider-error :message "Outage"}}
                             {:type (:success-event-type event) :call-id (:call-id event)
                              :data (update-vals answers (fn [p] {:type :noul :noul p}))})})))})]
    {:result (:policy-result res) :asked @asked}))

(defn- probabilities [m] (fn [k] (get m k 0.05)))

(deftest barrier-question-run-test
  (let [r (rule :call {:question boundary})
        db {["db/write" "DB?"] 0.95}
        result-traces #(mapv :trace (:findings (:result %)))]
    (testing "one guarded path and one unguarded path"
      (is (= [["web/save" "svc/open" "db/write"]]
             (result-traces (run [r] diamond (probabilities (assoc db ["svc/guarded" "Boundary?"] 0.9)))))))
    (testing "every path guarded"
      (let [{:keys [result]} (run [r] diamond (probabilities (assoc db
                                                                    ["svc/guarded" "Boundary?"] 0.9
                                                                    ["svc/open" "Boundary?"] 0.9)))]
        (is (= :pass (:verdict result)))
        (is (= 10 (get-in result [:counts :evaluated])) "5 leaves, 4 barrier questions, 1 summary")))
    (testing "a function that violates the rule itself can also be a barrier"
      (let [facts (call-facts {"web/save" []})
            db {["web/save" "DB?"] 0.95}]
        (is (= [["web/save"]] (result-traces (run [r] facts (probabilities db)))))
        (is (= [] (result-traces (run [r] facts (probabilities (assoc db ["web/save" "Boundary?"] 0.9))))))))
    (testing "no barrier question is asked when nothing violates"
      (is (not-any? #(= ["Boundary?"] (second %)) (:asked (run [r] diamond (probabilities {}))))))
    (testing "a failed barrier question is an error and does not hide the violation"
      (let [{:keys [result]} (run [r] diamond
                                  (fn [k] (when-not (= k ["svc/guarded" "Boundary?"])
                                            ((probabilities db) k))))]
        (is (= :fail (:verdict result)))
        (is (= [:solon/provider-error] (map :type (:errors result))))
        (is (= 1 (count (:findings result))))))))

(deftest barrier-answers-are-reported-test
  (let [db {["db/write" "DB?"] 0.95}
        outcome (fn [barrier answer]
                  (:result (run [(rule :call barrier)] diamond answer)))
        near-miss (probabilities (assoc db
                                        ["svc/guarded" "Boundary?"] 0.9
                                        ["svc/open" "Boundary?"] 0.72))
        lines #(str/split-lines (report/format-terminal %))]
    (testing "a finding carries the answers for its own path, in path order"
      (is (= [{:predicate [:>= 0.8]
               :asked [{:label "web/save" :answer {:type :noul :noul 0.05}}
                       {:label "svc/open" :answer {:type :noul :noul 0.72}}
                       {:label "db/write" :answer {:type :noul :noul 0.05}}]}]
             (map :barrier (:findings (outcome {:question boundary} near-miss))))))
    (testing "every format shows them, for the functions asked about"
      (let [result (outcome {:ns ["svc"] :question boundary} near-miss)]
        (is (some #{"  Barrier question: svc/open -> noul=0.72 | Gate: [:>= 0.8]"} (lines result)))
        (is (str/includes? (report/format-markdown result)
                           "; barrier question: svc/open -> noul=0.72 (gate `[:>= 0.8]`)"))
        (is (= {:predicate [">=" 0.8]
                :asked [{:label "svc/open" :answer {:type "noul" :noul 0.72}}]}
               (get-in (json/read-str (report/format-sarif result))
                       [:runs 0 :results 0 :properties :barrier])))))
    (testing "a failed question is shown as having no answer"
      (let [result (outcome {:ns ["svc"] :question boundary}
                            (fn [[_ ask :as k]] (when-not (= "Boundary?" ask)
                                                  ((probabilities db) k))))
            [_ service _] (:trace (first (:findings result)))]
        (is (= [[{:label service}]] (map (comp :asked :barrier) (:findings result))))
        (is (some #{(str "  Barrier question: " service " -> no answer | Gate: [:>= 0.8]")}
                  (lines result)))))
    (testing "nothing is shown when no function on the path was asked about"
      (doseq [barrier [{:names ["guarded"]} {:names ["guarded"] :question boundary}]
              :let [result (outcome barrier near-miss)]]
        (is (= [["web/save" "svc/open" "db/write"]] (map :trace (:findings result))))
        (is (not-any? :barrier (:findings result)))
        (is (not-any? #(str/includes? % "Barrier") (lines result)))))))

(deftest barrier-questions-share-calls-test
  (let [{:keys [asked]} (run [(rule :call {:question boundary})
                              (assoc (rule :call {:question (assoc boundary :ask "Audited?")})
                                     :id :other)]
                             diamond
                             (probabilities {["db/write" "DB?"] 0.95}))]
    (is (= 9 (count asked)) "5 leaves and 4 barrier candidates, one call each for both rules")
    (is (= #{["Audited?" "Boundary?"]}
           (set (keep (fn [[_ asks]] (when-not (some #{"DB?"} asks) asks)) asked))))))

;; ---------------------------------------------------------------------------
;; Model check
;; ---------------------------------------------------------------------------

(defn- responder
  "Answer each EVENT-TYPE request with any of the events (REPLIES event)."
  [event-type replies]
  (b/scenario
   [{:wait-on #{event-type}}
    (fn [{:keys [event state]}]
      {:bid {:wait-on #{event-type}
             :bthreads {[event-type state] (single-bid/make-single-bid-bthread
                                            {:request (set (replies event))})}}
       :state (inc state)
       :next-step :current})]
   {:initial-state 0}))

(deftest barrier-model-check-test
  (let [cfg (config/resolve-config
             {:rules [(rule :call {:ns ["svc"] :question boundary} :leaves ["src/db.clj"])]})
        facts (call-facts {"web/a" ["svc/g"] "svc/g" ["db/q"] "db/q" []})
        leaf [:no-db :leaf "db/q"]
        barrier [:no-db :barrier "svc/g"]
        summary [:no-db :graph-propagation]
        outcomes (fn [{:keys [unit-id]}]
                   (let [q (if (= leaf unit-id) :db :barrier)]
                     (conj (for [p [0.05 0.95]]
                             {:type [:solon/model-evaluated unit-id] :unit-id unit-id
                              :answers {q {:type :noul :noul p}}})
                           {:type [:solon/model-failed unit-id] :unit-id unit-id
                            :error {:type :solon/provider-error :message "Outage"}})))
        ;; Watches one run: a violating leaf is reported or allowed by a barrier, and
        ;; the summary waits for the barrier question.
        watch (b/scenario
               [{:wait-on #{:solon/unit-evaluated :solon/unit-failed}}
                (fn [{:keys [event state]}]
                  (let [seen (assoc state (:unit-id event) (boolean (seq (:findings event))))
                        wrong? (and (= summary (:unit-id event))
                                    (not= (get seen summary)
                                          (and (get seen leaf) (not (get seen barrier)))))
                        early? (and (= summary (:unit-id event))
                                    (get seen leaf)
                                    (not (contains? seen barrier)))]
                    (if (or wrong? early?)
                      {:bid {:request #{{:type ::wrong-summary :invariant-violated true}}}}
                      {:bid {:wait-on #{:solon/unit-evaluated :solon/unit-failed}}
                       :state seen
                       :next-step :current})))]
               {:initial-state {}})
        result (check/check
                {:bthreads [[:orchestrator (orchestrator/make-run-orchestrator)]
                            [:budget (provider/make-budget-check-bthread)]
                            [:policy (engine-policy/make-policy-bthread)]
                            [:reporter (engine-reporter/make-reporter-bthread)]
                            [:model-batcher (model-batch/make-model-batcher-bthread)]]
                 :environment-bthreads
                 [[:starter (single-bid/make-single-bid-bthread
                             {:request (set (for [dry-run? [true false]]
                                              {:type :solon/run-started :config cfg :root "."
                                               :dry-run? dry-run? :strict? false}))})]
                  [:extractor (b/scenario
                               [{:wait-on #{:solon/extract-facts}}
                                (fn [{:keys [state]}] {:bid {:request #{state}}})]
                               {:initial-state (assoc facts :type :solon/facts-extracted)})]
                  [:cache (responder :solon/cache-lookup
                                     (fn [{:keys [unit-id]}]
                                       [{:type [:solon/cache-miss unit-id] :unit-id unit-id}]))]
                  [:model (responder :solon/evaluate-model outcomes)]]
                 :safety-bthreads [[:watch watch]]
                 :possible #{:solon/units-added
                             [:solon/model-evaluated barrier]
                             [:solon/model-failed barrier]
                             :solon/unit-skipped
                             :solon/run-completed}})]
    (is (nil? result)
        (pr-str (select-keys result [:safety-violations :deadlocks :livelocks
                                     :liveness-violation :impossible :truncated])))))

;; ---------------------------------------------------------------------------
;; Config
;; ---------------------------------------------------------------------------

(defn- config-errors
  [rule]
  (try (config/resolve-config {:rules [rule]}) nil
       (catch clojure.lang.ExceptionInfo e (:errors (ex-data e)))))

(deftest barrier-config-test
  (testing "invalid barriers name the problem"
    (doseq [[expected r]
            {":barrier must be a non-empty map" (rule :call {})
             ":barrier has unknown keys: [:call]" (rule :call {:call ["a/b"]})
             ":barrier :calls must be a non-empty vector" (rule :call {:calls "a/b"})
             ":barrier :names requires :edges :call" (rule :require {:names ["a"]})
             ":question requires :when" (rule :call {:question (dissoc boundary :when)})
             ":question :when must be a comparison" (rule :call {:question (assoc boundary :when 0.8)})
             ":question has unknown keys: [:fail]" (rule :call {:question (assoc boundary :fail [:>= 0.8])})
             ":question requires a non-blank string :ask" (rule :call {:question (dissoc boundary :ask)})}
            :let [errs (config-errors r)]]
      (is (= 1 (count errs)) (pr-str errs))
      (is (str/includes? (str (first errs)) expected))))
  (testing "a choice question can use a catalog"
    (is (= {:a "A" :b "B"}
           (get-in (config/resolve-config
                    {:catalogs {:kinds {:a "A" :b "B"}}
                     :rules [(rule :call {:question {:type :choice :ask "Kind?" :options :kinds
                                                     :when {:is :a}}})]})
                   [:rules 0 :graph :barrier :question :options]))))
  (testing "solon.json gives the same config as solon.edn"
    (doseq [question [boundary
                      {:type :choice :ask "Kind?" :options [:a :b] :when {:in #{:a}}}
                      {:type :score :ask "Safe?" :levels ["No" "Yes"] :when {:score [:> 1.5]}}]
            :let [cfg {:rules [(rule :call {:calls ["auth/*"] :question question})]}]]
      (is (= (config/resolve-config cfg)
             (config/parse-json-string (json/write-str cfg)))))))

;; ---------------------------------------------------------------------------
;; End to end
;; ---------------------------------------------------------------------------

(deftest barrier-end-to-end-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-barrier-"})]
    (try
      (doseq [[path content]
              {"src/web.clj" "(ns web (:require [auth] [db] [svc]))\n\n(defn delete-user [r]\n  (auth/require-role! r :admin)\n  (db/delete! r))\n\n(defn export-users [r]\n  (svc/export r))\n"
               "src/svc.clj" "(ns svc (:require [db]))\n\n(defn export [r]\n  (db/query r))\n"
               "src/auth.clj" "(ns auth)\n\n(defn require-role! [r role]\n  [r role])\n"
               "src/db.clj" "(ns db)\n\n(defn delete! [x] x)\n\n(defn query [x] x)\n"}]
        (fs/create-dirs (fs/parent (fs/path tmp path)))
        (spit (str (fs/path tmp path)) content))
      (let [check (fn [barrier responses]
                    (->> (api/check! {:root (str tmp)
                                      :config {:rules [(assoc (rule :call barrier) :scope :public-fn)]}
                                      :provider :mock
                                      :mock-responses (merge {"db/delete!" {:db {:noul 0.95}}
                                                              "db/query" {:db {:noul 0.95}}
                                                              :default {:db {:noul 0.05} :barrier {:noul 0.05}}}
                                                             responses)})
                         :policy-result :findings (map :trace) set))]
        (is (= #{["web/export-users" "svc/export" "db/query"]}
               (check {:calls ["auth/require-role!"]} {})))
        (is (= #{["web/delete-user" "db/delete!"]}
               (check {:ns ["svc"] :question boundary}
                      {"svc/export" {:db {:noul 0.05} :barrier {:noul 0.95}}}))))
      (finally (fs/delete-tree tmp)))))
