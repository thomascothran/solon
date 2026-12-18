(ns tech.thomascothran.solon.core.selector-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.core.selector :as selector]))

(deftest normalize-path-test
  (is (= "src/app/rules.clj" (selector/normalize-path "./src/app/rules.clj")))
  (is (= "src/app/rules.clj" (selector/normalize-path "/src/app/rules.clj")))
  (is (= "src/app/rules.clj" (selector/normalize-path "src\\app\\rules.clj"))))

(deftest gitignore-parsing-test
  (is (= ["target/" "*.log" "!important.log"]
         (selector/parse-gitignore-lines
           "# comment

  target/ 
*.log
!important.log
"))))

(deftest select-files-with-globs-and-negation-test
  (let [paths ["src/rules/tax.clj"
               "src/app/rules/pricing.clj"
               "src/app/rules/nested/discount.clj"
               "src/app/rules/pricing_test.clj"
               "src/app/rules/nested/discount_test.clj"
               "src/app/rules.clj"
               "src/app/other.clj"]]
    (testing "matches nested rules and negates *_test.clj"
      (is (= ["src/app/rules.clj"
              "src/app/rules/nested/discount.clj"
              "src/app/rules/pricing.clj"
              "src/rules/tax.clj"]
             (sort (selector/select-files ["src/**/rules/**.clj"
                                           "src/**/rules.clj"
                                           "!src/**/rules/**/*_test.clj"]
                                          paths)))))
    (testing "last match wins when re-including after negation"
      (is (= ["src/app/rules/pricing.clj"
              "src/app/rules/pricing_test.clj"]
             (sort (selector/select-files ["src/app/rules/*.clj"
                                           "!src/app/rules/*_test.clj"
                                           "src/app/rules/pricing_test.clj"]
                                          paths)))))))

(deftest ignore-patterns-test
  (let [ignores [".git/**" "target/" "node_modules" "*.log" "!keep.log"]]
    (is (true? (selector/ignored? ignores ".git/HEAD")))
    (is (true? (selector/ignored? ignores "target/classes/a.class")))
    (is (true? (selector/ignored? ignores "pkg/target/out.js")))
    (is (true? (selector/ignored? ignores "node_modules/foo/index.js")))
    (is (true? (selector/ignored? ignores "logs/debug.log")))
    (is (false? (selector/ignored? ignores "keep.log")))
    (is (false? (selector/ignored? ignores "src/app/core.clj")))))

(deftest ns-and-var-pattern-matching-test
  (testing "Namespace glob matching supports exact, *, intra-segment *, and **"
    (is (true? (selector/ns-matches-pattern? "foo.bar" "foo.bar")))
    (is (false? (selector/ns-matches-pattern? "foo.bar.baz" "foo.bar")))
    (is (true? (selector/ns-matches-pattern? "foo.bar.baz" "foo.bar.**")))
    (is (true? (selector/ns-matches-pattern? "foo.bar" "foo.bar.**")))
    (is (true? (selector/ns-matches-pattern? "app.infra.db" "app.infra.*")))
    (is (false? (selector/ns-matches-pattern? "app.infra.db.pool" "app.infra.*"))))

  (testing "Qualified var glob matching"
    (is (true? (selector/var-matches-pattern? "foo.bar/baz" "foo.bar/baz")))
    (is (false? (selector/var-matches-pattern? "foo.bar/qux" "foo.bar/baz")))
    (is (true? (selector/var-matches-pattern? "foo.bar/baz" "foo.bar/*")))
    (is (true? (selector/var-matches-pattern? "foo.bar.sub/baz!" "foo.bar.**/*!")))
    (is (true? (selector/var-matches-pattern? "foo.bar.sub/baz" "foo.bar.**")))
    (is (nil? (selector/var-matches-pattern? nil "foo.bar/baz")))
    (is (nil? (selector/var-matches-pattern? "foo.bar/baz" "   "))))

  (testing "Symbol name glob matching supports bare names and qualified ns/name globs"
    (is (true? (selector/symbol-matches-name-pattern? "app.domain.orders/make-bthreads" "make-bthreads")))
    (is (true? (selector/symbol-matches-name-pattern? "app.domain.orders/make-bthreads" "**/make-bthreads")))
    (is (true? (selector/symbol-matches-name-pattern? "app.domain.orders/make-bthreads" "app.domain.*/make-*")))
    (is (false? (selector/symbol-matches-name-pattern? "app.infra.db/make-bthreads" "app.domain.*/make-*")))
    (is (true? (selector/symbol-matches-name-pattern? "app.io/http-handler" "*-handler*")))
    (is (true? (selector/symbol-matches-name-pattern? "app.io/http-handler-v2" "**/*-handler*")))
    (is (false? (selector/symbol-matches-name-pattern? "app.io/helper" "*-handler*")))
    (is (true? (selector/symbol-matches-name-pattern? "app.io/foo" "app.io/*")))
    (is (true? (selector/symbol-matches-name-pattern? "make-bthreads" "make-bthreads")))
    (is (nil? (selector/symbol-matches-name-pattern? nil "make-bthreads")))
    (is (nil? (selector/symbol-matches-name-pattern? "app.io/foo" "   "))))

  (testing "JS/TS path/package module globs and '#' qualified symbol matching"
    (is (true? (selector/ns-matches-pattern? "src/infra/db.ts" "src/infra/**")))
    (is (true? (selector/ns-matches-pattern? "src/infra/sub/pool.ts" "src/infra/**")))
    (is (false? (selector/ns-matches-pattern? "src/domain/order.ts" "src/infra/**")))
    (is (true? (selector/ns-matches-pattern? "@prisma/client" "@prisma/**")))
    (is (true? (selector/ns-matches-pattern? "@prisma/client" "@prisma/client")))
    (is (true? (selector/ns-matches-pattern? "node:fs" "node:*")))
    (is (true? (selector/ns-matches-pattern? "node:fs/promises" "node:**")))
    (is (true? (selector/ns-matches-pattern? "node:fs/promises" "node:fs/**")))
    (is (false? (selector/ns-matches-pattern? "src/infra/db.ts" "next.jdbc.**")))
    (is (false? (selector/ns-matches-pattern? "next.jdbc.sql" "src/infra/**")))

    (is (true? (selector/var-matches-pattern? "src/infra/db.ts#execute" "src/infra/**#execute*")))
    (is (true? (selector/var-matches-pattern? "src/infra/db.ts#execute" "src/infra/**")))
    (is (true? (selector/var-matches-pattern? "@prisma/client#PrismaClient" "@prisma/client#PrismaClient")))
    (is (true? (selector/var-matches-pattern? "@prisma/client#PrismaClient" "@prisma/**#*")))
    (is (true? (selector/var-matches-pattern? "@prisma/client#PrismaClient" "@prisma/client")))
    (is (true? (selector/var-matches-pattern? "node:fs#readFileSync" "node:fs#*")))
    (is (true? (selector/var-matches-pattern? "src/service/orders.ts#OrderService.#secret" "src/service/**#OrderService.*")))
    (is (false? (selector/var-matches-pattern? "src/infra/db.ts#execute" "next.jdbc/execute!")))

    (is (true? (selector/symbol-matches-name-pattern? "src/infra/db.ts#execute" "execute")))
    (is (true? (selector/symbol-matches-name-pattern? "src/handlers/auth.ts#loginHandler" "*Handler")))
    (is (true? (selector/symbol-matches-name-pattern? "src/handlers/auth.ts#loginHandler" "src/handlers/**#*Handler")))
    (is (true? (selector/symbol-matches-name-pattern? "src/service/orders.ts#OrderService.placeOrder" "*.placeOrder")))
    (is (true? (selector/symbol-matches-name-pattern? "src/service/orders.ts#OrderService.placeOrder" "OrderService.*")))
    (is (false? (selector/symbol-matches-name-pattern? "src/service/orders.ts#OrderService.placeOrder" "src/handlers/**#*")))))
