(ns tech.thomascothran.solon.context-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.cli :as cli]
            [tech.thomascothran.solon.context :as context]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.extractor.typescript-test :as ts-test]
            [tech.thomascothran.solon.host.git :as host-git]))

(def orders-source
  (str "(ns app.orders\n  \"Orders.\"\n  (:require [billing.invoice :as invoice]\n            [app.db :as db]))\n\n"
       "(defn place! [order]\n  (invoice/bill! order)\n  (db/save! order))\n"))

(def project
  {"src/app/orders.clj" orders-source
   "src/app/db.clj" "(ns app.db)\n\n(defn save!\n  \"Insert into orders.\"\n  [row]\n  row)\n"
   "src/billing/invoice.clj" (str "(ns billing.invoice\n  (:require [billing.tax :as tax]))\n\n"
                                  "(defn bill! [order]\n  (tax/add order))\n")
   ;; Calls back into itself through round, to make a cycle.
   "src/billing/tax.clj" (str "(ns billing.tax)\n\n(declare add)\n\n"
                              "(defn- round [x]\n  (if (neg? x) (add x) x))\n\n"
                              "(defn add [order]\n  (round order))\n")})

(defn- write-files!
  [root files]
  (doseq [[rel content] files
          :let [p (fs/path root rel)]]
    (fs/create-dirs (fs/parent p))
    (spit (str p) content)))

(defn- with-project
  [files f]
  (let [root (str (fs/create-temp-dir {:prefix "solon-context-"}))]
    (try
      (write-files! root files)
      (f root)
      (finally (fs/delete-tree root)))))

(defn- run
  "Check ROOT and return the result with the :states sent to the model."
  [root config opts]
  (let [states (atom [])
        res (api/check!
             (merge {:root root
                     :config config
                     :provider :openrouter
                     :cache? false
                     :http-post-fn
                     (fn [_url {:keys [body]}]
                       (let [{:keys [state questions]} (json/read-str body)]
                         (swap! states conj state)
                         {:status 200
                          :body (json/write-str
                                 {:answers (update-vals questions
                                                        (constantly {:type "noul" :noul 0.05}))})}))}
                    opts))]
    (assoc res :states @states)))

(defn- rule
  [files ctx & {:as extra}]
  (merge {:id :r
          :files files
          :scope :fn
          :context ctx
          :questions {:q {:type :noul :ask "Is target.content bad?" :fail [:>= 0.8]}}}
         extra))

(defn- errors [res] (get-in res [:policy-result :errors]))

(defn- symbols [entries] (mapv :symbol entries))

(deftest callees-and-callers-test
  (with-project project
    (fn [root]
      (testing "documents and code context reach the model side by side"
        (let [{:keys [states verdict]}
              (run root {:contexts {:helpers {:type :callees}
                                    :note {:text "House rules"}}
                         :rules [(rule ["src/app/orders.clj"] [:helpers :note])]} {})]
          (is (= :pass verdict))
          (is (= [{:helpers [{:path "src/app/db.clj"
                              :symbol "app.db/save!"
                              :arglists ["[row]"]
                              :doc "Insert into orders."
                              :source "(defn save!\n  \"Insert into orders.\"\n  [row]\n  row)"}
                             {:path "src/billing/invoice.clj"
                              :symbol "billing.invoice/bill!"
                              :arglists ["[order]"]
                              :source "(defn bill! [order]\n  (tax/add order))"}]
                   :note "House rules"}]
                 (mapv :context states)))))

      (testing "more hops are ordered nearest first, and a call cycle ends"
        (is (= ["app.db/save!" "billing.invoice/bill!" "billing.tax/add" "billing.tax/round"]
               (-> (run root {:rules [(rule ["src/app/orders.clj"] {:near {:type :callees :hops 9}})]} {})
                   :states first :context :near symbols))))

      (testing "callers, where a function in a cycle is not its own caller"
        (is (= ["billing.invoice/bill!" "billing.tax/round" "app.orders/place!"]
               (-> (run root {:rules [(rule ["src/billing/tax.clj"] {:used-by {:type :callers :hops 2}}
                                            :names ["add"])]} {})
                   :states first :context :used-by symbols)))))))

(deftest ns-form-test
  (with-project project
    (fn [root]
      (let [ns-form (subs orders-source 0 (str/index-of orders-source "\n\n(defn"))]
        (doseq [scope [:fn :file :docstring]]
          (testing scope
            (is (= #{ns-form}
                   (set (map (comp :ns :context)
                             (:states (run root {:rules [(rule ["src/app/orders.clj"] {:ns {:type :ns-form}}
                                                               :scope scope)]} {}))))))))))))

(deftest overloaded-callees-test
  (testing "every definition of a called symbol is shown, in Java and JS/TS too"
    (doseq [[path sep] [["src/A.java" "#"] ["src/a.ts" "#"] ["src/a.clj" "/"]]
            :let [definition (fn [n source line]
                               {:path path :ns "a" :name n :symbol (str "a" sep n) :callable? true
                                :source source :location {:line line :col 1}})
                  facts {:files []
                         :code {:definitions [(definition "main" "main" 1)
                                              (definition "help" "help(int)" 2)
                                              (definition "help" "help(String)" 3)]
                                :var-usages [{:path path :from-ns "a" :from-var "main"
                                              :to-ns "a" :to-var "help"}]}}]]
      (is (= ["help(int)" "help(String)"]
             (mapv :source (context/build-context
                            {:type :callees}
                            {:target {:path path :symbol (str "a" sep "main")} :facts facts})))
          path))))

(deftest java-callees-test
  (with-project {"src/a/Main.java" "package a;\npublic class Main { public int run() { return Help.one(); } }\n"
                 "src/a/Help.java" "package a;\npublic class Help { public static int one() { return 1; } }\n"}
    (fn [root]
      (is (= ["a.Help#one"]
             (-> (run root {:rules [(rule ["src/a/Main.java"] {:near {:type :callees}})]} {})
                 :states first :context :near symbols))))))

(deftest typescript-callees-test
  (when-let [ts-path (#'ts-test/detect-ts-module-path)]
    (with-project {"src/main.ts" "import { one } from './help';\nexport function run() { return one(); }\n"
                   "src/help.ts" "export function one() { return 1; }\n"}
      (fn [root]
        (is (= ["src/help.ts#one"]
               (-> (run root {:rules [(rule ["src/main.ts"] {:near {:type :callees}})]}
                        {:ts-module-path ts-path})
                   :states first :context :near symbols)))))))

(deftest methods-from-another-project-test
  (with-project project
    (fn [root]
      (testing "a type from outside Solon's namespaces is loaded by name and can reuse :callees"
        (is (= [{:billing ["billing.invoice/bill!"] :tables ["order"]}]
               (->> (run root {:contexts {:billing {:type :my.app.solon/billing-callees}
                                          :tables {:type :my.app.solon/tables-used
                                                   :tables ["order" "customer"]}}
                               :rules [(rule ["src/app/orders.clj"] [:billing :tables])]} {})
                    :states
                    (mapv #(update (:context %) :billing symbols))))))

      (testing "solon.json gives a method the same spec as solon.edn"
        (spit (str (fs/path root "solon.json"))
              (json/write-str
               {:contexts {:tables {:type "my.app.solon/tables-used" :tables ["order"] :nested {:a 1}}}
                :rules [{:id "r" :files ["src/app/orders.clj"] :scope "fn" :context ["tables"]
                         :questions {:q {:type "noul" :ask "Bad?" :fail [">=" 0.8]}}}]}))
        (let [res (run root nil {})]
          (is (= {:type :my.app.solon/tables-used :tables ["order"] :nested {:a 1}}
                 (get-in res [:config :contexts :tables])))
          (is (= [{:tables ["order"]}] (mapv :context (:states res)))))))))

(deftest only-needed-code-is-analyzed-test
  (with-project project
    (fn [root]
      (let [analyzed (fn [ctx]
                       (let [seen (atom #{})]
                         (run root {:rules [(rule ["src/app/orders.clj"] {:c ctx})]}
                              {:extractors {:clojure (fn [{:keys [files]}]
                                                       (swap! seen into (map :path) files)
                                                       (facts/empty-code-facts))}})
                         @seen))]
        (is (= #{"src/app/orders.clj"} (analyzed {:type :my.app.solon/tables-used})))
        (is (= #{"src/app/orders.clj"} (analyzed {:type :ns-form})))
        (is (= (set (keys project)) (analyzed {:type :callees})))
        (is (= (set (keys project)) (analyzed {:type :my.app.solon/billing-callees})))))))

(deftest cache-follows-the-callee-test
  (with-project project
    (fn [root]
      (let [cfg {:rules [(rule ["src/app/orders.clj"] {:near {:type :callees}})]}
            calls #(count (:states (run root cfg {:cache? true})))
            db "src/app/db.clj"]
        (is (= 1 (calls)))
        (is (= 0 (calls)))
        (write-files! root {db (str/replace (project db) "\n\n" "\n\n\n\n")})
        (is (= 0 (calls)) "moving a callee to other lines keeps the answer")
        (write-files! root {db (str/replace (project db) "  row)" "  (prn row))")})
        (is (= 1 (calls)) "changing a callee asks again")))))

(deftest git-scoped-test
  (with-project project
    (fn [root]
      (let [git! (fn [& args]
                   (let [{:keys [exit err]} (host-git/run-git root (vec args))]
                     (assert (zero? exit) err)))
            commit! #(do (git! "add" "-A")
                         (git! "-c" "user.name=T" "-c" "user.email=t@example.com"
                               "-c" "commit.gpgsign=false" "commit" "-m" "x"))]
        (git! "init" "-b" "main")
        (commit!)
        (write-files! root {"src/app/orders.clj" (str/replace orders-source "(db/save! order)" "(db/save! [order])")})
        (commit!)
        ;; Not part of the commit being checked.
        (write-files! root {"src/app/db.clj" "(ns app.db)\n\n(defn save! [_] :uncommitted)\n"})
        (let [{:keys [states]} (run root {:rules [(rule ["src/**/*.clj"] {:near {:type :callees}})]}
                                    {:commit "HEAD"})]
          (is (= ["app.orders/place!"] (mapv (comp :symbol :target) states))
              "only the changed function is checked")
          (is (= ["app.db/save!" "billing.invoice/bill!"] (symbols (:near (:context (first states)))))
              "but its unchanged callees are shown")
          (is (str/includes? (-> states first :context :near first :source) "Insert into orders.")
              "as they are in that commit"))))))

(deftest graph-rule-leaves-test
  (with-project project
    (fn [root]
      (let [{:keys [states]} (run root {:rules [(rule ["src/app/orders.clj"] {:near {:type :callees}}
                                                      :graph {:edges :call})]} {})]
        (is (= {"app.orders/place!" ["app.db/save!" "billing.invoice/bill!"]
                "app.db/save!" []
                "billing.invoice/bill!" ["billing.tax/add"]
                "billing.tax/add" ["billing.tax/round"]
                "billing.tax/round" ["billing.tax/add"]}
               (into {} (map (juxt (comp :symbol :target) (comp symbols :near :context))) states))
            "each function in the graph gets its own context")))))

(deftest context-that-cannot-be-built-test
  (with-project (assoc project "src/broken.clj" "(ns broken")
    (fn [root]
      (doseq [[ctx extra message]
              [[{:type :my.app.solon/throws-lazily} {} "table list unavailable"]
               [{:type :my.app.solon/not-data} {} "not plain data"]
               [{:type :callees :hops "2"} {} ":hops must be a positive integer"]
               [{:type :callees} {:scope :file} "needs a rule that checks functions"]]]
        (testing message
          (let [res (run root {:rules [(rule ["src/app/orders.clj"] {:c ctx} extra)
                                       (dissoc (rule ["src/app/db.clj"] nil :id :other) :context)]} {})]
            (is (= :fail (:verdict res)))
            (is (= [:solon/context-error] (mapv :type (errors res))))
            (is (str/includes? (:message (first (errors res))) message))
            (is (str/includes? (:report res) message))
            (is (= ["app.db/save!"] (mapv (comp :symbol :target) (:states res)))
                "the model is asked only for the other rule"))))

      (testing "a file that cannot be parsed fails instead of losing its context"
        (let [res (run root {:rules [(rule ["src/broken.clj"] {:c {:type :ns-form}} {:scope :file})]} {})]
          (is (= [:solon/parse-error] (mapv :type (errors res))))
          (is (empty? (:states res))))))))

(deftest invalid-context-types-test
  (testing "a type must be a keyword"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":type must be a non-blank keyword"
                          (config/resolve-config {:contexts {:c {:type "callees"}}
                                                  :rules [(rule ["src/**"] [:c])]}))))
  (with-project project
    (fn [root]
      (doseq [[type message] [[:nope #":contexts :c :type :nope has no .*build-context method"]
                              [:my.app.solon/nope #":contexts :c :type :my.app.solon/nope has no"]
                              [:my.app.missing/x #":contexts :c :type :my.app.missing/x: could not load namespace my.app.missing"]]
              :let [cfg {:contexts {:c {:type type}} :rules [(rule ["src/**"] [:c])]}]]
        (testing type
          (is (thrown-with-msg? clojure.lang.ExceptionInfo message (run root cfg {})))
          (spit (str (fs/path root "solon.edn")) (pr-str cfg))
          (is (= 2 (cli/run-cli ["--root" root "--dry-run"] {:out-fn identity :err-fn identity})))))
      (testing "a type written directly in a rule is named by its rule"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Rule :r :context :c :type :nope"
                              (run root {:rules [(rule ["src/**"] {:c {:type :nope}})]} {})))))))
