(ns tech.thomascothran.solon.host.git-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.cli :as cli]
            [tech.thomascothran.solon.host.git :as host-git]))

(defn- git!
  [repo & args]
  (let [{:keys [exit out err]} (host-git/run-git repo (vec args))]
    (when-not (zero? exit)
      (throw (ex-info (str "Test git command failed: git " (str/join " " args)
                           " -> " (str/trim (if (str/blank? err) out err)))
                      {:args args :exit exit :out out :err err})))
    (str/trim out)))

(defn- write-file!
  [root rel content]
  (let [p (fs/path root rel)]
    (fs/create-dirs (fs/parent p))
    (spit (str p) content)))

(defn- init-repo!
  [dir]
  (git! dir "init" "-b" "main")
  (git! dir "config" "user.name" "Solon Test")
  (git! dir "config" "user.email" "solon@example.com")
  (git! dir "config" "commit.gpgsign" "false")
  dir)

(defn- commit-all!
  [repo msg]
  (git! repo "add" "-A")
  (git! repo "commit" "-m" msg)
  (git! repo "rev-parse" "HEAD"))

(defn- with-temp-dir
  [prefix f]
  (let [tmp (fs/create-temp-dir {:prefix prefix})]
    (try
      (f (str tmp))
      (finally
        (fs/delete-tree tmp)))))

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

(def sample-solon-edn
  (pr-str
   {:ignore ["generated/**"]
    :rules [{:id :no-sql
             :files ["src/**/*.clj" "!src/**/*_test.clj"]
             :questions {:sql {:type :noul
                               :ask "Does this file contain raw SQL?"
                               :fail [:>= 0.80]
                               :message "Keep SQL out of src."}}}]}))

(defn- make-sql-content-http
  "Stub decision-model HTTP handler that flags any file whose content contains SELECT."
  [calls-atom]
  (fn [_url {:keys [body]}]
    (swap! calls-atom inc)
    (let [req (json/read-str body)
          content (or (:state req) "")
          has-sql? (str/includes? content "SELECT")]
      {:status 200
       :body (json/write-str {:answers {:sql {:type "noul"
                                              :noul (if has-sql? 0.95 0.05)}}})})))

(deftest parse-scope-opts-validation-test
  (testing "returns nil when no git scope flags are provided"
    (is (nil? (host-git/parse-scope-opts {})))
    (is (nil? (host-git/parse-scope-opts {:working? false :staged? false}))))

  (testing "parses all valid single and composable scope modes"
    (is (= {:mode :commit :ref "HEAD" :source :git-object}
           (host-git/parse-scope-opts {:commit "HEAD"})))
    (is (= {:mode :diff-range :range "main..HEAD" :dots :two :from "main" :to "HEAD" :source :git-object}
           (host-git/parse-scope-opts {:diff "main..HEAD"})))
    (is (= {:mode :diff-range :range "main...HEAD" :dots :three :from "main" :to "HEAD" :source :git-object}
           (host-git/parse-scope-opts {:diff "main...HEAD"})))
    (is (= {:mode :diff-range :range "main.." :dots :two :from "main" :to "HEAD" :source :git-object}
           (host-git/parse-scope-opts {:diff "main.."})))
    (is (= {:mode :diff-working :ref "main" :source :working-tree}
           (host-git/parse-scope-opts {:diff "main"})))
    (is (= {:mode :base :base "main" :source :git-object}
           (host-git/parse-scope-opts {:base "main"})))
    (is (= {:mode :base-working :base "main" :source :working-tree}
           (host-git/parse-scope-opts {:base "main" :working? true})))
    (is (= {:mode :working :source :working-tree}
           (host-git/parse-scope-opts {:working? true})))
    (is (= {:mode :staged :source :index}
           (host-git/parse-scope-opts {:staged? true}))))

  (testing "rejects invalid flag combinations and malformed refs"
    (doseq [bad [{:commit "HEAD" :staged? true}
                 {:commit "HEAD" :working? true}
                 {:diff "main" :working? true}
                 {:diff "main..HEAD" :base "main"}
                 {:base "main" :staged? true}
                 {:working? true :staged? true}
                 {:commit ""}
                 {:commit "--staged"}
                 {:diff "..."}
                 {:diff ".."}
                 {:base "-bad"}]]
      (let [ex (try
                 (host-git/parse-scope-opts bad)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex) (str "Expected exception for " (pr-str bad)))
        (is (= :solon/invalid-config (:type (ex-data ex))))))))

(deftest repo-path-prefix-test
  (with-temp-dir "solon-git-prefix-"
    (fn [dir]
      (fs/create-dirs (fs/path dir "services" "billing"))
      (is (= "" (host-git/repo-path-prefix (str (fs/path dir "services"))))
          "outside a Git repository")
      (init-repo! dir)
      (is (= "" (host-git/repo-path-prefix dir)))
      (is (= "services/billing/"
             (host-git/repo-path-prefix (str (fs/path dir "services" "billing"))))))))

(deftest commit-scope-root-historical-merge-and-empty-test
  (with-temp-dir "solon-git-commit-"
    (fn [repo]
      (init-repo! repo)
      (write-file! repo "solon.edn" sample-solon-edn)
      (write-file! repo "src/root_file.clj" "(ns root-file) (def x 1)")
      (let [c1 (commit-all! repo "Root commit")]

        (write-file! repo "src/second.clj" "(ns second) (def q \"SELECT * FROM t\")")
        (let [c2 (commit-all! repo "Add second file with SQL")]

          ;; Dirty working tree should NOT leak when auditing committed refs
          (write-file! repo "src/root_file.clj" "(ns root-file) (def q \"SELECT * FROM dirty\")")
          (write-file! repo "src/untracked.clj" "(ns untracked) (def q \"SELECT *\")")

          (testing "root commit lists files added in initial commit and reads from git object"
            (let [calls (atom 0)
                  res (api/check! {:root repo
                                   :commit c1
                                   :provider :openrouter
                                   :http-post-fn (make-sql-content-http calls)})]
              (is (= :pass (:verdict res)))
              (is (= 0 (:exit-code res)))
              (is (= 1 @calls))
              (is (= :commit (get-in res [:git-scope :mode])))
              (is (= c1 (get-in res [:git-scope :resolved-ref])))
              (is (= :git-object (get-in res [:git-scope :source])))
              (is (= 2 (get-in res [:git-scope :affected-files])))))

          (testing "second commit evaluates only src/second.clj at c2"
            (let [calls (atom 0)
                  res (api/check! {:root repo
                                   :commit c2
                                   :provider :openrouter
                                   :http-post-fn (make-sql-content-http calls)})]
              (is (= :fail (:verdict res)))
              (is (= 1 (:exit-code res)))
              (is (= 1 @calls))
              (is (= ["src/second.clj"]
                     (mapv #(get-in % [:target :path])
                           (get-in res [:policy-result :findings]))))))

          ;; Clean working tree, test empty commit and merge commit
          (git! repo "checkout" "--" "src/root_file.clj")
          (fs/delete-if-exists (fs/path repo "src/untracked.clj"))
          (git! repo "commit" "--allow-empty" "-m" "Empty commit")
          (let [empty-sha (git! repo "rev-parse" "HEAD")
                calls (atom 0)
                res (api/check! {:root repo
                                 :commit empty-sha
                                 :provider :openrouter
                                 :http-post-fn (make-sql-content-http calls)})]
            (is (= :pass (:verdict res)))
            (is (= 0 @calls))
            (is (= 0 (get-in res [:git-scope :affected-files]))))

          ;; Branch & merge commit
          (git! repo "checkout" "-b" "feat")
          (write-file! repo "src/from_feat.clj" "(ns from-feat) (def ok 1)")
          (commit-all! repo "Feature commit")
          (git! repo "checkout" "main")
          (git! repo "merge" "--no-ff" "feat" "-m" "Merge feat")
          (let [merge-sha (git! repo "rev-parse" "HEAD")
                extracted (host-git/extract-git-file-facts
                           {:root repo
                            :ignore []
                            :scope (host-git/parse-scope-opts {:commit merge-sha})})]
            (is (= ["src/from_feat.clj"] (mapv :path (:files extracted))))))))))

(deftest diff-and-base-scopes-test
  (with-temp-dir "solon-git-diff-base-"
    (fn [repo]
      (init-repo! repo)
      (write-file! repo "solon.edn" sample-solon-edn)
      (write-file! repo "src/a.clj" "(ns a) (def a 1)")
      (let [c-base (commit-all! repo "Initial on main")]

        ;; Feature branch diverges from main
        (git! repo "checkout" "-b" "feature")
        (write-file! repo "src/feat_clean.clj" "(ns feat-clean) (def ok 1)")
        (let [c-feat1 (commit-all! repo "Feature commit 1")]
          (write-file! repo "src/feat_sql.clj" "(ns feat-sql) (def q \"SELECT 1\")")
          (let [c-feat2 (commit-all! repo "Feature commit 2")]

            ;; Advance main independently with a SQL file that should NOT appear in PR merge-base diff
            (git! repo "checkout" "main")
            (write-file! repo "src/main_only_sql.clj" "(ns main-only) (def q \"SELECT 2\")")
            (commit-all! repo "Advance main")

            ;; Back on feature branch with local uncommitted + untracked edits
            (git! repo "checkout" "feature")
            (write-file! repo "src/feat_clean.clj" "(ns feat-clean) (def q \"SELECT local-wip\")")
            (write-file! repo "src/untracked_wip.clj" "(ns untracked-wip) (def q \"SELECT untracked\")")

            (testing "--base main evaluates committed PR diff (main...HEAD) at HEAD without leaking main or local WIP"
              (let [calls (atom 0)
                    res (api/check! {:root repo
                                     :base "main"
                                     :provider :openrouter
                                     :http-post-fn (make-sql-content-http calls)})
                    evaluated-paths (set (map #(get-in % [:target :path])
                                              (get-in res [:policy-result :evaluated-units])))
                    finding-paths (set (map #(get-in % [:target :path])
                                            (get-in res [:policy-result :findings])))]
                (is (= :fail (:verdict res)))
                (is (= 2 @calls))
                (is (= #{"src/feat_clean.clj" "src/feat_sql.clj"} evaluated-paths))
                (is (= #{"src/feat_sql.clj"} finding-paths) "Dirty edit to feat_clean.clj must not leak into --base")
                (is (= :base (get-in res [:git-scope :mode])))
                (is (= c-base (get-in res [:git-scope :merge-base])))))

            (testing "--base main --working evaluates branch commits + local WIP + untracked files"
              (let [calls (atom 0)
                    res (api/check! {:root repo
                                     :base "main"
                                     :working? true
                                     :provider :openrouter
                                     :http-post-fn (make-sql-content-http calls)})
                    finding-paths (set (map #(get-in % [:target :path])
                                            (get-in res [:policy-result :findings])))]
                (is (= :fail (:verdict res)))
                (is (= 3 @calls))
                (is (= #{"src/feat_clean.clj" "src/feat_sql.clj" "src/untracked_wip.clj"} finding-paths))
                (is (= :base-working (get-in res [:git-scope :mode])))
                (is (= :working-tree (get-in res [:git-scope :source])))))

            (testing "--diff two-dot (A..B and A..) reads from right-hand commit"
              (let [ex1 (host-git/extract-git-file-facts
                         {:root repo :ignore []
                          :scope (host-git/parse-scope-opts {:diff (str c-base ".." c-feat1)})})
                    ex2 (host-git/extract-git-file-facts
                         {:root repo :ignore []
                          :scope (host-git/parse-scope-opts {:diff (str c-feat1 "..")})})]
                (is (= ["src/feat_clean.clj"] (mapv :path (:files ex1))))
                (is (= "(ns feat-clean) (def ok 1)" (:content (first (:files ex1)))))
                (is (= ["src/feat_sql.clj"] (mapv :path (:files ex2))))
                (is (= c-feat2 (get-in ex2 [:git-scope :resolved-to])))))

            (testing "--diff three-dot (main...HEAD) matches merge-base diff and reads at HEAD"
              (let [ex (host-git/extract-git-file-facts
                        {:root repo :ignore []
                         :scope (host-git/parse-scope-opts {:diff "main...HEAD"})})]
                (is (= ["src/feat_clean.clj" "src/feat_sql.clj"] (mapv :path (:files ex))))
                (is (= c-base (get-in ex [:git-scope :merge-base])))))

            (testing "--diff single ref compares ref to working tree + untracked files"
              (let [ex (host-git/extract-git-file-facts
                        {:root repo :ignore []
                         :scope (host-git/parse-scope-opts {:diff c-feat1})})]
                (is (= ["src/feat_clean.clj" "src/feat_sql.clj" "src/untracked_wip.clj"]
                       (mapv :path (:files ex))))
                (is (str/includes? (:content (first (:files ex))) "local-wip"))))))))))

(deftest working-and-staged-scopes-test
  (with-temp-dir "solon-git-work-staged-"
    (fn [repo]
      (init-repo! repo)
      (write-file! repo "solon.edn" sample-solon-edn)
      (write-file! repo "src/clean.clj" "(ns clean) (def ok 1)")

      (testing "--staged and --working work even on an unborn repository (before first commit)"
        (git! repo "add" "solon.edn" "src/clean.clj")
        (write-file! repo "src/untracked_initial.clj" "(ns untracked-initial) (def x 2)")
        (let [staged-ex (host-git/extract-git-file-facts
                         {:root repo :ignore []
                          :scope (host-git/parse-scope-opts {:staged? true})})
              work-ex (host-git/extract-git-file-facts
                       {:root repo :ignore []
                        :scope (host-git/parse-scope-opts {:working? true})})]
          (is (= ["solon.edn" "src/clean.clj"] (mapv :path (:files staged-ex))))
          (is (= ["solon.edn" "src/clean.clj" "src/untracked_initial.clj"]
                 (mapv :path (:files work-ex))))))

      (commit-all! repo "Initial commit")

      (testing "--staged reads from Git index, NOT subsequent unstaged working-tree edits"
        (write-file! repo "src/clean.clj" "(ns clean) (def q \"SELECT from-index\")")
        (git! repo "add" "src/clean.clj")
        ;; Overwrite working tree AFTER staging with clean code
        (write-file! repo "src/clean.clj" "(ns clean) (def ok \"cleaned-in-worktree\")")
        (write-file! repo "src/unstaged_new.clj" "(ns unstaged-new) (def q \"SELECT untracked\")")

        (let [calls (atom 0)
              staged-res (api/check! {:root repo
                                      :staged? true
                                      :provider :openrouter
                                      :http-post-fn (make-sql-content-http calls)})]
          (is (= :fail (:verdict staged-res)) "Staged index contains SELECT and must fail")
          (is (= 1 @calls))
          (is (= :staged (get-in staged-res [:git-scope :mode])))
          (is (= :index (get-in staged-res [:git-scope :source]))))

        (let [calls (atom 0)
              work-res (api/check! {:root repo
                                    :working? true
                                    :provider :openrouter
                                    :http-post-fn (make-sql-content-http calls)})
              finding-paths (mapv #(get-in % [:target :path])
                                  (get-in work-res [:policy-result :findings]))]
          (is (= :fail (:verdict work-res)))
          (is (= 2 @calls) "Evaluates modified src/clean.clj + untracked src/unstaged_new.clj")
          (is (= ["src/unstaged_new.clj"] finding-paths)
              "Working tree version of src/clean.clj is clean; untracked file has SQL"))))))

(deftest renames-deletes-subdir-root-and-ignores-test
  (with-temp-dir "solon-git-edge-cases-"
    (fn [repo]
      (init-repo! repo)
      ;; Force diff.relative=true in repo config to verify Solon overrides it safely
      (git! repo "config" "diff.relative" "true")
      (write-file! repo ".gitignore" "*.log\n!keep.log\n")
      (write-file! repo "outside/other.clj" "(ns other) (def q \"SELECT outside\")")
      (write-file! repo "service/solon.edn" sample-solon-edn)
      (write-file! repo "service/src/old_name.clj" "(ns old-name) (def a 1)")
      (write-file! repo "service/src/to_delete.clj" "(ns to-delete) (def q \"SELECT gone\")")
      (write-file! repo "service/generated/auto.clj" "(ns auto) (def q \"SELECT gen\")")
      (commit-all! repo "Initial layout")

      ;; Rename, delete, modify outside root, add ignored + negated + spaced path
      (git! repo "mv" "service/src/old_name.clj" "service/src/new name.clj")
      (git! repo "rm" "service/src/to_delete.clj")
      (write-file! repo "outside/other.clj" "(ns other) (def q \"SELECT outside-v2\")")
      (write-file! repo "service/generated/auto2.clj" "(ns auto2) (def q \"SELECT gen2\")")
      (write-file! repo "service/debug.log" "ignored log")
      (write-file! repo "service/keep.log" "kept log")
      (git! repo "add" "-f" "service/debug.log")
      (let [c2 (commit-all! repo "Rename, delete, and add files")]

        (testing "subdirectory --root strips prefix, excludes outside files, handles renames/deletes/spaces/ignores"
          (let [service-root (str (fs/path repo "service"))
                extracted (host-git/extract-git-file-facts
                           {:root service-root
                            :ignore ["generated/**"]
                            :scope (host-git/parse-scope-opts {:commit c2})})]
            (is (= ["keep.log" "src/new name.clj"] (mapv :path (:files extracted))))
            (is (= 2 (get-in extracted [:git-scope :affected-files])))))

        (testing "api/check! against subdirectory --root evaluates only matching non-deleted files"
          (let [service-root (str (fs/path repo "service"))
                calls (atom 0)
                res (api/check! {:root service-root
                                 :commit c2
                                 :provider :openrouter
                                 :http-post-fn (make-sql-content-http calls)})]
            (is (= :pass (:verdict res)))
            (is (= 1 @calls))
            (is (= ["src/new name.clj"]
                   (mapv #(get-in % [:target :path])
                         (get-in res [:policy-result :evaluated-units]))))))))))

(deftest disk-cache-reuse-across-git-scopes-test
  (with-temp-dir "solon-git-cache-"
    (fn [repo]
      (let [cache-dir (str (fs/path repo ".test-cache"))]
        (init-repo! repo)
        (write-file! repo "solon.edn" sample-solon-edn)
        (write-file! repo "src/a.clj" "(ns a) (def a 1)")
        (let [c1 (commit-all! repo "Commit 1")
              calls (atom 0)
              stub (make-sql-content-http calls)
              r1 (api/check! {:root repo
                              :commit c1
                              :provider :openrouter
                              :cache-dir cache-dir
                              :http-post-fn stub})
              r2 (api/check! {:root repo
                              :commit c1
                              :provider :openrouter
                              :cache-dir cache-dir
                              :http-post-fn stub})]
          (is (= :pass (:verdict r1)))
          (is (= 1 @calls))
          (is (= 0 (get-in r1 [:policy-result :counts :cached])))
          (is (= :pass (:verdict r2)))
          (is (= 1 @calls) "Second run at same commit hits SHA-256 disk cache")
          (is (= 1 (get-in r2 [:policy-result :counts :cached]))))))))

(deftest fail-closed-git-errors-and-cli-reports-test
  (testing "non-git directory fails closed with :solon/git-error and CLI exit 2"
    (with-temp-dir "solon-non-git-"
      (fn [dir]
        (write-file! dir "solon.edn" sample-solon-edn)
        (write-file! dir "src/a.clj" "(ns a)")
        (let [ex (try
                   (api/check! {:root dir :commit "HEAD" :dry-run? true})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= :solon/git-error (:type (ex-data ex)))))
        (let [{:keys [exit-code err]} (capture-cli ["--root" dir "--commit" "HEAD" "--dry-run"])]
          (is (= 2 exit-code))
          (is (str/includes? err "Not a Git repository"))))))

  (testing "invalid refs, unrelated histories, and CLI multi-format scope reports"
    (with-temp-dir "solon-git-cli-"
      (fn [repo]
        (init-repo! repo)
        (write-file! repo "solon.edn" sample-solon-edn)
        (write-file! repo "src/a.clj" "(ns a) (def ok 1)")
        (commit-all! repo "Commit 1")

        ;; Invalid commit, diff, and base refs fail closed with exit 2
        (doseq [args [["--root" repo "--commit" "no-such-ref" "--dry-run"]
                      ["--root" repo "--diff" "no-such-ref..HEAD" "--dry-run"]
                      ["--root" repo "--base" "no-such-ref" "--dry-run"]
                      ["--root" repo "--commit" "HEAD" "--staged" "--dry-run"]
                      ["--root" repo "--diff" "HEAD" "--working" "--dry-run"]]]
          (let [{:keys [exit-code err]} (capture-cli args)]
            (is (= 2 exit-code) (str "Expected exit 2 for " args))
            (is (str/includes? err "Solon error:"))))

        ;; Unrelated orphan branch has no merge-base -> fails closed
        (git! repo "checkout" "--orphan" "orphan-branch")
        (git! repo "rm" "-rf" ".")
        (write-file! repo "solon.edn" sample-solon-edn)
        (write-file! repo "src/orphan.clj" "(ns orphan)")
        (commit-all! repo "Orphan commit")
        (let [{:keys [exit-code err]} (capture-cli ["--root" repo "--base" "main" "--dry-run"])]
          (is (= 2 exit-code))
          (is (str/includes? err "merge-base")))

        ;; Back on main: verify all 4 report formats surface git scope metadata
        (git! repo "checkout" "main")
        (let [term (capture-cli ["--root" repo "--commit" "HEAD" "--dry-run" "--format" "terminal"])
              md   (capture-cli ["--root" repo "--commit" "HEAD" "--dry-run" "--format" "markdown"])
              ed   (capture-cli ["--root" repo "--commit" "HEAD" "--dry-run" "--format" "edn"])
              js   (capture-cli ["--root" repo "--commit" "HEAD" "--dry-run" "--format" "json"])]
          (is (= 0 (:exit-code term)))
          (is (str/includes? (:out term) "Scope: git commit HEAD (source: git-object, affected files: 2)"))
          (is (= 0 (:exit-code md)))
          (is (str/includes? (:out md) "- **Scope:** `git commit HEAD` (source: `git-object`, affected files: 2)"))
          (is (= 0 (:exit-code ed)))
          (is (= :commit (get-in (edn/read-string (:out ed)) [:git-scope :mode])))
          (is (= 0 (:exit-code js)))
          (is (= "commit" (get-in (json/read-str (:out js)) [:git-scope :mode])))))))

  (testing "combining git scope with custom :extract-fn fails fast"
    (let [ex (try
               (api/check! {:config {:rules [{:id :r :files ["**/*.clj"]
                                              :questions {:q {:type :noul :ask "?" :fail [:>= 0.8]}}}]}
                            :extract-fn (constantly [])
                            :staged? true})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (= :solon/invalid-config (:type (ex-data ex)))))))

(deftest git-context-resolution-matches-active-source-test
  (with-temp-dir "solon-git-ctx-"
    (fn [repo]
      (init-repo! repo)
      (write-file! repo "docs/domains.md" "# Domains commit-1")
      (write-file! repo "docs/domains/billing.md" "# Billing commit-1")
      (write-file! repo "src/billing.clj" "(ns billing) ;; v1")
      (write-file! repo "solon.edn"
                   (pr-str
                    {:provider {:type :openrouter :model "typesafe/jev-1.14"}
                     :contexts {:domains {:file "docs/domains.md"}
                                :all-domains {:files ["docs/domains/*.md"]}}
                     :rules [{:id :billing-check
                              :files ["src/**/*.clj"]
                              :context [:domains :all-domains]
                              :questions {:ok {:type :noul :ask "Matches domain?" :fail [:< 0.5]}}}]}))
      (let [c1 (commit-all! repo "Initial commit with v1 docs")]
        ;; Branch with code change (docs untouched on branch vs main)
        (git! repo "checkout" "-b" "feat")
        (write-file! repo "src/billing.clj" "(ns billing) ;; v2 on branch")
        (write-file! repo "docs/domains/stocking.md" "# Stocking commit-2")
        (let [_c2 (commit-all! repo "Branch changes")]
          ;; Stage v3 edits, then leave v4 unstaged edits + untracked doc in working tree
          (write-file! repo "docs/domains.md" "# Domains staged-v3")
          (write-file! repo "src/billing.clj" "(ns billing) ;; staged-v3")
          (git! repo "add" "docs/domains.md" "src/billing.clj")
          (write-file! repo "docs/domains.md" "# Domains working-v4")
          (write-file! repo "docs/domains/untracked.md" "# Untracked working doc")
          (write-file! repo "src/billing.clj" "(ns billing) ;; working-v4")

          (let [run-capture
                (fn [opts]
                  (let [seen (atom [])
                        http-stub (fn [_url {:keys [body]}]
                                    (swap! seen conj (json/read-str body))
                                    {:status 200
                                     :body (json/write-str
                                            {:answers {:ok {:type "noul" :noul 0.95}}})})]
                    (api/check! (merge {:root repo
                                        :provider :openrouter
                                        :cache? false
                                        :http-post-fn http-stub}
                                       opts))
                    @seen))]

            (testing "--commit reads context docs at the historical commit, ignoring dirty working tree"
              (let [reqs (run-capture {:commit c1})
                    st (:state (first reqs))]
                (is (= 1 (count reqs)))
                (is (= "(ns billing) ;; v1" (get-in st [:target :content])))
                (is (= "# Domains commit-1" (get-in st [:context :domains])))
                (is (= {(keyword "docs/domains/billing.md") "# Billing commit-1"}
                       (get-in st [:context :all-domains])))))

            (testing "--base main reads context docs at HEAD (including unchanged docs/domains.md)"
              (let [reqs (run-capture {:base "main"})
                    st (:state (first reqs))]
                (is (= 1 (count reqs)))
                (is (= "(ns billing) ;; v2 on branch" (get-in st [:target :content])))
                (is (= "# Domains commit-1" (get-in st [:context :domains])))
                (is (= {(keyword "docs/domains/billing.md") "# Billing commit-1"
                        (keyword "docs/domains/stocking.md") "# Stocking commit-2"}
                       (get-in st [:context :all-domains])))))

            (testing "--staged reads context docs from Git index, ignoring unstaged edits & untracked docs"
              (let [reqs (run-capture {:staged? true})
                    st (:state (first reqs))]
                (is (= 1 (count reqs)))
                (is (= "(ns billing) ;; staged-v3" (get-in st [:target :content])))
                (is (= "# Domains staged-v3" (get-in st [:context :domains])))
                (is (= {(keyword "docs/domains/billing.md") "# Billing commit-1"
                        (keyword "docs/domains/stocking.md") "# Stocking commit-2"}
                       (get-in st [:context :all-domains])))))

            (testing "--working reads context docs from working tree including untracked docs"
              (let [reqs (run-capture {:working? true})
                    st (:state (first reqs))]
                (is (= 1 (count reqs)))
                (is (= "(ns billing) ;; working-v4" (get-in st [:target :content])))
                (is (= "# Domains working-v4" (get-in st [:context :domains])))
                (is (= {(keyword "docs/domains/billing.md") "# Billing commit-1"
                        (keyword "docs/domains/stocking.md") "# Stocking commit-2"
                        (keyword "docs/domains/untracked.md") "# Untracked working doc"}
                       (get-in st [:context :all-domains])))))

            (testing "missing context file at historical commit fails closed with exit code 2"
              ;; docs/domains/stocking.md did not exist in c1
              (write-file! repo "solon-missing.edn"
                           (pr-str
                            {:contexts {:stocking {:file "docs/domains/stocking.md"}}
                             :rules [{:id :r
                                      :files ["src/**/*.clj"]
                                      :context [:stocking]
                                      :questions {:ok {:type :noul :ask "Ok?" :fail [:< 0.5]}}}]}))
              (let [{:keys [exit-code err]}
                    (capture-cli ["--root" repo
                                  "--config" (str (fs/path repo "solon-missing.edn"))
                                  "--commit" c1
                                  "--dry-run"])]
                (is (= 2 exit-code))
                (is (str/includes? err "docs/domains/stocking.md"))))))))))

;; ---------------------------------------------------------------------------
;; Milestone 5: Hunk-Level Diff Filtering & Surrounding Graph Context Loading
;; ---------------------------------------------------------------------------

(deftest parse-unified-diff-hunks-test
  (testing "Parses single-line, multi-line, multi-hunk, pure-deletion, and deleted-file diffs"
    (let [diff (str/join "\n"
                         ["diff --git a/src/a.clj b/src/a.clj"
                          "--- a/src/a.clj"
                          "+++ b/src/a.clj"
                          "@@ -4,0 +5 @@ (defn alpha)"
                          "+  :added"
                          "@@ -12,2 +13,4 @@ (defn beta)"
                          "+  :line1"
                          "@@ -25,3 +28,0 @@ (defn gamma)"
                          "-  :deleted"
                          "diff --git a/src/removed.clj b/src/removed.clj"
                          "--- a/src/removed.clj"
                          "+++ /dev/null"
                          "@@ -1,5 +0,0 @@"
                          "-gone"])
          parsed (host-git/parse-unified-diff-hunks diff)]
      (is (= {"src/a.clj" [[5 5] [13 16] [28 28]]}
             parsed)))))

(deftest git-hunk-level-symbol-filtering-test
  (with-temp-dir "solon-m5-hunks-"
    (fn [repo]
      (init-repo! repo)
      (write-file! repo "src/app/multi.clj"
                   (str "(ns app.multi)\n\n"
                        "(defn alpha\n  \"Alpha doc.\"\n  [x]\n  (inc x))\n\n"
                        "(defn beta\n  \"Beta doc.\"\n  [x]\n  (+ x 2))\n\n"
                        "(defn gamma\n  \"Gamma doc.\"\n  [x]\n  (* x 3))\n"))
      (commit-all! repo "Initial multi-fn file")

      ;; Edit ONLY beta (lines 8-11); alpha and gamma remain untouched
      (write-file! repo "src/app/multi.clj"
                   (str "(ns app.multi)\n\n"
                        "(defn alpha\n  \"Alpha doc.\"\n  [x]\n  (inc x))\n\n"
                        "(defn beta\n  \"Beta updated doc.\"\n  [x]\n  (+ x 20))\n\n"
                        "(defn gamma\n  \"Gamma doc.\"\n  [x]\n  (* x 3))\n"))
      (commit-all! repo "Edit only beta")

      (let [evaluated-syms (atom [])
            cfg {:rules [{:id :fn-review
                          :scope :public-fn
                          :files ["src/**/*.clj"]
                          :questions {:ok {:type :noul :ask "Ok?" :fail [:< 0.50]}}}
                         {:id :doc-review
                          :scope :docstring
                          :files ["src/**/*.clj"]
                          :questions {:ok {:type :noul :ask "Good doc?" :fail [:< 0.50]}}}]}
            res (api/check! {:root repo
                             :config cfg
                             :commit "HEAD"
                             :provider :mock
                             :mock-responses (fn [{:keys [rule-id target]}]
                                               (swap! evaluated-syms conj [rule-id (:symbol target)])
                                               {:ok {:noul 0.95}})})]
        (is (= :pass (:verdict res)))
        (is (= #{[:fn-review "app.multi/beta"]
                 [:doc-review "app.multi/beta"]}
               (set @evaluated-syms))
            "Hunk-level diff filtering must only evaluate beta, skipping untouched alpha and gamma")))))

(deftest git-surrounding-graph-context-loading-test
  (with-temp-dir "solon-m5-graph-"
    (fn [repo]
      (init-repo! repo)
      ;; Commit 1: clean 3-layer chain + clean billing/ledger modules
      (write-file! repo "src/app/domain/orders.clj"
                   "(ns app.domain.orders\n  (:require [app.service.billing :as billing]))\n(defn place [] (billing/charge))\n")
      (write-file! repo "src/app/domain/catalog.clj"
                   "(ns app.domain.catalog)\n(defn list-items [] [:a :b])\n")
      (write-file! repo "src/app/service/billing.clj"
                   "(ns app.service.billing\n  (:require [app.infra.db :as db]))\n(defn charge [] (db/run))\n")
      (write-file! repo "src/app/infra/db.clj"
                   "(ns app.infra.db)\n(defn run [] :pure-in-memory)\n")
      (write-file! repo "src/app/domain/billing/internal.clj"
                   "(ns app.domain.billing.internal)\n(defn secret [] :shh)\n")
      (write-file! repo "src/app/domain/ledger/core.clj"
                   "(ns app.domain.ledger.core)\n(defn post [] :ok)\n")
      (commit-all! repo "Initial clean repo")

      ;; Commit 2: edit ONLY downstream infra/db.clj to add DB I/O
      (write-file! repo "src/app/infra/db.clj"
                   "(ns app.infra.db)\n(defn run [] [:jdbc/execute \"INSERT ...\"])\n")
      (let [c-db (commit-all! repo "Add DB call in infra/db")]
        (testing "Hybrid graph rule in --commit mode loads surrounding graph and catches upstream domain/orders.clj"
          (let [evaluated-paths (atom #{})
                cfg {:rules [{:id :domain-no-db
                              :files ["src/**/domain/**/*.clj"]
                              :graph {:edges :require}
                              :questions {:db {:type :noul :ask "Direct DB I/O?" :fail [:>= 0.80]}}}]}
                res (api/check! {:root repo
                                 :config cfg
                                 :commit c-db
                                 :provider :mock
                                 :mock-responses (fn [{:keys [target]}]
                                                   (swap! evaluated-paths conj (:path target))
                                                   (if (= "src/app/infra/db.clj" (:path target))
                                                     {:db {:noul 0.97}}
                                                     {:db {:noul 0.02}}))})]
            (is (= :fail (:verdict res)))
            ;; Unrelated domain/catalog.clj was NOT even evaluated!
            (is (not (contains? @evaluated-paths "src/app/domain/catalog.clj")))
            (let [findings (get-in res [:policy-result :findings])]
              (is (= 1 (count findings)))
              (is (= "src/app/domain/orders.clj" (get-in (first findings) [:target :path])))
              (is (= ["app.domain.orders" "app.service.billing" "app.infra.db"]
                     (:trace (first findings))))))))

      ;; Commit 3: edit ONLY domain/ledger/core.clj to import billing/internal.clj
      (write-file! repo "src/app/domain/ledger/core.clj"
                   "(ns app.domain.ledger.core\n  (:require [app.domain.billing.internal :as b]))\n(defn post [] (b/secret))\n")
      (let [c-encap (commit-all! repo "Leak billing internal into ledger")]
        (testing "Deterministic :module-encapsulation in --commit mode resolves target module from full snapshot"
          (let [cfg {:rules [{:id :encap
                              :files ["src/**/*.clj"]
                              :check {:type :module-encapsulation
                                      :module-pattern "src/**/domain/*"}}]}
                res (api/check! {:root repo
                                 :config cfg
                                 :commit c-encap})]
            (is (= :fail (:verdict res)))
            (is (= 1 (count (get-in res [:policy-result :findings]))))
            (is (= "src/app/domain/ledger/core.clj"
                   (get-in res [:policy-result :findings 0 :target :path])))
            (is (= "billing"
                   (get-in res [:policy-result :findings 0 :evidence :module])))))))))
