(ns tech.thomascothran.solon.cli-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.cli :as cli]))

(def example-root "examples/basic")
(def example-mock "examples/basic/mock-responses.edn")

(defn- capture-cli
  [args & [extra-opts]]
  (let [stdout (atom [])
        stderr (atom [])
        code (cli/run-cli args
                          (merge {:out-fn #(swap! stdout conj %)
                                  :err-fn #(swap! stderr conj %)}
                                 extra-opts))]
    {:exit-code code
     :out (str/join "\n" @stdout)
     :err (str/join "\n" @stderr)}))

(defn- make-fake-decisions-http
  [captured-urls]
  (fn [url {:keys [body]}]
    (swap! captured-urls conj url)
    (let [req (json/read-str body)
          qs (:questions req)
          answers (into {}
                        (map (fn [[qid q]]
                               [qid
                                (case (:type q)
                                  "noul" {:type "noul" :noul 0.05}
                                  "score" {:type "score"
                                           :score 4.0
                                           :confidence 0.95
                                           :legend {:0 "a" :4 "e"}
                                           :probabilities {:0 0.0 :1 0.0 :2 0.0 :3 0.0 :4 1.0}}
                                  "choice" {:type "choice"
                                            :choice "ledger"
                                            :confidence 0.95
                                            :probabilities {:ledger 0.95 :billing 0.03 :auth 0.02}})]))
                        qs)]
      {:status 200
       :body (json/write-str {:answers answers})})))

(deftest cli-end-to-end-example-test
  (testing "--dry-run matches all 5 expected units (excluding *_test.clj) and exits 0"
    (let [{:keys [exit-code out err]} (capture-cli ["--root" example-root "--dry-run"])]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "skipped: 5"))))

  (testing "--mock-responses runs end-to-end against examples/basic and exits 1 on fails"
    (let [{:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--mock-responses" example-mock])]
      (is (= "" err))
      (is (= 1 exit-code))
      (is (str/includes? out "Solon Verdict: FAIL"))
      (is (str/includes? out "src/app/rules/leaky_sql.clj"))
      (is (str/includes? out "src/app/domain/ledger/invoice_dunning.clj"))
      (is (str/includes? out "src/app/service/checkout.clj"))
      (is (not (str/includes? out "leaky_sql_test.clj")) "Negated test file must not appear")
      (is (not (str/includes? out "src/app/rules/pricing.clj")) "Clean pricing.clj must pass")
      (is (not (str/includes? out "src/app/service/audit.clj")) "Logging-only audit.clj must pass")))

  (testing "mock pass-only default exits 1 on ledger-slice-placement"
    (let [{:keys [exit-code out]} (capture-cli ["--root" example-root "--provider" "mock"])]
      ;; Default mock picks first sorted choice (:auth != :ledger), which trips :ledger-slice-placement!
      (is (= 1 exit-code))
      (is (str/includes? out "ledger-slice-placement"))))

  (testing "warn exits 0 normally and 1 with --strict"
    (let [tmp-file (str (fs/create-temp-file {:prefix "solon-warn-" :suffix ".edn"}))]
      (try
        (spit tmp-file
              (pr-str {[:pure-domain-rules "src/app/rules/pricing.clj"]
                       {:impl-language {:type :noul :noul 0.05}
                        :domain-clarity {:type :score :score 4.8 :confidence 0.95}}
                       [:pure-domain-rules "src/app/rules/leaky_sql.clj"]
                       {:impl-language {:type :noul :noul 0.60}
                        :domain-clarity {:type :score :score 4.0 :confidence 0.90}}
                       [:ledger-slice-placement "src/app/domain/ledger/invoice_dunning.clj"]
                       {:owner {:type :choice
                                :choice :ledger
                                :probabilities {:ledger 0.90 :billing 0.05 :auth 0.05}
                                :confidence 0.90}}
                       [:no-io-except-logging "src/app/service/audit.clj"]
                       {:does-io {:type :noul :noul 0.10}
                        :logging-only {:type :noul :noul 0.95}}
                       [:no-io-except-logging "src/app/service/checkout.clj"]
                       {:does-io {:type :noul :noul 0.10}
                        :logging-only {:type :noul :noul 0.95}}}))
        (let [normal (capture-cli ["--root" example-root "--mock-responses" tmp-file])
              strict (capture-cli ["--root" example-root "--mock-responses" tmp-file "--strict"])]
          (is (= 0 (:exit-code normal)))
          (is (str/includes? (:out normal) "Solon Verdict: WARN"))
          (is (= 1 (:exit-code strict)))
          (is (str/includes? (:out strict) "[strict: exit 1]")))
        (finally
          (fs/delete-if-exists tmp-file)))))

  (testing "openrouter provider path end-to-end via pavlov-ai with injected HTTP stub"
    (let [urls (atom [])
          {:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--provider" "openrouter"]
                       {:http-post-fn (make-fake-decisions-http urls)})]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "evaluated: 5"))
      (is (= #{"https://openrouter.ai/api/alpha/decisions"} (set @urls)))))

  (testing "typesafe provider path end-to-end via pavlov-ai with injected HTTP stub"
    (let [urls (atom [])
          {:keys [exit-code out err]}
          (capture-cli ["--root" example-root "--provider" "typesafe"]
                       {:http-post-fn (make-fake-decisions-http urls)})]
      (is (= "" err))
      (is (= 0 exit-code))
      (is (str/includes? out "Solon Verdict: PASS"))
      (is (str/includes? out "evaluated: 5"))
      (is (= #{"https://api.typesafe.ai/v1/systemone"} (set @urls)))))

  (testing "--format supports markdown, edn, and json; unknown format exits 2"
    (let [md (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "markdown"])
          ed (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "edn"])
          js (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "json"])
          bad (capture-cli ["--root" example-root "--dry-run" "--format" "yaml"])]
      (is (= 1 (:exit-code md)))
      (is (str/includes? (:out md) "## Solon Verdict: **FAIL**"))
      (is (= 1 (:exit-code ed)))
      (is (= :fail (:verdict (edn/read-string (:out ed)))))
      (is (= 1 (:exit-code js)))
      (is (= "fail" (:verdict (json/read-str (:out js)))))
      (is (= 2 (:exit-code bad)))))

  (testing "--format sarif prints a SARIF log with paths from the repository root"
    (let [res (capture-cli ["--root" example-root "--mock-responses" example-mock "--format" "sarif"])
          log (json/read-str (:out res))
          results (get-in log [:runs 0 :results])]
      (is (= 1 (:exit-code res)))
      (is (= "2.1.0" (:version log)))
      (is (= ["error" "error" "error" "warning"] (mapv :level results)))
      (is (= "examples/basic/src/app/rules/leaky_sql.clj"
             (get-in results [0 :locations 0 :physicalLocation :artifactLocation :uri])))))

  (testing "--cache-dir reuses cached evaluations across CLI runs and --no-cache bypasses it"
    (let [tmp-cache (str (fs/create-temp-dir {:prefix "solon-cli-cache-"}))]
      (try
        (let [urls (atom [])
              stub (make-fake-decisions-http urls)
              r1 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache]
                              {:http-post-fn stub})]
          (is (= 0 (:exit-code r1)))
          (is (= 5 (count @urls)))
          (let [r2 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache]
                                {:http-post-fn stub})]
            (is (= 0 (:exit-code r2)))
            (is (= 5 (count @urls)) "Second CLI run hits disk cache")
            (is (str/includes? (:out r2) "cached: 5")))
          (let [r3 (capture-cli ["--root" example-root "--provider" "openrouter" "--cache-dir" tmp-cache "--no-cache"]
                                {:http-post-fn stub})]
            (is (= 0 (:exit-code r3)))
            (is (= 10 (count @urls)) "--no-cache bypasses disk cache")))
        (finally
          (fs/delete-tree tmp-cache)))))

  (testing "CLI parse-args handles git scope flags and rejects invalid combinations"
    (is (= "HEAD" (:commit (cli/parse-args ["--commit" "HEAD"]))))
    (is (= "main...HEAD" (:diff (cli/parse-args ["--diff" "main...HEAD"]))))
    (is (= {:base "main" :working? true}
           (select-keys (cli/parse-args ["--base" "main" "--working"]) [:base :working?])))
    (is (true? (:staged? (cli/parse-args ["--staged"]))))
    (doseq [bad-args [["--commit"]
                      ["--commit" "--staged"]
                      ["--commit" "HEAD" "--working"]
                      ["--base" "main" "--staged"]
                      ["--working" "--staged"]]]
      (let [ex (try (cli/parse-args bad-args) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected cli-error for " bad-args))
        (is (= :solon/cli-error (:type (ex-data ex)))))))

  (testing "--print-schema exits 0 and emits valid Draft 2020-12 JSON Schema"
    (let [{:keys [exit-code out err]} (capture-cli ["--print-schema"])
          parsed (json/read-str out :key-fn identity)]
      (is (= 0 exit-code))
      (is (str/blank? err))
      (is (= "https://json-schema.org/draft/2020-12/schema" (get parsed "$schema")))
      (is (= "#/$defs/Config" (get parsed "$ref")))))

  (testing "CLI auto-discovers solon.json and fails closed with exit 2 when both solon.json and solon.edn exist"
    (let [tmp (fs/create-temp-dir {:prefix "solon-cli-json-"})]
      (try
        (fs/create-dirs (fs/path tmp "src"))
        (spit (str (fs/path tmp "src" "ok.clj")) "(ns ok)\n(defn f [] :ok)\n")
        (spit (str (fs/path tmp "solon.json"))
              (json/write-str
               {"rules" [{"id" "no-todo"
                          "files" ["src/**/*.clj"]
                          "check" {"type" "forbid-patterns" "forbid" ["TODO"]}}]}))
        (let [r1 (capture-cli ["--root" (str tmp)])]
          (is (= 0 (:exit-code r1)))
          (is (str/includes? (:out r1) "PASS")))
        (spit (str (fs/path tmp "solon.edn"))
              "{:rules [{:id :no-todo :files [\"src/**/*.clj\"] :check {:type :forbid-patterns :forbid [\"TODO\"]}}]}")
        (let [r-ambig (capture-cli ["--root" (str tmp)])
              r-explicit (capture-cli ["--root" (str tmp) "--config" (str (fs/path tmp "solon.json"))])]
          (is (= 2 (:exit-code r-ambig)))
          (is (str/includes? (:err r-ambig) "Ambiguous"))
          (is (= 0 (:exit-code r-explicit))))
        (finally
          (fs/delete-tree tmp)))))

  (testing "bad flag or missing config exits 2"
    (is (= 2 (:exit-code (capture-cli ["--unknown-flag"]))))
    (is (= 2 (:exit-code (capture-cli ["--root" "nonexistent-dir-xyz"]))))))

(deftest cli-files-flag-test
  (testing "--files takes every path up to the next flag, and repeats"
    (is (= ["a.clj" "b c.clj" "d.clj"]
           (:files (cli/parse-args ["--files" "a.clj" "b c.clj" "--strict" "--files" "d.clj"]))))
    (is (true? (:strict? (cli/parse-args ["--files" "a.clj" "--strict"])))))

  (testing "bad --files usage exits 2 instead of checking the whole project"
    (doseq [args [["--files"]
                  ["--files" ""]
                  ["--files" "--strict"]
                  ["--files" "solon.edn" "--staged"]
                  ["--files" "solon.edn" "--commit" "HEAD"]
                  ["--files" "solon.edn" "--diff" "HEAD"]
                  ["--files" "solon.edn" "--base" "main"]
                  ["--files" "solon.edn" "--working"]
                  ["--files" "missing.clj"]
                  ["--files" "../../deps.edn"]]]
      (is (= 2 (:exit-code (capture-cli (into ["--root" example-root "--dry-run"] args))))
          (pr-str args)))))

(def ^:private pi-driver
  "Runs the pi extension on one tool_result event, with pi's API stubbed.
   Prints {result, messages, notices}."
  "import { spawnSync } from 'node:child_process';
   const [extension, cwd, event] = process.argv.slice(2);
   let handler; const messages = []; const notices = [];
   (await import(extension)).default({
     on: (_name, f) => { handler = f; },
     sendMessage: (m) => messages.push(m.content),
     exec: async (cmd, args, opts) => {
       const r = spawnSync(cmd, args, { cwd: opts?.cwd, encoding: 'utf8' });
       return { code: r.status, stdout: r.stdout, stderr: r.stderr };
     }});
   const result = await handler(JSON.parse(event),
     { cwd, hasUI: true, ui: { notify: (m) => notices.push(m) } });
   console.log(JSON.stringify({ result: result ?? null, messages, notices }));")

(deftest post-edit-hook-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-hook-"})
        root (str (fs/path tmp "project"))
        file (fn [rel] (str (fs/path root rel)))
        script (str (fs/absolutize "examples/hooks/solon-post-edit.bb"))
        hook (fn [tool-input]
               (shell/sh "bb" script :in (json/write-str {:cwd root :tool_input tool-input})))
        driver (str (fs/path tmp "driver.mjs"))
        pi-hook (fn [event]
                  (let [{:keys [exit out err]}
                        (shell/sh "node" driver (str (fs/absolutize "examples/hooks/solon-pi.ts")) root
                                  (json/write-str (merge {:toolName "edit"
                                                          :isError false
                                                          :content [{:type "text" :text "Edited"}]}
                                                         event)))]
                    (is (= 0 exit) err)
                    (json/read-str out)))
        silent {:result nil :messages [] :notices []}]
    (try
      (fs/create-dirs (fs/path root "src"))
      (shell/sh "git" "init" "-q" :dir root)
      (spit (file "bb.edn")
            (pr-str {:deps {'tech.thomascothran/solon {:local/root (str (fs/absolutize "."))}}
                     :tasks {'solon {:requires '([tech.thomascothran.solon.cli :as cli])
                                     :task '(System/exit (cli/run-cli *command-line-args*))}}}))
      (spit (file "solon.edn")
            (pr-str {:rules [{:id :no-todo
                              :files ["src/*.clj"]
                              :check {:type :forbid-patterns :forbid ["TODO"]}}]}))
      (spit (file "src/bad.clj") "(ns bad)\n;; TODO\n")
      (spit (file "src/ok.clj") "(ns ok)\n")
      (spit (str (fs/path tmp "outside.clj")) ";; TODO\n")
      (spit driver pi-driver)
      (shell/sh "git" "add" "." :dir root)
      (shell/sh "git" "-c" "user.name=t" "-c" "user.email=t@example.com"
                "commit" "-qm" "init" :dir root)
      (shell/sh "git" "worktree" "add" "-q" "../worktree" :dir root)

      (testing "Claude Code: violations go to stderr with exit 2"
        (let [{:keys [exit err]} (hook {:file_path (file "src/bad.clj")})]
          (is (= 2 exit) err)
          (is (str/includes? err "src/bad.clj:2"))))

      (testing "Codex: paths come from the patch, relative to cwd"
        (let [{:keys [exit err]} (hook {:command (str "*** Begin Patch\n"
                                                      "*** Delete File: src/gone.clj\n"
                                                      "*** Update File: src/old.clj\n"
                                                      "*** Move to: src/bad.clj\n"
                                                      "*** End Patch\n")})]
          (is (= 2 exit) err)
          (is (str/includes? err "src/bad.clj:2"))))

      (testing "clean files, files outside the project, and other tools pass silently"
        (doseq [input [{:file_path (file "src/ok.clj")}
                       {:file_path (str (fs/path tmp "outside.clj"))}
                       {:command "ls"}]]
          (is (= {:exit 0 :out "" :err ""}
                 (select-keys (hook input) [:exit :out :err])))))

      (testing "files in another worktree of the same repository are checked there"
        (let [path (str (fs/path tmp "worktree/src/bad.clj"))]
          (is (= 2 (:exit (hook {:file_path path}))))
          (is (some? (:result (pi-hook {:input {:path path}}))))))

      (testing "pi: violations are added to the edit's own result"
        (let [{:keys [result messages]} (pi-hook {:input {:path "src/bad.clj"}})]
          (is (= "Edited" (get-in result [:content 0 :text])))
          (is (str/includes? (str (get-in result [:content 1 :text])) "src/bad.clj:2"))
          (is (= [] messages))))

      (testing "pi: an edit made by a codemode script messages the agent instead"
        (let [{:keys [result messages]} (pi-hook {:input {:path "src/bad.clj"}
                                                  :parentToolCallId "call-1"})]
          (is (nil? result))
          (is (str/includes? (str (first messages)) "src/bad.clj:2"))))

      (testing "pi: clean files, outside files, failed edits, and other tools pass silently"
        (doseq [event [{:input {:path "src/ok.clj"}}
                       {:input {:path "../outside.clj"}}
                       {:input {:path "src/bad.clj"} :isError true}
                       {:input {:path "src/bad.clj"} :toolName "read"}]]
          (is (= silent (pi-hook event)))))

      (testing "a Solon error is not presented to the agent as a problem with its edit"
        (spit (file "solon.edn") "{:rules")
        (is (= 1 (:exit (hook {:file_path (file "src/ok.clj")}))))
        (let [{:keys [notices] :as res} (pi-hook {:input {:path "src/ok.clj"}})]
          (is (= 1 (count notices)))
          (is (= silent (assoc res :notices [])))))
      (finally
        (fs/delete-tree tmp)))))
