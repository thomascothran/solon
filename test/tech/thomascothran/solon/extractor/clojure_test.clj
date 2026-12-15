(ns tech.thomascothran.solon.extractor.clojure-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.extractor.clojure :as clj-ext]))

(def ^:private sample-ledger-source
  (str "(ns app.ledger\n"
       "  \"Ledger posting domain rules.\"\n"
       "  (:require [clojure.string :as str]\n"
       "            [app.money :as money]))\n\n"
       "(defn post-entry\n"
       "  \"Post a balanced ledger entry.\"\n"
       "  ([ledger entry]\n"
       "   (post-entry ledger entry {}))\n"
       "  ([ledger entry opts]\n"
       "   (let [label (str/trim (str (:label entry)))]\n"
       "     (money/add ledger (assoc entry :label label :opts opts)))))\n\n"
       "(defn- normalize-entry\n"
       "  [entry]\n"
       "  entry)\n\n"
       "(defn ^:private internal-helper\n"
       "  [x]\n"
       "  x)\n\n"
       "(defn attr-documented\n"
       "  {:doc \"Documented via attr-map.\"}\n"
       "  [x]\n"
       "  x)\n\n"
       "(defn ^{:doc \"Documented via symbol meta.\"} meta-documented\n"
       "  [x]\n"
       "  x)\n\n"
       "(defmacro with-ledger-tx\n"
       "  \"Execute body within a ledger transaction.\"\n"
       "  [ledger & body]\n"
       "  (list* 'do ledger body))\n\n"
       "(defmulti apply-event\n"
       "  \"Dispatch ledger event by type.\"\n"
       "  :type)\n\n"
       "(def calculate-fee\n"
       "  \"Calculate posting fee.\"\n"
       "  (fn\n"
       "    ([amount] (calculate-fee amount 0.01))\n"
       "    ([amount rate] (* amount rate))))\n\n"
       "(def quick-inc #(+ % 1))\n\n"
       "(def default-currency \"USD\")\n"
       "(def max-entries 100)\n"))

(def ^:private sample-cljc-source
  (str "(ns app.cross\n"
       "  \"Cross-platform helpers.\")\n\n"
       "(defn shared-fn\n"
       "  \"Runs on both JVM and JS.\"\n"
       "  [x]\n"
       "  x)\n\n"
       "#?(:clj\n"
       "   (defn platform-id\n"
       "     \"JVM id.\"\n"
       "     [] :jvm)\n"
       "   :cljs\n"
       "   (defn platform-id\n"
       "     \"JS id.\"\n"
       "     [] :js))\n"))

(deftest extract-clojure-facts-comprehensive-test
  (let [facts (clj-ext/extract-clojure-facts
               {:files [{:path "src/app/ledger.clj" :content sample-ledger-source}
                        {:path "src/app/cross.cljc" :content sample-cljc-source}
                        {:path "README.md" :content "# Ignored"}]})
        defs-by-sym (group-by :symbol (:definitions facts))
        def-one #(first (get defs-by-sym %))]
    (testing "extracts namespaces with exact docstring locations and deduplicates .cljc"
      (is (= 2 (count (:namespaces facts))))
      (let [ns-by-name (into {} (map (juxt :ns identity)) (:namespaces facts))
            ledger-ns (get ns-by-name "app.ledger")
            cross-ns (get ns-by-name "app.cross")]
        (is (= "Ledger posting domain rules." (:doc ledger-ns)))
        (is (= {:line 2 :col 3 :end-line 2 :end-col 33} (:doc-location ledger-ns)))
        (is (= #{:clj} (:langs ledger-ns)))
        (is (= "Cross-platform helpers." (:doc cross-ns)))
        (is (= {:line 2 :col 3 :end-line 2 :end-col 28} (:doc-location cross-ns)))
        (is (= #{:clj :cljs} (:langs cross-ns)))))

    (testing "extracts require graph with aliases and locations"
      (let [reqs (into {} (map (juxt :to identity)) (:requires facts))]
        (is (= "str" (get-in reqs ["clojure.string" :alias])))
        (is (= "app.ledger" (get-in reqs ["clojure.string" :from])))
        (is (= "money" (get-in reqs ["app.money" :alias])))
        (is (= 3 (get-in reqs ["clojure.string" :location :line])))))

    (testing "extracts call/var-usage graph with enclosing :from-var"
      (let [post-calls (filter #(= "post-entry" (:from-var %)) (:var-usages facts))]
        (is (some #(and (= "clojure.string" (:to-ns %))
                        (= "trim" (:to-var %))
                        (= "str" (:alias %)))
                  post-calls))
        (is (some #(and (= "app.money" (:to-ns %))
                        (= "add" (:to-var %))
                        (= "money" (:alias %)))
                  post-calls))))

    (testing "classifies public, private, multi-arity, macro, defmulti, def-fn, and plain def accurately"
      (let [post (def-one "app.ledger/post-entry")]
        (is (= :defn (:kind post)))
        (is (true? (:callable? post)))
        (is (false? (:private? post)))
        (is (= ["[ledger entry]" "[ledger entry opts]"] (:arglists post)))
        (is (= "Post a balanced ledger entry." (:doc post)))
        (is (= {:line 7 :col 3 :end-line 7 :end-col 34} (:doc-location post)))
        (is (= 6 (get-in post [:location :line])))
        (is (= 1 (get-in post [:location :col])))
        (is (.startsWith ^String (:source post) "(defn post-entry"))
        (is (.endsWith ^String (:source post) ")))")))

      (let [priv1 (def-one "app.ledger/normalize-entry")
            priv2 (def-one "app.ledger/internal-helper")]
        (is (= :defn- (:kind priv1)))
        (is (true? (:private? priv1)))
        (is (true? (:callable? priv1)))
        (is (= :defn (:kind priv2)))
        (is (true? (:private? priv2)))
        (is (true? (:callable? priv2))))

      (let [attr (def-one "app.ledger/attr-documented")
            meta-d (def-one "app.ledger/meta-documented")]
        (is (= "Documented via attr-map." (:doc attr)))
        (is (= 23 (get-in attr [:doc-location :line])))
        (is (= "Documented via symbol meta." (:doc meta-d)))
        (is (= 27 (get-in meta-d [:doc-location :line]))))

      (let [mac (def-one "app.ledger/with-ledger-tx")
            mm (def-one "app.ledger/apply-event")]
        (is (= :defmacro (:kind mac)))
        (is (true? (:callable? mac)))
        (is (= "Execute body within a ledger transaction." (:doc mac)))
        (is (= :defmulti (:kind mm)))
        (is (true? (:callable? mm)))
        (is (= "Dispatch ledger event by type." (:doc mm))))

      (let [fee (def-one "app.ledger/calculate-fee")
            qinc (def-one "app.ledger/quick-inc")
            curr (def-one "app.ledger/default-currency")
            maxe (def-one "app.ledger/max-entries")]
        (is (= :def-fn (:kind fee)))
        (is (true? (:callable? fee)))
        (is (= ["[amount]" "[amount rate]"] (:arglists fee)))
        (is (= "Calculate posting fee." (:doc fee)))
        (is (= :def-fn (:kind qinc)))
        (is (true? (:callable? qinc)))
        (is (= :def (:kind curr)))
        (is (false? (:callable? curr)))
        (is (nil? (:doc curr)) "String value in 2-arg (def default-currency \"USD\") must not be mistaken for a docstring")
        (is (= :def (:kind maxe)))
        (is (false? (:callable? maxe)))))

    (testing "deduplicates shared .cljc defn and preserves distinct reader-conditional definitions"
      (let [shared (def-one "app.cross/shared-fn")
            plats (get defs-by-sym "app.cross/platform-id")]
        (is (= #{:clj :cljs} (:langs shared)))
        (is (= 2 (count plats)))
        (is (= [#{:clj} #{:cljs}] (mapv :langs plats)))
        (is (= ["JVM id." "JS id."] (mapv :doc plats)))))))

(deftest custom-macro-lint-as-test
  (testing "honors project .clj-kondo/config.edn :lint-as for custom defn-like macros"
    (let [tmp (fs/create-temp-dir {:prefix "solon-lint-as-"})]
      (try
        (fs/create-dirs (fs/path tmp ".clj-kondo"))
        (spit (str (fs/path tmp ".clj-kondo" "config.edn"))
              (pr-str {:lint-as {'app.macros/defservice 'clojure.core/defn}}))
        (let [src (str "(ns app.svc (:require [app.macros :refer [defservice]]))\n"
                       "(defservice create-order\n"
                       "  \"Create an order.\"\n"
                       "  [ctx req]\n"
                       "  [ctx req])\n")
              facts (clj-ext/extract-clojure-facts
                     {:root (str tmp)
                      :files [{:path "src/app/svc.clj" :content src}]})
              svc (first (:definitions facts))]
          (is (= 1 (count (:definitions facts))))
          (is (= "app.svc/create-order" (:symbol svc)))
          (is (= :custom-defn (:kind svc)))
          (is (true? (:callable? svc)))
          (is (false? (:private? svc)))
          (is (= "Create an order." (:doc svc)))
          (is (= 3 (get-in svc [:doc-location :line]))))
        (finally
          (fs/delete-tree tmp))))))

(deftest parse-error-and-missing-binary-test
  (testing "syntax error in one file records :solon/parse-error without aborting valid sibling files"
    (let [facts (clj-ext/extract-clojure-facts
                 {:files [{:path "src/app/broken.clj" :content "(ns app.broken)\n(defn oops [x\n"}
                          {:path "src/app/ok.clj" :content "(ns app.ok)\n(defn fine [x] x)\n"}]})]
      (is (= 1 (count (:errors facts))))
      (is (= :solon/parse-error (get-in facts [:errors 0 :type])))
      (is (= "src/app/broken.clj" (get-in facts [:errors 0 :path])))
      (is (= ["app.ok/fine"] (mapv :symbol (:definitions facts))))))

  (testing "missing clj-kondo binary throws structured :solon/extractor-error"
    (let [ex (try
               (clj-ext/extract-clojure-facts
                {:files [{:path "src/app/ok.clj" :content "(ns app.ok) (defn f [x] x)"}]
                 :kondo-bin "definitely-missing-clj-kondo-binary-xyz"})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/extractor-error (:type (ex-data ex))))))

  (testing "injected :kondo-runner bypasses subprocess execution"
    (let [called? (atom false)
          facts (clj-ext/extract-clojure-facts
                 {:files [{:path "src/app/ok.clj" :content "(ns app.ok)\n(defn f [x] x)\n"}]
                  :kondo-runner (fn [{:keys [lint]}]
                                  (reset! called? true)
                                  {:analysis {:namespace-definitions
                                              [{:filename (str (first lint) "/src/app/ok.clj")
                                                :name 'app.ok :row 1 :col 1 :end-row 1 :end-col 12}]
                                              :namespace-usages []
                                              :var-definitions
                                              [{:filename (str (first lint) "/src/app/ok.clj")
                                                :ns 'app.ok :name 'f :defined-by 'clojure.core/defn
                                                :arglist-strs ["[x]"]
                                                :row 2 :col 1 :end-row 2 :end-col 15}]
                                              :var-usages []}
                                   :findings []})})]
      (is (true? @called?))
      (is (= ["app.ok/f"] (mapv :symbol (:definitions facts)))))))
