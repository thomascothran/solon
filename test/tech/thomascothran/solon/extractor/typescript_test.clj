(ns tech.thomascothran.solon.extractor.typescript-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.extractor.typescript :as ts-extractor]
            [tech.thomascothran.solon.host.git :as host-git]))

(defn- detect-ts-module-path
  "Locate a local typescript npm package path for live Node extraction tests:
   SOLON_TS_PATH -> tsc on PATH -> Nix store fallback (when outside devenv)."
  []
  (or (not-empty (System/getenv "SOLON_TS_PATH"))
      (when-let [tsc-path (fs/which "tsc")]
        (let [real-dir (fs/parent (fs/real-path tsc-path))
              cand (fs/path real-dir ".." "lib" "node_modules" "typescript")]
          (when (fs/exists? cand)
            (str (fs/canonicalize cand)))))
      (when (fs/directory? "/nix/store")
        (some (fn [entry]
                (let [n (fs/file-name entry)]
                  (when (and (re-find #"-typescript-[0-9]" n)
                             (not (str/ends-with? n ".drv")))
                    (let [cand (fs/path entry "lib" "node_modules" "typescript")]
                      (when (fs/directory? cand)
                        (str cand))))))
              (sort (fs/list-dir "/nix/store"))))))

(defn- with-temp-dir
  [f]
  (let [dir (fs/create-temp-dir {:prefix "solon-ts-test-"})]
    (try
      (f (str dir))
      (finally
        (fs/delete-tree dir)))))

(defn- write-project-file!
  [root rel content]
  (let [dest (fs/path root rel)]
    (when-let [parent (fs/parent dest)]
      (fs/create-dirs parent))
    (spit (str dest) content)))

(defn- git!
  [dir & args]
  (let [res (host-git/run-git dir args)]
    (when-not (zero? (:exit res))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err res)) res)))
    res))

(deftest extract-typescript-facts-custom-runner-and-fail-closed-test
  (testing "Empty or non-JS/TS file sets return empty facts without invoking Node or runner"
    (let [called (atom 0)
          res (ts-extractor/extract-typescript-facts
               {:files [{:path "src/app/core.clj" :content "(ns app.core)"}
                        {:path "README.md" :content "# Hi"}]
                :ts-runner (fn [_] (swap! called inc) {})})]
      (is (= 0 @called))
      (is (= {:namespaces [] :requires [] :definitions [] :var-usages [] :errors []} res))))

  (testing "Custom :ts-runner receives normalized files, snapshot paths, and tsconfig files"
    (let [captured (atom nil)
          res (ts-extractor/extract-typescript-facts
               {:files [{:path "./src/app.ts" :content "export function hi() { return 1; }"}]
                :all-files [{:path "tsconfig.json" :content "{\"compilerOptions\": {}}"}
                            {:path "src/db.ts" :content "export const x = 1;"}]
                :root "/tmp/proj"
                :ts-runner (fn [opts]
                             (reset! captured opts)
                             {:namespaces [{:path "src/app.ts" :ns "src/app.ts" :lang "ts"
                                            :location {:line 1 :col 1 :end-line 1 :end-col 35}}]
                              :requires []
                              :definitions [{:path "src/app.ts" :ns "src/app.ts"
                                             :name "hi" :symbol "src/app.ts#hi"
                                             :kind "function" :private? false :callable? true
                                             :lang "ts"
                                             :location {:line 1 :col 1 :end-line 1 :end-col 35}}]
                              :var-usages []
                              :errors []})})]
      (is (= ["src/app.ts" "src/db.ts" "tsconfig.json"] (:snapshot-paths @captured)))
      (is (= {"tsconfig.json" "{\"compilerOptions\": {}}"} (:config-files @captured)))
      (is (= "export function hi() { return 1; }"
             (get-in res [:definitions 0 :source])))))

  (testing "Missing Node binary fails closed with :solon/extractor-error"
    (let [ex (try
               (ts-extractor/extract-typescript-facts
                {:files [{:path "src/a.ts" :content "export const f = () => 1;"}]
                 :node-bin "definitely-missing-node-binary-xyz"})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/extractor-error (:type (ex-data ex))))
      (is (= :typescript (:extractor (ex-data ex))))))

  (testing "Missing typescript package fails closed with actionable :solon/extractor-error"
    (with-temp-dir
      (fn [tmp-dir]
        (let [ex (try
                   (ts-extractor/extract-typescript-facts
                    {:files [{:path "src/a.ts" :content "export const f = () => 1;"}]
                     :root tmp-dir
                     :ts-module-path (str (fs/path tmp-dir "does-not-exist-typescript"))})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (when (nil? (fs/which "tsc"))
            (is (some? ex))
            (is (= :solon/extractor-error (:type (ex-data ex))))
            (is (= "MISSING_TYPESCRIPT" (:code (ex-data ex))))))))))

(deftest live-typescript-extraction-test
  (when-let [ts-path (detect-ts-module-path)]
    (testing "Extracts ESM, tsconfig @/ paths, barrel index.ts, CJS, TSX, JSDoc, class visibility, shadowing, and parse errors"
      (let [orders-src (str "/**\n"
                            " * @file Order service module.\n"
                            " */\n"
                            "import { execute as runSql } from \"@/infra/db\";\n"
                            "import * as fs from \"node:fs\";\n"
                            "import { createOrder } from \"../domain/orders\";\n"
                            "import { PrismaClient } from \"@prisma/client\";\n"
                            "\n"
                            "/** Loads an order by ID. */\n"
                            "export function loadOrder(id: string) {\n"
                            "  const raw = fs.readFileSync(\"/tmp/x\");\n"
                            "  return runSql(\"select *\", [id, raw]);\n"
                            "}\n"
                            "\n"
                            "function helper(runSql: (x: string) => void) {\n"
                            "  runSql(\"shadowed\");\n"
                            "  return eval(\"1+1\");\n"
                            "}\n"
                            "\n"
                            "export const placeOrder = async (id: string) => {\n"
                            "  const client = new PrismaClient();\n"
                            "  return [client, createOrder(id), loadOrder(id)];\n"
                            "};\n"
                            "\n"
                            "export class OrderService {\n"
                            "  /** Handles order placement. */\n"
                            "  public handle(id: string) {\n"
                            "    return this.check(id);\n"
                            "  }\n"
                            "  private check(id: string) {\n"
                            "    return runSql(\"check\", [id]);\n"
                            "  }\n"
                            "  #secret() { return 42; }\n"
                            "  protected guard() { return true; }\n"
                            "}\n")
            cjs-src (str "const { readFileSync } = require(\"node:fs\");\n"
                         "const db = require(\"../infra/db\");\n"
                         "/** Reads config. */\n"
                         "function readCfg(p) { return readFileSync(p) + db.execute(\"1\"); }\n"
                         "module.exports = { readCfg };\n")
            tsx-src (str "import { Icon } from \"@/domain/orders\";\n"
                         "/** Primary button. */\n"
                         "export default function Button(props: { label: string }) {\n"
                         "  return <button><Icon>{props.label}</Icon></button>;\n"
                         "}\n")
            res (ts-extractor/extract-typescript-facts
                 {:root "/virtual/project"
                  :ts-module-path ts-path
                  :config-files {"tsconfig.json" "{\"compilerOptions\":{\"baseUrl\":\".\",\"paths\":{\"@/*\":[\"src/*\"]}}}"}
                  :snapshot-paths ["src/infra/db.ts"
                                   "src/domain/orders/index.ts"
                                   "src/service/orders.ts"
                                   "src/legacy/util.cjs"
                                   "src/ui/Button.tsx"
                                   "src/broken.ts"]
                  :files [{:path "src/service/orders.ts" :content orders-src}
                          {:path "src/legacy/util.cjs" :content cjs-src}
                          {:path "src/ui/Button.tsx" :content tsx-src}
                          {:path "src/broken.ts" :content "export function broken( { return 1;"}]})
            defs-by-sym (into {} (map (juxt :symbol identity)) (:definitions res))
            req-targets-by-path (reduce (fn [acc r]
                                          (update acc (:path r) (fnil conj #{}) (:to r)))
                                        {}
                                        (:requires res))
            usages-for (fn [from-var]
                         (set (map (fn [u] [(:to-ns u) (:to-var u)])
                                   (filter #(= from-var (:from-var %)) (:var-usages res)))))]
        (is (= 1 (count (:errors res))))
        (is (= "src/broken.ts" (get-in res [:errors 0 :path])))
        (is (= :solon/parse-error (get-in res [:errors 0 :type])))

        (is (= #{"src/infra/db.ts" "node:fs" "src/domain/orders/index.ts" "@prisma/client"}
               (get req-targets-by-path "src/service/orders.ts")))
        (is (= #{"node:fs" "src/infra/db.ts"}
               (get req-targets-by-path "src/legacy/util.cjs")))
        (is (= #{"src/domain/orders/index.ts"}
               (get req-targets-by-path "src/ui/Button.tsx")))

        (is (false? (get-in defs-by-sym ["src/service/orders.ts#loadOrder" :private?])))
        (is (= "Loads an order by ID." (get-in defs-by-sym ["src/service/orders.ts#loadOrder" :doc])))
        (is (str/starts-with? (get-in defs-by-sym ["src/service/orders.ts#loadOrder" :source])
                              "export function loadOrder(id: string)"))
        (is (true? (get-in defs-by-sym ["src/service/orders.ts#helper" :private?])))
        (is (false? (get-in defs-by-sym ["src/service/orders.ts#placeOrder" :private?])))
        (is (false? (get-in defs-by-sym ["src/service/orders.ts#OrderService.handle" :private?])))
        (is (= "Handles order placement." (get-in defs-by-sym ["src/service/orders.ts#OrderService.handle" :doc])))
        (is (true? (get-in defs-by-sym ["src/service/orders.ts#OrderService.check" :private?])))
        (is (true? (get-in defs-by-sym ["src/service/orders.ts#OrderService.#secret" :private?])))
        (is (true? (get-in defs-by-sym ["src/service/orders.ts#OrderService.guard" :private?])))
        (is (false? (get-in defs-by-sym ["src/legacy/util.cjs#readCfg" :private?])))
        (is (false? (get-in defs-by-sym ["src/ui/Button.tsx#Button" :private?])))

        (is (= #{["node:fs" "readFileSync"] ["src/infra/db.ts" "execute"]}
               (usages-for "loadOrder")))
        (is (= #{["global" "eval"]}
               (usages-for "helper")))
        (is (= #{["@prisma/client" "PrismaClient"]
                 ["src/domain/orders/index.ts" "createOrder"]
                 ["src/service/orders.ts" "loadOrder"]}
               (usages-for "placeOrder")))
        (is (= #{["src/service/orders.ts" "OrderService.check"]}
               (usages-for "OrderService.handle")))
        (is (= #{["src/infra/db.ts" "execute"]}
               (usages-for "OrderService.check")))
        (is (= #{["node:fs" "readFileSync"] ["src/infra/db.ts" "execute"]}
               (usages-for "readCfg")))
        (is (= 1 (count (filter #(= "Button" (:from-var %)) (:var-usages res)))))
        (is (= #{["src/domain/orders/index.ts" "Icon"]}
               (usages-for "Button")))))))

(deftest end-to-end-typescript-and-mixed-repo-api-check-test
  (when-let [ts-path (detect-ts-module-path)]
    (testing "Pure TS repo runs all rule types without invoking clj-kondo"
      (with-temp-dir
        (fn [dir]
          (write-project-file! dir "tsconfig.json"
                               "{\"compilerOptions\":{\"baseUrl\":\".\",\"paths\":{\"@/*\":[\"src/*\"]}}}")
          (write-project-file! dir "src/infra/db.ts"
                               (str "/** Database executor. */\n"
                                    "export function execute(sql: string) {\n"
                                    "  return sql;\n"
                                    "}\n"))
          (write-project-file! dir "src/domain/orders/index.ts"
                               "export { calcTotal } from \"./internal\";\n")
          (write-project-file! dir "src/domain/orders/internal.ts"
                               (str "import { execute } from \"@/infra/db\";\n"
                                    "/** Calculates total.\n"
                                    " * TODO: remove hack\n"
                                    " */\n"
                                    "export function calcTotal(id: string) {\n"
                                    "  return execute(id);\n"
                                    "}\n"))
          (write-project-file! dir "src/api/orderHandler.ts"
                               (str "import { calcTotal } from \"@/domain/orders/internal\";\n"
                                    "import * as fs from \"node:fs\";\n"
                                    "export function orderHandler(id: string) {\n"
                                    "  fs.readFileSync(\"/tmp/a\");\n"
                                    "  return calcTotal(id);\n"
                                    "}\n"))
          (let [kondo-calls (atom 0)
                cfg {:rules
                     [{:id :no-domain-infra
                       :files ["src/domain/**/*.ts"]
                       :check {:type :forbid-requires
                               :forbid-ns ["src/infra/**"]}}
                      {:id :domain-encap
                       :files ["src/api/**/*.ts"]
                       :check {:type :module-encapsulation
                               :module-pattern "src/domain/*"}}
                      {:id :no-fs-calls
                       :files ["src/api/**/*.ts"]
                       :check {:type :forbid-var-usages
                               :forbid ["node:fs#*"]}}
                      {:id :no-doc-todos
                       :files ["src/**/*.ts"]
                       :scope :docstring
                       :check {:type :forbid-patterns
                               :forbid ["(?i)\\bTODO\\b"]}}
                      {:id :handler-calls-calc
                       :files ["src/api/**/*.ts"]
                       :scope :public-fn
                       :names ["*Handler"]
                       :calls ["src/domain/**#calcTotal"]
                       :questions {:bad {:type :noul
                                         :ask "Is this bad?"
                                         :fail [:>= 0.5]}}}
                      {:id :transitive-call-io
                       :files ["src/api/**/*.ts"]
                       :scope :public-fn
                       :graph {:edges :call}
                       :questions {:io {:type :noul
                                        :ask "Does this function perform DB IO?"
                                        :fail [:>= 0.5]}}}]}
                res (api/check!
                     {:root dir
                      :config cfg
                      :ts-module-path ts-path
                      :kondo-runner (fn [_] (swap! kondo-calls inc) {})
                      :mock-responses
                      (fn [{:keys [rule-id target]}]
                        (case rule-id
                          :handler-calls-calc {:bad {:noul 0.9}}
                          :transitive-call-io
                          (if (= "src/infra/db.ts#execute" (:symbol target))
                            {:io {:noul 0.95}}
                            {:io {:noul 0.05}})
                          {}))})
                findings (get-in res [:policy-result :findings])
                finding-rule-ids (set (map :rule-id findings))
                graph-finding (first (filter #(= :transitive-call-io (:rule-id %)) findings))]
            (is (= 0 @kondo-calls))
            (is (= :fail (:verdict res)))
            (is (= #{:no-domain-infra :domain-encap :no-fs-calls
                     :no-doc-todos :handler-calls-calc :transitive-call-io}
                   finding-rule-ids))
            (is (= ["src/api/orderHandler.ts#orderHandler"
                    "src/domain/orders/internal.ts#calcTotal"
                    "src/infra/db.ts#execute"]
                   (:trace graph-finding)))))))

    (testing "Pure Clojure repo never invokes Node / ts-runner"
      (with-temp-dir
        (fn [dir]
          (write-project-file! dir "src/app/core.clj"
                               "(ns app.core)\n(defn hi [] :ok)\n")
          (let [ts-calls (atom 0)
                res (api/check!
                     {:root dir
                      :config {:rules [{:id :r1
                                        :files ["src/**/*.clj"]
                                        :scope :public-fn
                                        :questions {:bad {:type :noul :ask "Bad?" :fail [:>= 0.8]}}}]}
                      :ts-runner (fn [_] (swap! ts-calls inc) {})
                      :mock-responses {:default {:bad {:noul 0.1}}}})]
            (is (= 0 @ts-calls))
            (is (= :pass (:verdict res)))))))

    (testing "Mixed Clojure + TypeScript repo runs both extractors and merges facts"
      (with-temp-dir
        (fn [dir]
          (write-project-file! dir "src/app/core.clj"
                               "(ns app.core (:require [clojure.java.io :as io]))\n(defn read-it [p] (io/file p))\n")
          (write-project-file! dir "src/web/client.ts"
                               "import * as fs from \"node:fs\";\nexport function load() { return fs.readFileSync(\"x\"); }\n")
          (let [res (api/check!
                     {:root dir
                      :ts-module-path ts-path
                      :config {:rules [{:id :no-clj-io
                                        :files ["src/**/*.clj"]
                                        :check {:type :forbid-requires
                                                :forbid-ns ["clojure.java.io"]}}
                                       {:id :no-node-fs
                                        :files ["src/**/*.ts"]
                                        :check {:type :forbid-requires
                                                :forbid-ns ["node:fs"]}}]}})
                rule-ids (set (map :rule-id (get-in res [:policy-result :findings])))]
            (is (= :fail (:verdict res)))
            (is (= #{:no-clj-io :no-node-fs} rule-ids))))))

    (testing "Git --commit snapshot resolves tsconfig paths and relative imports without working-tree leakage"
      (with-temp-dir
        (fn [dir]
          (git! dir "init")
          (git! dir "config" "user.email" "test@example.com")
          (git! dir "config" "user.name" "Test")
          (write-project-file! dir "tsconfig.json"
                               "{\"compilerOptions\":{\"baseUrl\":\".\",\"paths\":{\"@/*\":[\"src/*\"]}}}")
          (write-project-file! dir "src/infra/db.ts"
                               "export function execute(s: string) { return s; }\n")
          (write-project-file! dir "src/domain/orders.ts"
                               "import { execute } from \"@/infra/db\";\nexport function run() { return execute(\"1\"); }\n")
          (git! dir "add" ".")
          (git! dir "commit" "-m" "initial")
          (fs/delete (fs/path dir "src/infra/db.ts"))
          (fs/delete (fs/path dir "tsconfig.json"))
          (let [res (api/check!
                     {:root dir
                      :commit "HEAD"
                      :ts-module-path ts-path
                      :config {:rules [{:id :no-domain-infra
                                        :files ["src/domain/**/*.ts"]
                                        :check {:type :forbid-requires
                                                :forbid-ns ["src/infra/**"]}}]}})
                findings (get-in res [:policy-result :findings])]
            (is (= :fail (:verdict res)))
            (is (= 1 (count findings)))
            (is (= "src/infra/db.ts" (get-in findings [0 :evidence :to])))))))))
