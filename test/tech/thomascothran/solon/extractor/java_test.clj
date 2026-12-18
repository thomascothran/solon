(ns tech.thomascothran.solon.extractor.java-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.extractor.java :as java-extractor]
            [tech.thomascothran.solon.host.git :as host-git]))

(defn- with-temp-dir
  [f]
  (let [dir (fs/create-temp-dir {:prefix "solon-java-test-"})]
    (try
      (f (str dir))
      (finally
        (fs/delete-tree dir)))))

(defn- write-project-file!
  [root rel-path content]
  (let [p (fs/path root rel-path)]
    (fs/create-dirs (fs/parent p))
    (spit (str p) content)
    (str p)))

(defn- git!
  [dir & args]
  (let [res (host-git/run-git dir args)]
    (when-not (zero? (:exit res))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err res))
                      {:args args :res res})))
    (str/trim (:out res))))

(deftest extract-java-facts-custom-runner-and-fail-closed-test
  (testing "non-Java files never invoke the Java runner"
    (let [called? (atom false)
          res (java-extractor/extract-java-facts
               {:files [{:path "src/app/core.clj" :content "(ns app.core)"}
                        {:path "src/app/orders.ts" :content "export function run() {}"}]
                :java-runner (fn [_]
                               (reset! called? true)
                               {})})]
      (is (false? @called?))
      (is (= {:namespaces []
              :requires []
              :definitions []
              :var-usages []
              :errors []}
             res))))

  (testing "custom :java-runner normalizes facts, re-slices :source, and drops errored files"
    (let [order-src (str "package com.acme.orders;\n"
                         "public class OrderService {\n"
                         "  public void placeOrder(String id) {\n"
                         "    repo.save(id);\n"
                         "  }\n"
                         "}\n")
          captured (atom nil)
          res (java-extractor/extract-java-facts
               {:files [{:path "./src/main/java/com/acme/orders/OrderService.java"
                         :content order-src}
                        {:path "src/main/java/com/acme/orders/Broken.java"
                         :content "public class Broken { void ("}]
                :snapshot-paths ["src/main/java/com/acme/orders/OrderService.java"
                                 "src/main/java/com/acme/infra/OrderRepo.java"]
                :root "/tmp/demo"
                :java-runner (fn [opts]
                               (reset! captured opts)
                               {:namespaces [{:path "src/main/java/com/acme/orders/OrderService.java"
                                              :ns "com.acme.orders.OrderService"
                                              :doc "Order service."
                                              :lang "java"
                                              :location {:line 2 :col 1 :end-line 6 :end-col 2}
                                              :doc-location {:line 1 :col 1 :end-line 1 :end-col 20}}
                                             {:path "src/main/java/com/acme/orders/Broken.java"
                                              :ns "com.acme.orders.Broken"
                                              :lang "java"
                                              :location {:line 1 :col 1}}]
                                :requires [{:path "src/main/java/com/acme/orders/OrderService.java"
                                            :from "com.acme.orders.OrderService"
                                            :to "com.acme.infra.OrderRepo"
                                            :lang "java"
                                            :location {:line 2 :col 1}}]
                                :definitions [{:path "src/main/java/com/acme/orders/OrderService.java"
                                               :ns "com.acme.orders.OrderService"
                                               :name "placeOrder"
                                               :kind "method"
                                               :private? false
                                               :arglists ["(String id)"]
                                               :doc "Places an order."
                                               :lang "java"
                                               :location {:line 3 :col 3 :end-line 5 :end-col 4}
                                               :doc-location {:line 3 :col 3 :end-line 3 :end-col 10}}]
                                :var-usages [{:path "src/main/java/com/acme/orders/OrderService.java"
                                              :from-ns "com.acme.orders.OrderService"
                                              :from-var "placeOrder"
                                              :to-ns "com.acme.infra.OrderRepo"
                                              :to-var "save"
                                              :lang "java"
                                              :location {:line 4 :col 5 :end-line 4 :end-col 18}}]
                                :errors [{:path "src/main/java/com/acme/orders/Broken.java"
                                          :message "illegal start of type"
                                          :location {:line 1 :col 28}}]})})]
      (is (= ["src/main/java/com/acme/infra/OrderRepo.java"
              "src/main/java/com/acme/orders/Broken.java"
              "src/main/java/com/acme/orders/OrderService.java"]
             (:snapshot-paths @captured)))
      (is (= ["com.acme.orders.OrderService"] (mapv :ns (:namespaces res))))
      (is (= ["com.acme.infra.OrderRepo"] (mapv :to (:requires res))))
      (is (= ["com.acme.orders.OrderService#placeOrder"] (mapv :symbol (:definitions res))))
      (is (= :method (:kind (first (:definitions res)))))
      (is (= #{:java} (:langs (first (:definitions res)))))
      (is (str/includes? (:source (first (:definitions res))) "repo.save(id);"))
      (is (= [["com.acme.orders.OrderService" "placeOrder" "com.acme.infra.OrderRepo" "save"]]
             (mapv (juxt :from-ns :from-var :to-ns :to-var) (:var-usages res))))
      (is (= [{:type :solon/parse-error
               :path "src/main/java/com/acme/orders/Broken.java"
               :message "illegal start of type"
               :location {:line 1 :col 28}}]
             (:errors res)))))

  (testing "missing java binary fails closed with :solon/extractor-error"
    (let [ex (try
               (java-extractor/extract-java-facts
                {:files [{:path "src/Main.java" :content "public class Main {}"}]
                 :java-bin "/definitely/nonexistent/solon-java-bin"})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/extractor-error (:type (ex-data ex))))
      (is (= :java (:extractor (ex-data ex)))))))

(deftest live-java-extraction-test
  (testing "live JDK extraction of packages, imports, records, interfaces, nested classes, Javadoc, typed calls, and parse errors"
    (let [pkg-info-src (str "/**\n"
                            " * Orders domain package.\n"
                            " */\n"
                            "package com.acme.orders;\n")
          repo-src (str "package com.acme.infra;\n"
                        "\n"
                        "import java.sql.Connection;\n"
                        "\n"
                        "public interface OrderRepo {\n"
                        "  /** Persist an order. */\n"
                        "  void save(String id);\n"
                        "\n"
                        "  default void audit(String id) {\n"
                        "    logInternal(id);\n"
                        "  }\n"
                        "\n"
                        "  private void logInternal(String id) {}\n"
                        "}\n")
          base-src (str "package com.acme.orders;\n"
                        "\n"
                        "public class BaseService {\n"
                        "  protected void handleBase() {}\n"
                        "}\n")
          order-record-src (str "package com.acme.orders;\n"
                                "\n"
                                "import com.acme.infra.OrderRepo;\n"
                                "\n"
                                "/** Immutable order value. */\n"
                                "public record OrderRecord(String id, OrderRepo repo) {\n"
                                "  /** Compact validation constructor. */\n"
                                "  public OrderRecord {\n"
                                "    if (id == null) throw new IllegalArgumentException(\"id\");\n"
                                "  }\n"
                                "}\n")
          service-src (str "package com.acme.orders;\n"
                           "\n"
                           "import com.acme.infra.*;\n"
                           "import static com.acme.infra.SqlHelper.executeSql;\n"
                           "import java.io.FileInputStream;\n"
                           "import java.sql.*;\n"
                           "\n"
                           "/**\n"
                           " * Coordinates order placement.\n"
                           " */\n"
                           "public class OrderService extends BaseService {\n"
                           "  private final OrderRepo repo;\n"
                           "\n"
                           "  /** Create service. */\n"
                           "  public OrderService(OrderRepo repo) {\n"
                           "    this.repo = repo;\n"
                           "  }\n"
                           "\n"
                           "  /**\n"
                           "   * Places an order.\n"
                           "   */\n"
                           "  public void placeOrder(OrderRecord order, Connection conn) throws Exception {\n"
                           "    var validator = new OrderValidator();\n"
                           "    validator.validate(order.id());\n"
                           "    conn.prepareStatement(\"select 1\");\n"
                           "    var c2 = DriverManager.getConnection(\"jdbc:test\");\n"
                           "    c2.createStatement();\n"
                           "    new FileInputStream(order.id());\n"
                           "    executeSql(\"insert into orders\");\n"
                           "    order.repo().save(order.id());\n"
                           "    this.repo.save(order.id());\n"
                           "    super.handleBase();\n"
                           "    helper();\n"
                           "    java.util.UUID.randomUUID();\n"
                           "  }\n"
                           "\n"
                           "  protected void protectedMethod() {}\n"
                           "  void packagePrivateMethod() {}\n"
                           "  private void helper() {}\n"
                           "\n"
                           "  public static class Builder {\n"
                           "    public Builder() {}\n"
                           "    public OrderService build(OrderRepo r) {\n"
                           "      return new OrderService(r);\n"
                           "    }\n"
                           "  }\n"
                           "\n"
                           "  private static class Hidden {\n"
                           "    public void secret() {}\n"
                           "  }\n"
                           "}\n")
          broken-src "package com.acme.orders;\npublic class Broken { public void bad( }\n"
          facts (java-extractor/extract-java-facts
                 {:files [{:path "src/main/java/com/acme/orders/package-info.java" :content pkg-info-src}
                          {:path "src/main/java/com/acme/infra/OrderRepo.java" :content repo-src}
                          {:path "src/main/java/com/acme/orders/BaseService.java" :content base-src}
                          {:path "src/main/java/com/acme/orders/OrderRecord.java" :content order-record-src}
                          {:path "src/main/java/com/acme/orders/OrderService.java" :content service-src}
                          {:path "src/main/java/com/acme/orders/Broken.java" :content broken-src}]
                  :snapshot-paths ["src/main/java/com/acme/orders/OrderValidator.java"
                                   "src/main/java/com/acme/infra/SqlHelper.java"]})]
      ;; Parse error fails closed on Broken.java without losing valid siblings
      (is (= 1 (count (:errors facts))))
      (is (= "src/main/java/com/acme/orders/Broken.java" (:path (first (:errors facts)))))
      (is (= :solon/parse-error (:type (first (:errors facts)))))
      (is (not (some #(= "src/main/java/com/acme/orders/Broken.java" (:path %))
                     (:namespaces facts))))

      ;; Namespaces & Javadoc
      (let [ns-by-name (into {} (map (juxt :ns identity)) (:namespaces facts))]
        (is (= "Orders domain package." (:doc (get ns-by-name "com.acme.orders"))))
        (is (= "Coordinates order placement." (:doc (get ns-by-name "com.acme.orders.OrderService"))))
        (is (= {:line 8 :col 1 :end-line 10 :end-col 4}
               (:doc-location (get ns-by-name "com.acme.orders.OrderService"))))
        (is (= "Immutable order value." (:doc (get ns-by-name "com.acme.orders.OrderRecord")))))

      ;; Requires (explicit, static, wildcard + resolved wildcard, same-package, inline FQCN)
      (let [svc-reqs (set (map :to (filter #(= "com.acme.orders.OrderService" (:from %))
                                           (:requires facts))))]
        (is (contains? svc-reqs "com.acme.infra"))
        (is (contains? svc-reqs "com.acme.infra.OrderRepo"))
        (is (contains? svc-reqs "com.acme.infra.SqlHelper"))
        (is (contains? svc-reqs "java.io.FileInputStream"))
        (is (contains? svc-reqs "java.sql"))
        (is (contains? svc-reqs "java.sql.Connection"))
        (is (contains? svc-reqs "java.sql.DriverManager"))
        (is (contains? svc-reqs "com.acme.orders.BaseService"))
        (is (contains? svc-reqs "com.acme.orders.OrderRecord"))
        (is (contains? svc-reqs "com.acme.orders.OrderValidator"))
        (is (contains? svc-reqs "java.util.UUID"))
        (is (not (contains? svc-reqs "com.acme.orders.OrderService"))))

      ;; Definitions, visibility, arglists, constructor naming, nested classes, compact record constructor
      (let [defs-by-sym (into {} (map (juxt :symbol identity)) (:definitions facts))]
        (is (false? (:private? (get defs-by-sym "com.acme.infra.OrderRepo#save"))))
        (is (false? (:private? (get defs-by-sym "com.acme.infra.OrderRepo#audit"))))
        (is (true?  (:private? (get defs-by-sym "com.acme.infra.OrderRepo#logInternal"))))
        (let [rec-ctor (get defs-by-sym "com.acme.orders.OrderRecord#OrderRecord")]
          (is (= :constructor (:kind rec-ctor)))
          (is (false? (:private? rec-ctor)))
          (is (= ["(String id, OrderRepo repo)"] (:arglists rec-ctor)))
          (is (= "Compact validation constructor." (:doc rec-ctor))))
        (let [ctor (get defs-by-sym "com.acme.orders.OrderService#OrderService")
              place (get defs-by-sym "com.acme.orders.OrderService#placeOrder")]
          (is (= :constructor (:kind ctor)))
          (is (false? (:private? ctor)))
          (is (= "Create service." (:doc ctor)))
          (is (= :method (:kind place)))
          (is (false? (:private? place)))
          (is (= ["(OrderRecord order, Connection conn)"] (:arglists place)))
          (is (= "Places an order." (:doc place)))
          (is (str/includes? (:source place) "conn.prepareStatement")))
        (is (true?  (:private? (get defs-by-sym "com.acme.orders.OrderService#protectedMethod"))))
        (is (true?  (:private? (get defs-by-sym "com.acme.orders.OrderService#packagePrivateMethod"))))
        (is (true?  (:private? (get defs-by-sym "com.acme.orders.OrderService#helper"))))
        (is (false? (:private? (get defs-by-sym "com.acme.orders.OrderService#Builder.Builder"))))
        (is (false? (:private? (get defs-by-sym "com.acme.orders.OrderService#Builder.build"))))
        (is (true?  (:private? (get defs-by-sym "com.acme.orders.OrderService#Hidden.secret")))))

      ;; Var usages (constructors, static imports, typed receivers, var inference, chained calls, super, intra-class, inline FQCN)
      (let [place-usages (set (map (juxt :to-ns :to-var)
                                   (filter #(and (= "com.acme.orders.OrderService" (:from-ns %))
                                                 (= "placeOrder" (:from-var %)))
                                           (:var-usages facts))))]
        (is (contains? place-usages ["com.acme.orders.OrderValidator" "OrderValidator"]))
        (is (contains? place-usages ["com.acme.orders.OrderValidator" "validate"]))
        (is (contains? place-usages ["java.sql.Connection" "prepareStatement"]))
        (is (contains? place-usages ["java.sql.DriverManager" "getConnection"]))
        (is (contains? place-usages ["java.sql.Connection" "createStatement"]))
        (is (contains? place-usages ["java.io.FileInputStream" "FileInputStream"]))
        (is (contains? place-usages ["com.acme.infra.SqlHelper" "executeSql"]))
        (is (contains? place-usages ["com.acme.infra.OrderRepo" "save"]))
        (is (contains? place-usages ["com.acme.orders.BaseService" "handleBase"]))
        (is (contains? place-usages ["com.acme.orders.OrderService" "helper"]))
        (is (contains? place-usages ["java.util.UUID" "randomUUID"]))))))

(deftest end-to-end-java-and-mixed-repo-api-check-test
  (testing "pure Java repo never spawns clj-kondo or node, and enforces deterministic, scoped, and transitive graph rules"
    (with-temp-dir
      (fn [root]
        (write-project-file!
         root "src/main/java/com/acme/orders/OrdersApi.java"
         (str "package com.acme.orders;\n"
              "public class OrdersApi {\n"
              "  public void ping() {}\n"
              "}\n"))
        (write-project-file!
         root "src/main/java/com/acme/orders/internal/OrderRepoImpl.java"
         (str "package com.acme.orders.internal;\n"
              "import java.sql.DriverManager;\n"
              "public class OrderRepoImpl {\n"
              "  public void queryDb() throws Exception {\n"
              "    DriverManager.getConnection(\"jdbc:test\");\n"
              "  }\n"
              "}\n"))
        (write-project-file!
         root "src/main/java/com/acme/billing/BillingService.java"
         (str "package com.acme.billing;\n"
              "import com.acme.orders.OrdersApi;\n"
              "import com.acme.orders.internal.OrderRepoImpl;\n"
              "import java.io.FileInputStream;\n"
              "/**\n"
              " * Billing coordinator TODO remove hack.\n"
              " */\n"
              "public class BillingService {\n"
              "  private final OrderRepoImpl repo;\n"
              "  private final OrdersApi api;\n"
              "  public BillingService(OrderRepoImpl repo, OrdersApi api) {\n"
              "    this.repo = repo;\n"
              "    this.api = api;\n"
              "  }\n"
              "  /** Bill a customer. */\n"
              "  public void charge(String path) throws Exception {\n"
              "    api.ping();\n"
              "    repo.queryDb();\n"
              "    new FileInputStream(path);\n"
              "  }\n"
              "}\n"))
        (let [kondo-called? (atom false)
              ts-called? (atom false)
              res (api/check!
                   {:root root
                    :kondo-runner (fn [_]
                                    (reset! kondo-called? true)
                                    (throw (ex-info "clj-kondo must not run on pure Java repo" {})))
                    :ts-runner (fn [_]
                                 (reset! ts-called? true)
                                 (throw (ex-info "node/ts must not run on pure Java repo" {})))
                    :config
                    {:provider {:type :mock}
                     :rules
                     [{:id :no-internal-encap
                       :files ["src/main/java/com/acme/**/*.java"]
                       :check {:type :module-encapsulation
                               :module-pattern "src/main/java/com/acme/*"
                               :public ["/*.java"]}
                       :message "Cross-module access must go through top-level package facade."}
                      {:id :no-jdbc-in-orders
                       :files ["src/main/java/com/acme/orders/**/*.java"]
                       :check {:type :forbid-requires
                               :forbid-ns ["java.sql.**"]}
                       :message "Orders module may not depend on java.sql."}
                      {:id :no-raw-file-streams
                       :files ["src/main/java/com/acme/billing/**/*.java"]
                       :check {:type :forbid-var-usages
                               :forbid ["java.io.FileInputStream#FileInputStream"]}
                       :message "Do not construct FileInputStream directly."}
                      {:id :no-todo-in-javadoc
                       :files ["src/main/java/com/acme/billing/**/*.java"]
                       :scope :docstring
                       :check {:type :forbid-patterns
                               :forbid ["TODO"]}
                       :message "Javadoc must not contain TODO."}
                      {:id :no-transitive-sql-call
                       :files ["src/main/java/com/acme/billing/**/*.java"]
                       :scope :public-fn
                       :graph {:edges :call}
                       :questions
                       {:touches-sql
                        {:type :noul
                         :ask "Does this method touch SQL?"
                         :fail [:>= 0.80]}}
                       :message "Billing methods must not transitively invoke SQL."}
                      {:id :no-transitive-sql-require
                       :files ["src/main/java/com/acme/billing/**/*.java"]
                       :scope :file
                       :graph {:edges :require}
                       :questions
                       {:imports-sql
                        {:type :noul
                         :ask "Does this file touch SQL?"
                         :fail [:>= 0.80]}}
                       :message "Billing files must not transitively require SQL."}]}
                    :mock-responses
                    (fn [{:keys [rule-id target]}]
                      (case rule-id
                        :no-transitive-sql-call
                        {:touches-sql {:noul (if (= (:symbol target) "com.acme.orders.internal.OrderRepoImpl#queryDb")
                                               0.95
                                               0.05)}}
                        :no-transitive-sql-require
                        {:imports-sql {:noul (if (= (:path target) "src/main/java/com/acme/orders/internal/OrderRepoImpl.java")
                                               0.95
                                               0.05)}}
                        {}))})
              findings (:findings (:policy-result res))
              by-rule (group-by :rule-id findings)]
          (is (false? @kondo-called?))
          (is (false? @ts-called?))
          (is (= :fail (:verdict res)))
          ;; Module encapsulation allows OrdersApi but catches OrderRepoImpl
          (is (= 1 (count (get by-rule :no-internal-encap))))
          (is (= "com.acme.orders.internal.OrderRepoImpl"
                 (get-in (first (get by-rule :no-internal-encap)) [:evidence :to])))
          ;; Forbid-requires catches java.sql.DriverManager
          (is (= 1 (count (get by-rule :no-jdbc-in-orders))))
          ;; Forbid-var-usages catches FileInputStream#FileInputStream
          (is (= 1 (count (get by-rule :no-raw-file-streams))))
          ;; Forbid-patterns on :docstring catches TODO
          (is (= 1 (count (get by-rule :no-todo-in-javadoc))))
          ;; Transitive :graph {:edges :call} traces BillingService#charge -> OrderRepoImpl#queryDb
          (let [call-findings (get by-rule :no-transitive-sql-call)]
            (is (= 1 (count call-findings)))
            (is (= "com.acme.billing.BillingService#charge"
                   (get-in (first call-findings) [:target :symbol])))
            (is (= ["com.acme.billing.BillingService#charge"
                    "com.acme.orders.internal.OrderRepoImpl#queryDb"]
                   (:trace (first call-findings)))))
          ;; Transitive :graph {:edges :require} traces BillingService -> OrderRepoImpl
          (let [req-findings (get by-rule :no-transitive-sql-require)]
            (is (= 1 (count req-findings)))
            (is (= "src/main/java/com/acme/billing/BillingService.java"
                   (get-in (first req-findings) [:target :path])))
            (is (= ["com.acme.billing.BillingService"
                    "com.acme.orders.internal.OrderRepoImpl"]
                   (:trace (first req-findings)))))))))

  (testing ":extractor-opts and :java-runner conveniences forward cleanly through api/check!"
    (with-temp-dir
      (fn [root]
        (write-project-file!
         root "src/App.java"
         "package com.acme;\npublic class App { public void run() {} }\n")
        (let [seen (atom nil)
              res (api/check!
                   {:root root
                    :extractor-opts {:custom-flag :hello}
                    :java-runner (fn [opts]
                                   (reset! seen opts)
                                   {:namespaces [{:path "src/App.java" :ns "com.acme.App" :lang "java"}]
                                    :requires []
                                    :definitions [{:path "src/App.java"
                                                   :ns "com.acme.App"
                                                   :name "run"
                                                   :kind "method"
                                                   :private? false
                                                   :lang "java"
                                                   :location {:line 2 :col 20 :end-line 2 :end-col 39}}]
                                    :var-usages []
                                    :errors []})
                    :config {:rules [{:id :no-bad-pattern
                                      :files ["src/**/*.java"]
                                      :scope :public-fn
                                      :check {:type :forbid-patterns
                                              :forbid ["FORBIDDEN"]}}]}})]
          (is (= :pass (:verdict res)))
          (is (= ["src/App.java"] (mapv :path (:files @seen))))))))

  (testing "mixed Clojure + JS/TS + Java repo and Git --commit snapshot run"
    (with-temp-dir
      (fn [root]
        (git! root "init" "-b" "main")
        (git! root "config" "user.name" "Solon Test")
        (git! root "config" "user.email" "test@example.com")

        ;; Commit 1: baseline Clojure + TS + sibling Java file
        (write-project-file!
         root "src/main/java/com/acme/orders/OrderValidator.java"
         "package com.acme.orders;\npublic class OrderValidator { public void validate(String id) {} }\n")
        (write-project-file!
         root "src/clj/app/core.clj"
         "(ns app.core)\n(defn run-clj [] \"TODO-MIXED\")\n")
        (write-project-file!
         root "src/ts/app.ts"
         "export function runTs() { return \"TODO-MIXED\"; }\n")
        (git! root "add" ".")
        (git! root "commit" "-m" "baseline")

        ;; Commit 2: add OrderService.java referencing same-package OrderValidator
        (write-project-file!
         root "src/main/java/com/acme/orders/OrderService.java"
         (str "package com.acme.orders;\n"
              "public class OrderService {\n"
              "  public void runJava(String id) {\n"
              "    var v = new OrderValidator();\n"
              "    v.validate(id);\n"
              "    String marker = \"TODO-MIXED\";\n"
              "  }\n"
              "}\n"))
        (git! root "add" ".")
        (git! root "commit" "-m" "add order service")

        ;; Mixed 3-language working-tree check via api/check!
        (let [mixed-res (api/check!
                         {:root root
                          :ts-runner (fn [_]
                                       {:namespaces [{:path "src/ts/app.ts" :ns "src/ts/app.ts" :lang "ts"}]
                                        :requires []
                                        :definitions [{:path "src/ts/app.ts"
                                                       :ns "src/ts/app.ts"
                                                       :name "runTs"
                                                       :kind "function"
                                                       :private? false
                                                       :lang "ts"
                                                       :location {:line 1 :col 1 :end-line 1 :end-col 48}}]
                                        :var-usages []
                                        :errors []})
                          :config {:rules [{:id :no-mixed-todo
                                            :files ["src/**"]
                                            :scope :public-fn
                                            :check {:type :forbid-patterns
                                                    :forbid ["TODO-MIXED"]}}]}})
              hit-paths (set (map #(get-in % [:target :path])
                                  (:findings (:policy-result mixed-res))))]
          (is (= :fail (:verdict mixed-res)))
          (is (= #{"src/clj/app/core.clj"
                   "src/ts/app.ts"
                   "src/main/java/com/acme/orders/OrderService.java"}
                 hit-paths)))

        ;; Git --commit snapshot run with working-tree file deleted
        (let [commit-sha (git! root "rev-parse" "HEAD")
              _ (fs/delete (fs/path root "src/main/java/com/acme/orders/OrderService.java"))
              commit-res (api/check!
                          {:root root
                           :commit commit-sha
                           :config {:rules [{:id :no-validator-call
                                             :files ["src/main/java/**/*.java"]
                                             :check {:type :forbid-var-usages
                                                     :forbid ["com.acme.orders.OrderValidator#validate"]}
                                             :message "Do not call OrderValidator directly."}]}})]
          (is (= :fail (:verdict commit-res)))
          (is (= 1 (count (:findings (:policy-result commit-res)))))
          (is (= "src/main/java/com/acme/orders/OrderService.java"
                 (get-in (first (:findings (:policy-result commit-res))) [:target :path]))))))))
