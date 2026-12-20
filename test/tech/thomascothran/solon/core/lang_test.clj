(ns tech.thomascothran.solon.core.lang-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.lang :as lang]))

(deftest default-registry-helpers-test
  (testing "language-for-path and lang-file? recognize Clojure and JS/TS extensions"
    (is (= :clojure (:id (lang/language-for-path "src/app/ledger.clj"))))
    (is (= :clojure (:id (lang/language-for-path "src/app/ui.cljs"))))
    (is (= :clojure (:id (lang/language-for-path "src/app/shared.cljc"))))
    (is (= :clojure (:id (lang/language-for-path "scripts/check.bb"))))
    (doseq [p ["src/a.js" "src/a.jsx" "src/a.mjs" "src/a.cjs"
               "src/a.ts" "src/a.tsx" "src/a.mts" "src/a.cts"]]
      (is (= :js-ts (:id (lang/language-for-path p))) (str "expected :js-ts for " p))
      (is (true? (lang/lang-file? :js-ts p)))
      (is (false? (lang/lang-file? :clojure p)))
      (is (true? (lang/supported-code-file? p))))
    (is (= :java (:id (lang/language-for-path "src/main/java/com/acme/OrderService.java"))))
    (is (true? (lang/lang-file? :java "src/main/java/com/acme/OrderService.java")))
    (is (false? (lang/lang-file? :clojure "src/main/java/com/acme/OrderService.java")))
    (is (true? (lang/supported-code-file? "src/main/java/com/acme/OrderService.java")))
    (is (nil? (lang/language-for-path "README.md")))
    (is (false? (lang/supported-code-file? "solon.edn")))
    (is (false? (lang/supported-code-file? "solon.json"))))

  (testing "default-dialect-for-path resolves dialect keywords per extension"
    (is (= :clj (lang/default-dialect-for-path "src/a.clj")))
    (is (= :cljs (lang/default-dialect-for-path "src/a.cljs")))
    (is (= :bb (lang/default-dialect-for-path "scripts/a.bb")))
    (is (= :clj (lang/default-dialect-for-path "src/a.cljc")))
    (is (= :tsx (lang/default-dialect-for-path "src/App.tsx")))
    (is (= :ts (lang/default-dialect-for-path "src/db.ts")))
    (is (= :mjs (lang/default-dialect-for-path "src/util.mjs")))
    (is (nil? (lang/default-dialect-for-path "README.md"))))

  (testing "symbol-separator and qualified-symbol choose '/' vs '#'"
    (is (= "/" (lang/symbol-separator "src/a.clj")))
    (is (= "/" (lang/symbol-separator :clj)))
    (is (= "/" (lang/symbol-separator #{:clj :cljs})))
    (is (= "#" (lang/symbol-separator "src/db.ts")))
    (is (= "#" (lang/symbol-separator :ts)))
    (is (= "#" (lang/symbol-separator :js-ts)))
    (is (= "#" (lang/symbol-separator #{:tsx})))
    (is (= "app.core/run" (lang/qualified-symbol "app.core" "run" :clojure)))
    (is (= "#" (lang/symbol-separator "src/main/java/com/acme/OrderService.java")))
    (is (= "#" (lang/symbol-separator :java)))
    (is (= "#" (lang/symbol-separator #{:java})))
    (is (= "src/db.ts#execute" (lang/qualified-symbol "src/db.ts" "execute" "src/db.ts")))
    (is (= "com.acme.OrderService#placeOrder"
           (lang/qualified-symbol "com.acme.OrderService" "placeOrder" :java))))

  (testing "barrel-subpath? recognizes top-level JS/TS index facades only"
    (is (true? (lang/barrel-subpath? "index.ts")))
    (is (true? (lang/barrel-subpath? "index.tsx")))
    (is (true? (lang/barrel-subpath? "index.js")))
    (is (true? (lang/barrel-subpath? "INDEX.MJS")))
    (is (false? (lang/barrel-subpath? "internal/index.ts")))
    (is (false? (lang/barrel-subpath? "core.clj")))
    (is (nil? (lang/barrel-subpath? nil))))

  (testing "docstring-col-offset returns 1 for Clojure and 0 for JS/TS"
    (is (= 1 (lang/docstring-col-offset "src/a.clj")))
    (is (= 1 (lang/docstring-col-offset "src/a.cljc")))
    (is (= 0 (lang/docstring-col-offset "src/a.ts")))
    (is (= 0 (lang/docstring-col-offset "src/main/java/com/acme/OrderService.java")))
    (is (= 0 (lang/docstring-col-offset "README.md"))))

  (testing "snapshot-config-files-for-paths and needs-snapshot-paths-for-paths?"
    (is (= [] (lang/snapshot-config-files-for-paths ["src/a.clj" "README.md"])))
    (is (false? (lang/needs-snapshot-paths-for-paths? ["src/a.clj"])))
    (is (= ["tsconfig.json" "jsconfig.json"]
           (lang/snapshot-config-files-for-paths ["src/a.ts" "src/b.clj"])))
    (is (true? (lang/needs-snapshot-paths-for-paths? ["src/a.ts"])))
    (is (true? (lang/needs-snapshot-paths-for-paths? ["src/main/java/com/acme/OrderService.java"])))
    (is (= [] (lang/snapshot-config-files-for-paths ["src/main/java/com/acme/OrderService.java"]))))

  (testing "extension-regex-alternation builds a regex matching every registered extension"
    (let [re (re-pattern (str "^.+\\.(?:" (lang/extension-regex-alternation) ")$"))]
      (doseq [ext (lang/supported-extensions)]
        (is (some? (re-matches re (str "src/mod" ext)))
            (str "expected alternation to match " ext)))
      (is (nil? (re-matches re "src/mod.md"))))))

(deftest custom-registry-extensibility-test
  (testing "adding a 3rd language descriptor works data-driven across all helpers"
    (let [custom-reg (assoc lang/languages
                            :python
                            {:id :python
                             :extensions #{".py"}
                             :langs #{:py}
                             :default-lang-by-ext {".py" :py}
                             :symbol-sep "#"
                             :barrel-filenames #{"__init__.py"}
                             :docstring-col-offset 3
                             :needs-snapshot-paths? true
                             :snapshot-config-files ["pyproject.toml"]})]
      (is (true? (lang/supported-code-file? custom-reg "pkg/orders.py")))
      (is (= :py (lang/default-dialect-for-path custom-reg "pkg/orders.py")))
      (is (= "pkg/orders.py#place_order"
             (lang/qualified-symbol custom-reg "pkg/orders.py" "place_order" :py)))
      (is (true? (lang/barrel-subpath? custom-reg "__init__.py")))
      (is (= 3 (lang/docstring-col-offset custom-reg "pkg/orders.py")))
      (is (= ["tsconfig.json" "jsconfig.json" "pyproject.toml"]
             (lang/snapshot-config-files-for-paths custom-reg ["src/a.ts" "pkg/orders.py"])))
      (is (some? (re-matches
                  (re-pattern (str "^.+\\.(?:" (lang/extension-regex-alternation custom-reg) ")$"))
                  "pkg/orders.py"))))))

(deftest select-files-by-lang-test
  (let [rules [{:id :domain-fns
                :files ["src/domain/**"]
                :scope :public-fn}
               {:id :readme-check
                :files ["README.md"]
                :scope :file}]
        files [{:path "src/domain/ledger.clj" :content "(ns domain.ledger)"}
               {:path "src/domain/orders.ts" :content "export function run() {}"}
               {:path "src/infra/db.ts" :content "export function query() {}"}
               {:path "README.md" :content "# Readme"}]]
    (testing "only matched files for code-capability rules are partitioned by lang-id"
      (let [by-lang (facts/select-files-by-lang rules files)]
        (is (= #{:clojure :js-ts} (set (keys by-lang))))
        (is (= ["src/domain/ledger.clj"] (mapv :path (:clojure by-lang))))
        (is (= ["src/domain/orders.ts"] (mapv :path (:js-ts by-lang))))))

    (testing ":include-all? true includes every supported code file across all languages"
      (let [by-lang (facts/select-files-by-lang rules files {:include-all? true})]
        (is (= ["src/domain/ledger.clj"] (mapv :path (:clojure by-lang))))
        (is (= ["src/domain/orders.ts" "src/infra/db.ts"]
               (mapv :path (:js-ts by-lang))))))))
