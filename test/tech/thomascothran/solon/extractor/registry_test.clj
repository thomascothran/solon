(ns tech.thomascothran.solon.extractor.registry-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.extractor.registry :as registry]))

(deftest extract-code-facts-dispatch-test
  (let [rules [{:id :fns
                :files ["src/**"]
                :scope :public-fn}]]

    (testing "pure Clojure files only invoke the :clojure extractor (never :js-ts)"
      (let [calls (atom [])
            res (registry/extract-code-facts
                 {:rules rules
                  :source-files [{:path "src/app/core.clj" :content "(ns app.core)"}]
                  :root "."
                  :extractors {:clojure (fn [opts]
                                          (swap! calls conj [:clojure (mapv :path (:files opts))])
                                          {:namespaces [{:path "src/app/core.clj" :ns "app.core" :langs #{:clj}}]
                                           :requires []
                                           :definitions []
                                           :var-usages []
                                           :errors []})
                               :js-ts (fn [_]
                                        (swap! calls conj [:js-ts])
                                        (throw (ex-info "Should not run js-ts extractor" {})))}})]
        (is (= [[:clojure ["src/app/core.clj"]]] @calls))
        (is (= ["app.core"] (mapv :ns (:namespaces res))))))

    (testing "pure JS/TS files only invoke the :js-ts extractor and forward snapshot/config opts"
      (let [captured (atom nil)
            res (registry/extract-code-facts
                 {:rules rules
                  :source-files [{:path "src/orders.ts" :content "export function run() {}"}]
                  :root "/repo"
                  :snapshot-paths ["src/orders.ts" "src/db.ts"]
                  :config-files {"tsconfig.json" "{}"}
                  :extractor-opts {:node-bin "/custom/node"}
                  :extractors {:clojure (fn [_]
                                          (throw (ex-info "Should not run clojure extractor" {})))
                               :js-ts (fn [opts]
                                        (reset! captured opts)
                                        {:namespaces [{:path "src/orders.ts" :ns "src/orders.ts" :langs #{:ts}}]
                                         :requires []
                                         :definitions []
                                         :var-usages []
                                         :errors []})}})]
        (is (= ["src/orders.ts"] (mapv :path (:files @captured))))
        (is (= ["src/orders.ts" "src/db.ts"] (:snapshot-paths @captured)))
        (is (= {"tsconfig.json" "{}"} (:config-files @captured)))
        (is (= "/custom/node" (:node-bin @captured)))
        (is (= ["src/orders.ts"] (mapv :ns (:namespaces res))))))

    (testing "mixed Clojure + Java + JS/TS repos invoke all active extractors deterministically and merge facts"
      (let [order (atom [])
            res (registry/extract-code-facts
                 {:rules rules
                  :source-files [{:path "src/orders.ts" :content "export function run() {}"}
                                 {:path "src/app/core.clj" :content "(ns app.core)"}
                                 {:path "src/main/java/com/acme/App.java" :content "package com.acme; public class App {}"}]
                  :root "."
                  :extractors {:clojure (fn [_]
                                          (swap! order conj :clojure)
                                          {:namespaces [{:path "src/app/core.clj" :ns "app.core" :langs #{:clj}}]
                                           :requires []
                                           :definitions []
                                           :var-usages []
                                           :errors []})
                               :java (fn [_]
                                       (swap! order conj :java)
                                       {:namespaces [{:path "src/main/java/com/acme/App.java" :ns "com.acme.App" :langs #{:java}}]
                                        :requires []
                                        :definitions []
                                        :var-usages []
                                        :errors []})
                               :js-ts (fn [_]
                                        (swap! order conj :js-ts)
                                        {:namespaces [{:path "src/orders.ts" :ns "src/orders.ts" :langs #{:ts}}]
                                         :requires []
                                         :definitions []
                                         :var-usages []
                                         :errors []})}})]
        (is (= [:clojure :java :js-ts] @order))
        (is (= ["app.core" "com.acme.App" "src/orders.ts"] (mapv :ns (:namespaces res))))))

    (testing "returns empty code facts when no supported files match"
      (let [res (registry/extract-code-facts
                 {:rules rules
                  :source-files [{:path "README.md" :content "# hi"}]
                  :root "."
                  :extractors {:clojure (fn [_] (throw (ex-info "Unexpected" {})))
                               :js-ts   (fn [_] (throw (ex-info "Unexpected" {})))}})]
        (is (= {:namespaces [] :requires [] :definitions [] :var-usages [] :errors []}
               res))))))
