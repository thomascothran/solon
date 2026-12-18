(ns tech.thomascothran.solon.core.facts-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.facts :as facts]))

(deftest clojure-file-and-capabilities-test
  (testing "clojure-file? recognizes Clojure extensions and ignores others"
    (is (true? (facts/clojure-file? "src/app/ledger.clj")))
    (is (true? (facts/clojure-file? "src/app/ui.cljs")))
    (is (true? (facts/clojure-file? "src/app/shared.cljc")))
    (is (true? (facts/clojure-file? "scripts/check.bb")))
    (is (false? (facts/clojure-file? "solon.edn")))
    (is (false? (facts/clojure-file? "README.md")))
    (is (false? (facts/clojure-file? "src/app/index.js"))))

  (testing "required-capabilities omits Clojure capabilities for pure :file configs"
    (let [caps (facts/required-capabilities
                {:rules [{:id :r1 :scope :file :files ["src/**"]}]})]
      (is (= #{:file/contents} caps))
      (is (false? (facts/clojure-capabilities? caps)))))

  (testing "required-capabilities adds :clojure/symbols for symbol scopes and preserves explicit capabilities"
    (doseq [sc [:public-fn :fn :docstring]]
      (let [caps (facts/required-capabilities
                  {:rules [{:id :r1 :scope sc :files ["src/**"]}]})]
        (is (= #{:file/contents :clojure/symbols} caps))
        (is (true? (facts/clojure-capabilities? caps)))))
    (let [caps (facts/required-capabilities
                {:rules [{:id :r1 :scope :file :files ["src/**"] :capabilities #{:clojure/requires}}]})]
      (is (= #{:file/contents :clojure/requires} caps))
      (is (true? (facts/clojure-capabilities? caps))))
    (let [caps (facts/required-capabilities
                {:rules [{:id :r1 :scope :fn :files ["src/a/b/**"] :calls ["foo.bar/baz"]}]})]
      (is (= #{:file/contents :clojure/symbols :clojure/var-usages} caps))
      (is (true? (facts/clojure-capabilities? caps)))
      (is (false? (facts/graph-capabilities? caps)))))

  (testing "select-clojure-files only returns matched Clojure files"
    (let [rules [{:id :doc :scope :docstring :files ["src/**"]}
                 {:id :plain :scope :file :files ["docs/**"]}]
          files [{:path "src/app/a.clj" :content "(ns app.a)"}
                 {:path "src/app/data.edn" :content "{:a 1}"}
                 {:path "docs/guide.clj" :content "(ns guide)"}
                 {:path "docs/readme.md" :content "# hi"}]]
      (is (= ["src/app/a.clj"]
             (mapv :path (facts/select-clojure-files rules files)))))))

(deftest slice-source-test
  (let [content (str "(ns app.demo)\n"
                     "(defn add\n"
                     "  \"Adds two numbers.\"\n"
                     "  [a b]\n"
                     "  (+ a b))\n")]
    (testing "single-line slice uses 1-based inclusive :col and exclusive :end-col"
      (is (= "\"Adds two numbers.\""
             (facts/slice-source content {:line 3 :col 3 :end-line 3 :end-col 22}))))
    (testing "multi-line slice extracts exact defining form"
      (is (= "(defn add\n  \"Adds two numbers.\"\n  [a b]\n  (+ a b))"
             (facts/slice-source content {:line 2 :col 1 :end-line 5 :end-col 11}))))
    (testing "handles CRLF line endings cleanly"
      (is (= "(defn x [] 1)"
             (facts/slice-source "(ns a)\r\n(defn x [] 1)\r\n"
                                 {:line 2 :col 1 :end-line 2 :end-col 14}))))
    (testing "returns nil on invalid or out-of-range bounds"
      (is (nil? (facts/slice-source content {:line 0 :col 1 :end-line 1 :end-col 5})))
      (is (nil? (facts/slice-source content {:line 99 :col 1 :end-line 100 :end-col 5})))
      (is (nil? (facts/slice-source content nil))))))

(deftest normalize-clojure-analysis-test
  (testing "deduplicates .cljc dual-dialect entries at identical locations while keeping distinct reader-conditional branches"
    (let [cljc-src (str "(ns app.cross \"Cross.\")\n"
                        "(defn shared [x] x)\n"
                        "#?(:clj (defn plat [x] :jvm)\n"
                        "   :cljs (defn plat [x] :js))\n")
          norm (facts/normalize-clojure-analysis
                {:files [{:path "src/app/cross.cljc" :content cljc-src}]
                 :analysis
                 {:namespace-definitions
                  [{:path "src/app/cross.cljc" :name 'app.cross :doc "Cross." :lang :clj
                    :row 1 :col 1 :end-row 1 :end-col 24}
                   {:path "src/app/cross.cljc" :name 'app.cross :doc "Cross." :lang :cljs
                    :row 1 :col 1 :end-row 1 :end-col 24}]
                  :namespace-usages []
                  :var-definitions
                  [{:path "src/app/cross.cljc" :ns 'app.cross :name 'shared :lang :clj
                    :defined-by 'clojure.core/defn :arglist-strs ["[x]"]
                    :row 2 :col 1 :end-row 2 :end-col 20}
                   {:path "src/app/cross.cljc" :ns 'app.cross :name 'shared :lang :cljs
                    :defined-by 'cljs.core/defn :arglist-strs ["[x]"]
                    :row 2 :col 1 :end-row 2 :end-col 20}
                   {:path "src/app/cross.cljc" :ns 'app.cross :name 'plat :lang :clj
                    :defined-by 'clojure.core/defn :arglist-strs ["[x]"]
                    :row 3 :col 9 :end-row 3 :end-col 29}
                   {:path "src/app/cross.cljc" :ns 'app.cross :name 'plat :lang :cljs
                    :defined-by 'cljs.core/defn :arglist-strs ["[x]"]
                    :row 4 :col 10 :end-row 4 :end-col 29}]
                  :var-usages []}
                 :ast-by-path
                 {"src/app/cross.cljc"
                  {:namespaces {[1 1] {:name "app.cross"
                                       :doc "Cross."
                                       :doc-location {:line 1 :col 15 :end-line 1 :end-col 23}}}
                   :definitions {}}}
                 :kondo-findings []})]
      (is (= 1 (count (:namespaces norm))))
      (is (= #{:clj :cljs} (:langs (first (:namespaces norm)))))
      (is (= {:line 1 :col 15 :end-line 1 :end-col 23}
             (:doc-location (first (:namespaces norm)))))
      (is (= 3 (count (:definitions norm))))
      (let [[shared plat-clj plat-cljs] (:definitions norm)]
        (is (= "app.cross/shared" (:symbol shared)))
        (is (= #{:clj :cljs} (:langs shared)))
        (is (= "(defn shared [x] x)" (:source shared)))
        (is (= "app.cross/plat" (:symbol plat-clj)))
        (is (= #{:clj} (:langs plat-clj)))
        (is (= 3 (get-in plat-clj [:location :line])))
        (is (= "app.cross/plat" (:symbol plat-cljs)))
        (is (= #{:cljs} (:langs plat-cljs)))
        (is (= 4 (get-in plat-cljs [:location :line]))))))

  (testing "classifies custom lint-as macros, def-fn, defn-, and excludes parse-error files"
    (let [src "(ns app.m)\n(defservice handle [req] req)\n(def f (fn [x] x))\n(def k 1)\n"
          norm (facts/normalize-clojure-analysis
                {:files [{:path "src/app/m.clj" :content src}
                         {:path "src/app/bad.clj" :content "(defn bad ["}]
                 :analysis
                 {:namespace-definitions [{:path "src/app/m.clj" :name 'app.m :row 1 :col 1 :end-row 1 :end-col 11}]
                  :namespace-usages []
                  :var-definitions
                  [{:path "src/app/m.clj" :ns 'app.m :name 'handle
                    :defined-by 'my.macros/defservice
                    :defined-by->lint-as 'clojure.core/defn
                    :arglist-strs ["[req]"]
                    :row 2 :col 1 :end-row 2 :end-col 30}
                   {:path "src/app/m.clj" :ns 'app.m :name 'f
                    :defined-by 'clojure.core/def
                    :row 3 :col 1 :end-row 3 :end-col 19}
                   {:path "src/app/m.clj" :ns 'app.m :name 'k
                    :defined-by 'clojure.core/def
                    :row 4 :col 1 :end-row 4 :end-col 10}
                   {:path "src/app/bad.clj" :ns 'app.bad :name 'bad
                    :defined-by 'clojure.core/defn
                    :row 1 :col 1 :end-row 1 :end-col 11}]
                  :var-usages []}
                 :ast-by-path
                 {"src/app/m.clj" {:namespaces {}
                                   :definitions {[3 1] {:name "f" :fn-def? true :arglists ["[x]"]}}}
                  "src/app/bad.clj" {:error {:type :solon/parse-error
                                             :path "src/app/bad.clj"
                                             :message "EOF while reading"
                                             :location {:line 1 :col 11}}}}
                 :kondo-findings []})]
      (is (= 1 (count (:errors norm))))
      (is (= "src/app/bad.clj" (get-in norm [:errors 0 :path])))
      (is (= [:custom-defn :def-fn :def] (mapv :kind (:definitions norm))))
      (is (= [true true false] (mapv :callable? (:definitions norm))))
      (is (= ["[x]"] (:arglists (second (:definitions norm))))))))

(deftest resolve-rule-units-test
  (let [facts-map
        {:files [{:path "src/app/ledger.clj" :content "(ns app.ledger) ..."}
                 {:path "src/app/cross.cljc" :content "(ns app.cross) ..."}
                 {:path "src/app/broken.clj" :content "(defn broken ["}
                 {:path "src/app/config.edn" :content "{:a 1}"}]
         :contexts {}
         :clojure
         {:namespaces
          [{:path "src/app/ledger.clj" :ns "app.ledger" :doc "Ledger ns."
            :langs #{:clj}
            :location {:line 1 :col 1 :end-line 2 :end-col 20}
            :doc-location {:line 2 :col 3 :end-line 2 :end-col 15}}]
          :definitions
          [{:path "src/app/ledger.clj" :ns "app.ledger" :name "post-entry"
            :symbol "app.ledger/post-entry" :kind :defn :private? false :callable? true
            :arglists ["[ledger entry]"] :doc "Posts entry."
            :source "(defn post-entry \"Posts entry.\" [ledger entry] entry)"
            :langs #{:clj}
            :location {:line 4 :col 1 :end-line 6 :end-col 20}
            :doc-location {:line 5 :col 3 :end-line 5 :end-col 17}}
           {:path "src/app/ledger.clj" :ns "app.ledger" :name "undocumented"
            :symbol "app.ledger/undocumented" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn undocumented [x] x)"
            :langs #{:clj}
            :location {:line 8 :col 1 :end-line 8 :end-col 26}
            :doc-location nil}
           {:path "src/app/ledger.clj" :ns "app.ledger" :name "secret"
            :symbol "app.ledger/secret" :kind :defn- :private? true :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn- secret [x] x)"
            :langs #{:clj}
            :location {:line 10 :col 1 :end-line 10 :end-col 21}
            :doc-location nil}
           {:path "src/app/ledger.clj" :ns "app.ledger" :name "const-val"
            :symbol "app.ledger/const-val" :kind :def :private? false :callable? false
            :doc nil :source "(def const-val 42)" :langs #{:clj}
            :location {:line 12 :col 1 :end-line 12 :end-col 19}
            :doc-location nil}
           {:path "src/app/cross.cljc" :ns "app.cross" :name "plat"
            :symbol "app.cross/plat" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil :source "(defn plat [x] :jvm)" :langs #{:clj}
            :location {:line 3 :col 9 :end-line 3 :end-col 29}
            :doc-location nil}
           {:path "src/app/cross.cljc" :ns "app.cross" :name "plat"
            :symbol "app.cross/plat" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil :source "(defn plat [x] :js)" :langs #{:cljs}
            :location {:line 4 :col 10 :end-line 4 :end-col 29}
            :doc-location nil}]
          :errors
          [{:type :solon/parse-error :path "src/app/broken.clj"
            :message "Unexpected EOF" :location {:line 1 :col 14}}]}}]
    (testing ":public-fn excludes private fns, non-callable defs, and non-Clojure files; emits parse-error unit for broken file; disambiguates duplicate .cljc symbols"
      (let [units (facts/resolve-rule-units
                   [{:id :pub :scope :public-fn :files ["src/**"]}]
                   facts-map)]
        (is (= [[:pub "src/app/broken.clj"]
                [:pub "src/app/cross.cljc" "app.cross/plat" 0]
                [:pub "src/app/cross.cljc" "app.cross/plat" 1]
                [:pub "src/app/ledger.clj" "app.ledger/post-entry"]
                [:pub "src/app/ledger.clj" "app.ledger/undocumented"]]
               (mapv :unit-id units)))
        (is (= :solon/parse-error (get-in (first units) [:extraction-error :type])))
        (is (= {:line 1 :col 14} (get-in (first units) [:target :location])))))

    (testing ":fn includes private callables but still excludes non-callable defs"
      (let [units (facts/resolve-rule-units
                   [{:id :all-fn :scope :fn :files ["src/app/ledger.clj"]}]
                   facts-map)]
        (is (= ["app.ledger/post-entry" "app.ledger/undocumented" "app.ledger/secret"]
               (mapv #(get-in % [:target :symbol]) units)))))

    (testing ":docstring includes ns and public callables, anchors present docs at doc-location and missing docs at form location"
      (let [units (facts/resolve-rule-units
                   [{:id :docs :scope :docstring :files ["src/app/ledger.clj"]}]
                   facts-map)]
        (is (= ["app.ledger" "app.ledger/post-entry" "app.ledger/undocumented"]
               (mapv #(get-in % [:target :symbol]) units)))
        (is (= [:ns :defn :defn]
               (mapv #(get-in % [:target :kind]) units)))
        (is (= [false false true]
               (mapv #(get-in % [:target :missing-docstring?]) units)))
        (is (= ["Ledger ns." "Posts entry." ""]
               (mapv :content units)))
        (is (= [{:line 2 :col 3 :end-line 2 :end-col 15}
                {:line 5 :col 3 :end-line 5 :end-col 17}
                {:line 8 :col 1 :end-line 8 :end-col 26}]
               (mapv #(get-in % [:target :location]) units)))))))

(deftest resolve-rule-units-with-calls-filter-test
  (let [facts-map
        {:files [{:path "src/a/b/core.clj" :content "(ns a.b.core) ..."}
                 {:path "src/a/b/cross.cljc" :content "(ns a.b.cross) ..."}
                 {:path "src/a/b/broken.clj" :content "(defn broken ["}
                 {:path "src/other/outside.clj" :content "(ns other.outside) ..."}]
         :contexts {}
         :clojure
         {:namespaces
          [{:path "src/a/b/core.clj" :ns "a.b.core" :doc "Core ns."
            :langs #{:clj}
            :location {:line 1 :col 1 :end-line 2 :end-col 20}
            :doc-location {:line 2 :col 3 :end-line 2 :end-col 13}}]
          :definitions
          [{:path "src/a/b/core.clj" :ns "a.b.core" :name "calls-baz"
            :symbol "a.b.core/calls-baz" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc "Calls baz."
            :source "(defn calls-baz \"Calls baz.\" [x] (fb/baz x))"
            :langs #{:clj}
            :location {:line 4 :col 1 :end-line 5 :end-col 30}
            :doc-location {:line 4 :col 17 :end-line 4 :end-col 29}}
           {:path "src/a/b/core.clj" :ns "a.b.core" :name "calls-qux"
            :symbol "a.b.core/calls-qux" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn calls-qux [x] (fb/qux! x))"
            :langs #{:clj}
            :location {:line 7 :col 1 :end-line 7 :end-col 33}
            :doc-location nil}
           {:path "src/a/b/core.clj" :ns "a.b.core" :name "priv-baz"
            :symbol "a.b.core/priv-baz" :kind :defn- :private? true :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn- priv-baz [x] (fb/baz x))"
            :langs #{:clj}
            :location {:line 9 :col 1 :end-line 9 :end-col 32}
            :doc-location nil}
           {:path "src/a/b/core.clj" :ns "a.b.core" :name "pure-fn"
            :symbol "a.b.core/pure-fn" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc "Pure."
            :source "(defn pure-fn \"Pure.\" [x] (inc x))"
            :langs #{:clj}
            :location {:line 11 :col 1 :end-line 11 :end-col 35}
            :doc-location {:line 11 :col 15 :end-line 11 :end-col 22}}
           ;; Dual .cljc branches with the same symbol name; only :clj branch calls foo.bar/baz
           {:path "src/a/b/cross.cljc" :ns "a.b.cross" :name "plat"
            :symbol "a.b.cross/plat" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn plat [x] (fb/baz x))"
            :langs #{:clj}
            :location {:line 3 :col 9 :end-line 3 :end-col 35}
            :doc-location nil}
           {:path "src/a/b/cross.cljc" :ns "a.b.cross" :name "plat"
            :symbol "a.b.cross/plat" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn plat [x] x)"
            :langs #{:cljs}
            :location {:line 4 :col 10 :end-line 4 :end-col 27}
            :doc-location nil}
           ;; Calling function outside src/a/b/**
           {:path "src/other/outside.clj" :ns "other.outside" :name "outside-caller"
            :symbol "other.outside/outside-caller" :kind :defn :private? false :callable? true
            :arglists ["[x]"] :doc nil
            :source "(defn outside-caller [x] (fb/baz x))"
            :langs #{:clj}
            :location {:line 3 :col 1 :end-line 3 :end-col 37}
            :doc-location nil}]
          :var-usages
          [;; Top-level :refer usage (no :from-var) must not match any function
           {:path "src/a/b/core.clj" :from-ns "a.b.core"
            :to-ns "foo.bar" :to-var "baz" :langs #{:clj}
            :location {:line 1 :col 30 :end-line 1 :end-col 33}}
           {:path "src/a/b/core.clj" :from-ns "a.b.core" :from-var "calls-baz"
            :to-ns "foo.bar" :to-var "baz" :langs #{:clj}
            :location {:line 5 :col 10 :end-line 5 :end-col 20}}
           {:path "src/a/b/core.clj" :from-ns "a.b.core" :from-var "calls-qux"
            :to-ns "foo.bar" :to-var "qux!" :langs #{:clj}
            :location {:line 7 :col 21 :end-line 7 :end-col 31}}
           {:path "src/a/b/core.clj" :from-ns "a.b.core" :from-var "priv-baz"
            :to-ns "foo.bar" :to-var "baz" :langs #{:clj}
            :location {:line 9 :col 21 :end-line 9 :end-col 30}}
           {:path "src/a/b/core.clj" :from-ns "a.b.core" :from-var "pure-fn"
            :to-ns "clojure.core" :to-var "inc" :langs #{:clj}
            :location {:line 11 :col 27 :end-line 11 :end-col 33}}
           {:path "src/a/b/cross.cljc" :from-ns "a.b.cross" :from-var "plat"
            :to-ns "foo.bar" :to-var "baz" :langs #{:clj}
            :location {:line 3 :col 24 :end-line 3 :end-col 34}}
           {:path "src/other/outside.clj" :from-ns "other.outside" :from-var "outside-caller"
            :to-ns "foo.bar" :to-var "baz" :langs #{:clj}
            :location {:line 3 :col 26 :end-line 3 :end-col 35}}]
          :errors
          [{:type :solon/parse-error :path "src/a/b/broken.clj"
            :message "Unexpected EOF" :location {:line 1 :col 14}}]}}]
    (testing ":fn with exact :calls selects public + private callers in matched files, disambiguates .cljc branches, and preserves parse-error units"
      (let [units (facts/resolve-rule-units
                   [{:id :baz-callers :scope :fn :files ["src/a/b/**"] :calls ["foo.bar/baz"]}]
                   facts-map)]
        (is (= [[:baz-callers "src/a/b/broken.clj"]
                [:baz-callers "src/a/b/core.clj" "a.b.core/calls-baz"]
                [:baz-callers "src/a/b/core.clj" "a.b.core/priv-baz"]
                [:baz-callers "src/a/b/cross.cljc" "a.b.cross/plat"]]
               (mapv :unit-id units)))
        (is (= "(defn plat [x] (fb/baz x))" (:content (last units))))))

    (testing ":public-fn with glob and multiple :calls uses OR semantics and excludes private callers"
      (let [units (facts/resolve-rule-units
                   [{:id :baz-or-bang :scope :public-fn :files ["src/a/b/core.clj"]
                     :calls ["foo.bar/baz" "foo.bar/*!"]}]
                   facts-map)]
        (is (= ["a.b.core/calls-baz" "a.b.core/calls-qux"]
               (mapv #(get-in % [:target :symbol]) units)))))

    (testing ":docstring with :calls excludes ns docstrings and selects only matching public functions"
      (let [units (facts/resolve-rule-units
                   [{:id :doc-callers :scope :docstring :files ["src/a/b/core.clj"]
                     :calls ["foo.bar/baz"]}]
                   facts-map)]
        (is (= ["a.b.core/calls-baz"]
               (mapv #(get-in % [:target :symbol]) units)))
        (is (= ["Calls baz."]
               (mapv :content units)))))

    (testing ":calls composes with :changed-lines hunk filtering"
      (let [units (facts/resolve-rule-units
                   [{:id :baz-diff :scope :fn :files ["src/a/b/core.clj"]
                     :calls ["foo.bar/baz"]}]
                   (assoc facts-map :changed-lines {"src/a/b/core.clj" [[9 9]]}))]
        (is (= ["a.b.core/priv-baz"]
               (mapv #(get-in % [:target :symbol]) units)))))

    (testing ":names filters definitions by bare or qualified glob, composes with :calls, and excludes ns docstrings"
      (let [fn-units (facts/resolve-rule-units
                      [{:id :by-name :scope :fn :files ["src/a/b/core.clj"]
                        :names ["*-baz"]}]
                      facts-map)
            pub-units (facts/resolve-rule-units
                       [{:id :by-name-pub :scope :public-fn :files ["src/a/b/core.clj"]
                         :names ["**/calls-*"]}]
                       facts-map)
            both-units (facts/resolve-rule-units
                        [{:id :by-name-and-call :scope :fn :files ["src/a/b/core.clj"]
                          :names ["calls-*"]
                          :calls ["foo.bar/qux!"]}]
                        facts-map)
            doc-units (facts/resolve-rule-units
                       [{:id :doc-by-name :scope :docstring :files ["src/a/b/core.clj"]
                         :names ["calls-baz"]}]
                       facts-map)]
        (is (= ["a.b.core/calls-baz" "a.b.core/priv-baz"]
               (mapv #(get-in % [:target :symbol]) fn-units)))
        (is (= ["a.b.core/calls-baz" "a.b.core/calls-qux"]
               (mapv #(get-in % [:target :symbol]) pub-units)))
        (is (= ["a.b.core/calls-qux"]
               (mapv #(get-in % [:target :symbol]) both-units)))
        (is (= ["a.b.core/calls-baz"]
               (mapv #(get-in % [:target :symbol]) doc-units)))
        (is (= ["Calls baz."] (mapv :content doc-units))))))

  (testing "Capabilities for :names and :forbid-patterns remain minimal"
    (is (= #{:file/contents}
           (facts/required-capabilities
            {:rules [{:id :r1 :scope :file :files ["docs/**/*.md"]
                      :check {:type :forbid-patterns :forbid ["TODO"]}}]})))
    (is (= #{:file/contents :clojure/symbols}
           (facts/required-capabilities
            {:rules [{:id :r2 :scope :fn :files ["src/**/*.clj"] :names ["**/make-bthreads"]}]})))
    (is (= #{:file/contents :clojure/symbols}
           (facts/required-capabilities
            {:rules [{:id :r3 :scope :docstring :files ["src/**/*.clj"]
                      :check {:type :forbid-patterns :forbid ["TODO"]}}]})))
    (is (= #{:file/contents :clojure/symbols :clojure/var-usages}
           (facts/required-capabilities
            {:rules [{:id :r4 :scope :fn :files ["src/**/*.clj"]
                      :names ["*-handler*"]
                      :calls ["next.jdbc/execute!"]
                      :check {:type :forbid-patterns :forbid ["\\(throw\\b"]}}]})))))

(deftest normalize-ts-analysis-and-unit-expansion-test
  (testing "js-ts-file? and supported-code-file? recognize all JS/TS extensions"
    (doseq [p ["src/a.js" "src/a.jsx" "src/a.mjs" "src/a.cjs"
               "src/a.ts" "src/a.tsx" "src/a.mts" "src/a.cts"]]
      (is (true? (facts/js-ts-file? p)))
      (is (true? (facts/supported-code-file? p))))
    (is (false? (facts/js-ts-file? "src/a.clj")))
    (is (false? (facts/js-ts-file? "docs/readme.md")))
    (is (true? (facts/supported-code-file? "src/a.clj"))))

  (testing "normalize-ts-analysis slices source, excludes broken files, and resolves :public-fn/:fn/:docstring/:names/:calls"
    (let [orders-src (str "/** @file Orders service. */\n"
                          "import { execute as runSql } from \"../infra/db\";\n"
                          "/** Loads an order. */\n"
                          "export function loadOrder(id: string) {\n"
                          "  return runSql(id);\n"
                          "}\n"
                          "function helper(x: string) { return x; }\n")
          ts-facts (facts/normalize-ts-analysis
                    {:files [{:path "src/service/orders.ts" :content orders-src}
                             {:path "src/broken.ts" :content "export function broken("}]
                     :analysis {:namespaces [{:path "src/service/orders.ts"
                                              :ns "src/service/orders.ts"
                                              :doc "@file Orders service."
                                              :lang "ts"
                                              :location {:line 1 :col 1 :end-line 7 :end-col 41}
                                              :doc-location {:line 1 :col 1 :end-line 1 :end-col 29}}]
                                :requires [{:path "src/service/orders.ts"
                                            :from "src/service/orders.ts"
                                            :to "src/infra/db.ts"
                                            :lang "ts"
                                            :location {:line 2 :col 1 :end-line 2 :end-col 49}}]
                                :definitions [{:path "src/service/orders.ts"
                                               :ns "src/service/orders.ts"
                                               :name "loadOrder"
                                               :symbol "src/service/orders.ts#loadOrder"
                                               :kind "function"
                                               :private? false
                                               :callable? true
                                               :doc "Loads an order."
                                               :arglists ["(id: string)"]
                                               :lang "ts"
                                               :location {:line 4 :col 1 :end-line 6 :end-col 2}
                                               :doc-location {:line 3 :col 1 :end-line 3 :end-col 24}}
                                              {:path "src/service/orders.ts"
                                               :ns "src/service/orders.ts"
                                               :name "helper"
                                               :symbol "src/service/orders.ts#helper"
                                               :kind "function"
                                               :private? true
                                               :callable? true
                                               :doc nil
                                               :lang "ts"
                                               :location {:line 7 :col 1 :end-line 7 :end-col 41}}]
                                :var-usages [{:path "src/service/orders.ts"
                                              :from-ns "src/service/orders.ts"
                                              :from-var "loadOrder"
                                              :to-ns "src/infra/db.ts"
                                              :to-var "execute"
                                              :alias "runSql"
                                              :lang "ts"
                                              :location {:line 5 :col 10 :end-line 5 :end-col 16}}]
                                :errors [{:path "src/broken.ts"
                                          :message "Unexpected EOF"
                                          :location {:line 1 :col 24}}]}})
          facts-map {:files [{:path "src/service/orders.ts" :content orders-src}
                             {:path "src/broken.ts" :content "export function broken("}]
                     :code ts-facts}]
      (is (= 1 (count (:errors ts-facts))))
      (is (= :solon/parse-error (get-in ts-facts [:errors 0 :type])))
      (is (= "export function loadOrder(id: string) {\n  return runSql(id);\n}"
             (get-in ts-facts [:definitions 0 :source])))

      (let [pub-units (facts/resolve-rule-units
                       [{:id :pub :scope :public-fn :files ["src/**/*.ts"]}]
                       facts-map)
            call-units (facts/resolve-rule-units
                        [{:id :db-calls :scope :fn :files ["src/**/*.ts"]
                          :calls ["src/infra/**#execute"]}]
                        facts-map)
            name-units (facts/resolve-rule-units
                        [{:id :by-name :scope :fn :files ["src/**/*.ts"]
                          :names ["load*"]}]
                        facts-map)
            doc-units (facts/resolve-rule-units
                       [{:id :docs :scope :docstring :files ["src/service/orders.ts"]}]
                       facts-map)]
        (is (= 2 (count pub-units)))
        (is (= :solon/parse-error (get-in pub-units [0 :extraction-error :type])))
        (is (= "src/service/orders.ts#loadOrder" (get-in pub-units [1 :target :symbol])))
        (is (= ["src/service/orders.ts#loadOrder"]
               (mapv #(get-in % [:target :symbol]) (remove :extraction-error call-units))))
        (is (= ["src/service/orders.ts#loadOrder"]
               (mapv #(get-in % [:target :symbol]) (remove :extraction-error name-units))))
        (is (= ["src/service/orders.ts" "src/service/orders.ts#loadOrder"]
               (mapv #(get-in % [:target :symbol]) doc-units)))
        (is (= ["@file Orders service." "Loads an order."]
               (mapv :content doc-units)))))))
