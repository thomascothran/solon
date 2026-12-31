(ns tech.thomascothran.solon.include-configs-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.cli :as cli]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.config.includes :as includes]
            [tech.thomascothran.solon.core.config.schema :as schema]
            [tech.thomascothran.solon.core.selector :as selector]))

(defn- with-project
  "Write FILES, a map of relative path -> content (strings as written, other values
   as EDN), to a temp directory and call F with its path."
  [files f]
  (let [root (fs/create-temp-dir {:prefix "solon-includes-"})]
    (try
      (doseq [[path content] files]
        (fs/create-dirs (fs/parent (fs/path root path)))
        (spit (str (fs/path root path)) (if (string? content) content (pr-str content))))
      (f (str root))
      (finally
        (fs/delete-tree root)))))

(defn- no-todo
  [id & [extra]]
  (merge {:id id
          :files ["src/**/*.clj"]
          :check {:type :forbid-patterns :forbid ["TODO"]}}
         extra))

(defn- findings
  "Return the set of [rule-id path] found by a run."
  [root opts]
  (->> (api/check! (merge {:root root} opts))
       :policy-result
       :findings
       (map (juxt :rule-id #(get-in % [:target :path])))
       set))

(defn- config-error
  "Load the config in ROOT and return the message of its config error, or nil."
  [root]
  (try
    (api/load-config {:root root})
    nil
    (catch clojure.lang.ExceptionInfo e
      (when (= :solon/invalid-config (:type (ex-data e)))
        (ex-message e)))))

(deftest rebase-pattern-test
  (testing "a rebased pattern matches under its directory exactly what it matched before"
    (doseq [pattern ["src/**/*.clj" "*.clj" "**/*.clj" "**" "gen/" "/top.clj" "src/*.clj"
                     "src/**" "top.clj" "**/gen/**" " src/a.clj "]
            prefix? [true false]
            path ["top.clj" "src/a.clj" "src/x/b.clj" "gen/c.clj" "src/gen/d.clj" "notes.md"]
            :let [opts {:directory-prefix? prefix?}
                  rebased (includes/rebase-pattern "services/billing" pattern)]]
      (is (= (selector/matches? [pattern] path opts)
             (selector/matches? [rebased] (str "services/billing/" path) opts))
          (pr-str pattern path))
      (is (not (selector/matches? [rebased] path opts)) (pr-str pattern path))
      (is (not (selector/matches? [rebased] (str "services/billing2/" path) opts)) (pr-str pattern path))))
  (testing "negation stays in front"
    (is (= "!d/src/gen/**" (includes/rebase-pattern "d" "!src/gen/**")))
    (is (= "!d/**/*_test.clj" (includes/rebase-pattern "d" "!*_test.clj"))))
  (testing "a file in the root needs no change"
    (is (= "*.clj" (includes/rebase-pattern nil "*.clj")))))

(deftest rebase-every-path-test
  (let [{:keys [config errors]}
        (includes/prepare
         "libs/db/solon.edn"
         {:ignore ["gen/"]
          :contexts {:doc {:file "./doc.md"}
                     :docs {:files ["docs/*.md"]}
                     :named {:files {:a "a.md"}}
                     :code {:type :callees :file "kept"}}
          :rules [{:id :a
                   :files ["*.clj"]
                   :graph {:leaves ["src/io/**"]
                           :barrier {:files ["src/gate/**"] :ns ["app.gate"]}}
                   :context {:d :doc :inline {:file "x.md"}}}
                  {:id :b
                   :files ["src/**"]
                   :check {:type :forbid-requires
                           :forbid-files ["src/io/**"]
                           :allow-files ["src/io/api.clj"]
                           :forbid-ns ["app.**"]}}
                  {:id :c
                   :files ["src/**"]
                   :check {:type :module-encapsulation
                           :module-pattern "src/**/domain/*"
                           :public ["api.clj"]
                           :allow-from ["test/**"]}}]})
        [a b c] (:rules config)]
    (is (empty? errors))
    (is (= {:doc {:file "libs/db/doc.md"}
            :docs {:files ["libs/db/docs/*.md"]}
            :named {:files {:a "libs/db/a.md"}}
            :code {:type :callees :file "kept"}}
           (:contexts config)))
    (is (= ["libs/db/**/*.clj"] (:files a)))
    (is (= ["libs/db/src/io/**"] (get-in a [:graph :leaves])))
    (is (= {:files ["libs/db/src/gate/**"] :ns ["app.gate"]} (get-in a [:graph :barrier])))
    (is (= {:d :doc :inline {:file "libs/db/x.md"}} (:context a)))
    (is (= ["libs/db/**/gen/"] (:solon/ignore a)))
    (is (= {:type :forbid-requires
            :forbid-files ["libs/db/src/io/**"]
            :allow-files ["libs/db/src/io/api.clj"]
            :forbid-ns ["app.**"]}
           (:check b)))
    (is (= {:type :module-encapsulation
            :module-pattern "libs/db/src/**/domain/*"
            :public ["api.clj"]
            :allow-from ["libs/db/test/**"]}
           (:check c)))))

(def ^:private todo ";; TODO\n")

(def ^:private project
  {"solon.edn" {:include-configs ["services/*/solon.*" "libs/db/solon.json" "./services/a/solon.edn"]
                :rules [(no-todo :top)]}
   "services/a/solon.edn" {:ignore ["src/gen/**"] :rules [(no-todo :a)]}
   "services/b/solon.edn" {:rules [(no-todo :b {:files ["*.clj" "!skip.clj"]})]}
   "libs/db/solon.json" (json/write-str
                         {"$schema" "./solon.schema.json"
                          "rules" [{"id" "db"
                                    "files" ["src/**/*.clj"]
                                    "check" {"type" "forbid-patterns" "forbid" ["TODO"]}}]})
   "src/top.clj" todo
   "services/a/src/a.clj" todo
   "services/a/src/gen/g.clj" todo
   "services/b/src/b.clj" todo
   "services/b/src/skip.clj" todo
   "services/b/src/gen/g.clj" todo
   "libs/db/src/db.clj" todo})

(def ^:private project-findings
  #{[:top "src/top.clj"]
    [:a "services/a/src/a.clj"]
    [:b "services/b/src/b.clj"]
    [:b "services/b/src/gen/g.clj"]
    [:db "libs/db/src/db.clj"]})

(deftest include-and-run-test
  (with-project project
    (fn [root]
      (testing "each file's rules and :ignore apply only under its own directory"
        (is (= project-findings (findings root {}))))
      (testing "a config map and a config path include files too, relative to :root"
        (is (= (disj project-findings [:top "src/top.clj"])
               (findings root {:config {:include-configs ["services/*/solon.edn" "libs/db/solon.json"]}})))
        (is (= project-findings (findings root {:config (str (fs/path root "solon.edn"))}))))
      (testing "a loaded config can be checked later, with the same result"
        (let [loaded (api/load-config {:root root})]
          (is (= project-findings (findings root {:config loaded})))))
      (testing "named files"
        (is (= #{[:a "services/a/src/a.clj"]}
               (findings root {:files ["services/a/src/a.clj" "services/a/src/gen/g.clj"]}))))
      (testing "Git-scoped runs"
        (let [git! (fn [& args]
                     (let [res (apply shell/sh "git" "-c" "user.name=t" "-c" "user.email=t@example.com"
                                      (concat args [:dir root]))]
                       (is (zero? (:exit res)) (:err res))))]
          (git! "init" "-q")
          (git! "add" ".")
          (is (= project-findings (findings root {:staged? true})))
          (git! "commit" "-qm" "all")
          (is (= project-findings (findings root {:commit "HEAD"})))
          (spit (str (fs/path root "services/b/src/b.clj")) (str todo "(ns b)\n"))
          (is (= #{[:b "services/b/src/b.clj"]} (findings root {:working? true}))))))))

(deftest shared-definitions-test
  (with-project
    {"solon.edn" {:include-configs ["svc/solon.edn"]
                  :catalogs {:layers {:domain "Domain" :infra "Infra"}}
                  :contexts {:shared {:file "docs/shared.md"}}}
     "docs/shared.md" "shared"
     "svc/docs/own.md" "own"
     "svc/solon.edn" {:contexts {:own {:file "docs/own.md"}}
                      :rules [{:id :layer
                               :files ["src/*.clj"]
                               :context [:shared :own]
                               :questions {:layer {:type :choice
                                                   :ask "Which layer?"
                                                   :options :layers
                                                   :fail {:is :infra}}}}]}
     "svc/src/a.clj" "(ns a)"}
    (fn [root]
      (testing "included rules can use top-level catalogs and contexts, and their own"
        (is (= {:shared {:file "docs/shared.md"} :own {:file "svc/docs/own.md"}}
               (-> (api/load-config {:root root}) :rules first :context)))
        (is (= #{[:layer "svc/src/a.clj"]}
               (findings root {:provider :mock
                               :mock-responses {:default {:layer {:choice :infra
                                                                  :confidence 0.9
                                                                  :probabilities {:infra 0.9 :domain 0.1}}}}})))))))

(deftest graph-rule-ignore-test
  (with-project
    {"solon.edn" {:include-configs ["svc/solon.edn"]}
     "svc/solon.edn" {:ignore ["src/db.clj"]
                      :rules [{:id :no-db
                               :files ["src/*.clj"]
                               :graph {:edges :require :leaves ["src/db.clj"]}
                               :questions {:db {:type :noul :ask "Is this DB code?" :fail [:>= 0.8]}}}]}
     "svc/src/orders.clj" "(ns orders (:require [db]))\n"
     "svc/src/db.clj" "(ns db)\n"}
    (fn [root]
      (testing "an ignored file is not a starting point, but a rule still follows calls into it"
        (is (= #{[:no-db "svc/src/orders.clj"]}
               (findings root {:provider :mock
                               :mock-responses {:default {:db {:noul 0.95}}}})))))))

(deftest glob-skips-top-level-config-test
  (with-project
    {"solon.edn" {:include-configs ["**/solon.edn"] :ignore ["old/"] :rules [(no-todo :top)]}
     "a/solon.edn" {:rules [(no-todo :a)]}
     "old/solon.edn" {:rules [(no-todo :old)]}}
    (fn [root]
      (is (= [:top :a] (map :id (:rules (api/load-config {:root root}))))))))

(deftest config-errors-name-the-file-test
  (doseq [[label files expected]
          [["missing file"
            {"solon.edn" {:include-configs ["a/solon.edn"]}}
            ["a/solon.edn" "not found"]]
           ["glob without matches"
            {"solon.edn" {:include-configs ["services/*/solon.edn"]}}
            ["services/*/solon.edn" "matched no config files"]]
           ["outside the root"
            {"solon.edn" {:include-configs ["../solon.edn"]}}
            ["../solon.edn" "inside the project root"]]
           ["absolute path"
            {"solon.edn" {:include-configs ["/etc/solon.edn"]}}
            ["/etc/solon.edn" "inside the project root"]]
           ["not a vector"
            {"solon.edn" {:include-configs "a/solon.edn"}}
            [":include-configs must be a vector"]]
           ["other extension"
            {"solon.edn" {:include-configs ["a/solon.yaml"]} "a/solon.yaml" "x"}
            ["a/solon.yaml" "extension"]]
           ["unreadable EDN"
            {"solon.edn" {:include-configs ["a/solon.edn"]} "a/solon.edn" "{:rules ["}
            ["a/solon.edn: Failed to parse"]]
           ["unreadable JSON"
            {"solon.edn" {:include-configs ["a/solon.json"]} "a/solon.json" "{\"rules\": ["}
            ["a/solon.json: Failed to parse"]]
           ["not a map"
            {"solon.edn" {:include-configs ["a/solon.edn"]} "a/solon.edn" "[]"}
            ["a/solon.edn: Config must be a map"]]
           ["invalid rule"
            {"solon.edn" {:include-configs ["a/solon.edn"] :rules [(no-todo :top)]}
             "a/solon.edn" {:rules [{:id :bad :files []}]}}
            ["a/solon.edn: Rule #0 (:bad)"]]
           ["invalid context, catalog, plugin and ignore"
            {"solon.edn" {:include-configs ["a/solon.edn"]}
             "a/solon.edn" {:contexts {:c {:file "../x.md"}}
                            :catalogs {:k 1}
                            :plugins [{:id :p}]
                            :ignore "gen/"
                            :rules [(no-todo :a)]}}
            ["a/solon.edn: :contexts :c" "\"../x.md\"" "a/solon.edn: :catalogs :k"
             "a/solon.edn: Plugin #0 (:p)" "a/solon.edn: :ignore must be"]]
           ["global settings and nesting"
            {"solon.edn" {:include-configs ["a/solon.edn"]}
             "a/solon.edn" {:provider {:type :mock} :cache {:enabled false} :policy 'my.ns/f
                            :include-configs ["b/solon.edn"] :rules [(no-todo :a)]}}
            (for [k [:provider :cache :policy :include-configs]]
              (str "a/solon.edn: " k " can only be set in the top-level config"))]
           ["patterns leaving the directory"
            {"solon.edn" {:include-configs ["a/solon.edn"]}
             "a/solon.edn" {:ignore ["../gen/"]
                            :rules [(no-todo :a {:files ["../b/**"]})]}}
            ["a/solon.edn: :ignore \"../gen/\"" "a/solon.edn: Rule :a :files \"../b/**\""]]
           ["name clashes"
            (let [config {:rules [(no-todo :same)]
                          :catalogs {:cat {:a "A" :b "B"}}
                          :contexts {:ctx {:text "x"}}
                          :plugins [{:id :plug :bthread 'my.ns/f}]}]
              {"solon.edn" {:include-configs ["*/solon.edn"] :rules [(no-todo :same)]}
               "a/solon.edn" config
               "b/solon.edn" config})
            ["Rule :same is defined in more than one config: the top-level config, a/solon.edn, b/solon.edn"
             "Catalog :cat is defined in more than one config: a/solon.edn, b/solon.edn"
             "Context :ctx is defined in more than one config: a/solon.edn, b/solon.edn"
             "Plugin :plug is defined in more than one config: a/solon.edn, b/solon.edn"]]]]
    (testing label
      (with-project files
        (fn [root]
          (let [message (config-error root)]
            (doseq [part expected]
              (is (str/includes? (str message) part))))))))
  (testing "a symlink out of the root"
    (with-project {"solon.edn" {:rules [(no-todo :outside)]}}
      (fn [outside]
        (with-project {"solon.edn" {:include-configs ["a/solon.edn"]} "a/x" ""}
          (fn [root]
            (fs/create-sym-link (fs/path root "a/solon.edn") (fs/path outside "solon.edn"))
            (is (str/includes? (str (config-error root)) "a/solon.edn")))))))
  (testing "the CLI exits with 2"
    (with-project {"solon.edn" {:include-configs ["a/solon.edn"]}}
      (fn [root]
        (is (= 2 (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
                   (cli/run-cli ["--root" root])))))))
  (testing "the core resolver reads no files, so it refuses instead of ignoring them"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":include-configs needs files read from disk"
                          (config/resolve-config {:include-configs ["a/solon.edn"]
                                                  :rules [(no-todo :a)]})))))

(deftest resolve-config-test
  (testing "resolve-config finds included files under :root"
    (with-project project
      (fn [root]
        (is (= (api/load-config {:root root})
               (api/resolve-config (edn/read-string (slurp (str (fs/path root "solon.edn"))))
                                   {:root root}))))))
  (testing ":root defaults to the current directory"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Included config not found: no/such/solon.edn"
                          (api/resolve-config {:include-configs ["no/such/solon.edn"]})))
    (let [dir (fs/create-temp-dir {:dir "." :prefix ".solon-includes-"})
          path (str (fs/file-name dir) "/solon.edn")]
      (try
        (spit path (pr-str {:rules [(no-todo :here)]}))
        (is (= [:here] (map :id (:rules (api/resolve-config {:include-configs [path]})))))
        (finally
          (fs/delete-tree dir))))))

(deftest schema-test
  (is (m/validate schema/strict-schema {:include-configs ["services/*/solon.edn"] :rules []}))
  (is (not (m/validate schema/strict-schema {:include-configs "services/*/solon.edn"})))
  (is (contains? (get-in (json/read-str (json/write-str (api/config-json-schema)) :key-fn identity)
                         ["$defs" "Config" "properties"])
                 "include-configs")))
