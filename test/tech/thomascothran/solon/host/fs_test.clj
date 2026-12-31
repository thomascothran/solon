(ns tech.thomascothran.solon.host.fs-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.solon.host.fs :as host-fs]))

(deftest discover-files-respects-gitignore-and-config-ignore-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-fs-test-"})]
    (try
      (spit (str (fs/path tmp ".gitignore")) "target/
*.log
!keep.log
")
      (fs/create-dirs (fs/path tmp "src/app"))
      (fs/create-dirs (fs/path tmp "target/classes"))
      (fs/create-dirs (fs/path tmp "generated"))
      (spit (str (fs/path tmp "src/app/core.clj")) "(ns app.core)")
      (spit (str (fs/path tmp "target/classes/Foo.class")) "bin")
      (spit (str (fs/path tmp "debug.log")) "ignored")
      (spit (str (fs/path tmp "keep.log")) "kept")
      (spit (str (fs/path tmp "generated/out.clj")) "ignored by solon.edn")
      (let [facts (host-fs/extract-file-facts {:root (str tmp)
                                               :ignore ["generated/**"]})
            paths (mapv :path facts)]
        (is (= [".gitignore" "keep.log" "src/app/core.clj"] paths))
        (is (= "(ns app.core)" (:content (last facts)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest resolve-contexts-and-fail-closed-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-fs-ctx-"})
        outside (fs/create-temp-dir {:prefix "solon-fs-outside-"})]
    (try
      (fs/create-dirs (fs/path tmp "docs/domains"))
      (fs/create-dirs (fs/path tmp "src"))
      (spit (str (fs/path tmp "docs/domains.md")) "# Domains Overview")
      (spit (str (fs/path tmp "docs/domains/billing.md")) "# Billing Domain")
      (spit (str (fs/path tmp "docs/domains/stocking.md")) "# Stocking Domain")
      (spit (str (fs/path tmp "docs/domains/wip-draft.md")) "# WIP")
      (spit (str (fs/path tmp "src/app.clj")) "(ns app)")
      (spit (str (fs/path outside "secret.md")) "top secret")
      (fs/create-sym-link (fs/path tmp "docs/escape.md") (fs/path outside "secret.md"))

      (testing "resolves single file, keyed map, relative-path globs, and inline text"
        (let [s-file {:file "docs/domains.md"}
              s-map  {:files {:billing "docs/domains/billing.md"
                              :stocking "docs/domains/stocking.md"}}
              s-glob {:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}
              s-text {:text "Inline note"}
              res (host-fs/extract-facts {:root (str tmp)
                                          :ignore ["docs/escape.md"]
                                          :context-specs [s-file s-map s-glob s-text]})]
          (is (= "# Domains Overview" (get-in res [:contexts s-file])))
          (is (= {:billing "# Billing Domain"
                  :stocking "# Stocking Domain"}
                 (get-in res [:contexts s-map])))
          (is (= {"docs/domains/billing.md" "# Billing Domain"
                  "docs/domains/stocking.md" "# Stocking Domain"}
                 (get-in res [:contexts s-glob])))
          (is (= "Inline note" (get-in res [:contexts s-text])))))

      (testing "fails closed on missing file, empty glob, path traversal, and symlink escape"
        (doseq [bad-spec [{:file "docs/missing.md"}
                          {:files ["docs/nonexistent/*.md"]}
                          {:file "../secret.md"}
                          {:file "docs/escape.md"}]]
          (let [ex (try
                     (host-fs/resolve-contexts {:root (str tmp)
                                                :ignore []
                                                :context-specs [bad-spec]})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) (str "Expected context error for " (pr-str bad-spec)))
            (is (= :solon/context-error (:type (ex-data ex)))))))
      (finally
        (fs/delete-tree tmp)
        (fs/delete-tree outside)))))

(defn- write-files!
  [root files]
  (doseq [[rel content] files]
    (fs/create-dirs (fs/parent (fs/path root rel)))
    (spit (str (fs/path root rel)) content)))

(deftest select-named-files-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-fs-named-"})
        outside (fs/create-temp-dir {:prefix "solon-fs-outside-"})
        select (fn [& files]
                 (host-fs/select-named-files {:root (str tmp)
                                              :ignore ["generated/**"]
                                              :files files}))]
    (try
      (write-files! tmp {".gitignore" "target/\n!target/keep.clj\n"
                         "src/a.clj" "(ns a)"
                         "src/b.clj" "(ns b)"
                         "target/keep.clj" "(ns keep)"
                         "generated/out.clj" "(ns out)"})
      (write-files! outside {"secret.clj" "(ns secret)"})
      (fs/create-sym-link (fs/path tmp "src/escape.clj") (fs/path outside "secret.clj"))
      (fs/create-sym-link (fs/path tmp "linked") (fs/path tmp "src"))

      (testing "relative, absolute, dotted and symlinked-directory paths name the same file"
        (is (= ["src/a.clj" "src/b.clj"]
               (select "src/b.clj" "./src/a.clj" "src/../src/a.clj" "linked/a.clj"
                       (str (fs/path tmp "src/a.clj"))))))

      (testing "ignored files are left out, exactly as in a full run"
        (is (= [] (select "generated/out.clj" "target/keep.clj")))
        (is (not-any? #{"target/keep.clj"}
                      (host-fs/discover-files {:root (str tmp) :ignore []}))))

      (testing "bad paths are config errors"
        (doseq [[bad message] {"src/missing.clj" #"not found"
                               "src" #"not directories"
                               (str (fs/path outside "secret.clj")) #"outside project root"
                               (str "../" (fs/file-name outside) "/secret.clj") #"outside project root"
                               "src/escape.clj" #"outside project root"}]
          (let [ex (try (select "src/a.clj" bad) nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (= :solon/invalid-config (:type (ex-data ex))) bad)
            (is (re-find message (str (ex-message ex))) bad)))
        (doseq [bad [[] "src/a.clj" [""] [nil]]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one or more file paths"
                                (host-fs/select-named-files {:root (str tmp) :files bad}))
              (pr-str bad))))
      (finally
        (fs/delete-tree tmp)
        (fs/delete-tree outside)))))

(deftest extract-named-file-facts-loads-only-what-is-needed-test
  (let [tmp (fs/create-temp-dir {:prefix "solon-fs-named-facts-"})
        extract (fn [opts]
                  (host-fs/extract-named-file-facts (merge {:root (str tmp)} opts)))]
    (try
      (write-files! tmp {"src/a.clj" "(ns a)"
                         "src/b.clj" "(ns b)"
                         "web/app.ts" "export {}"
                         "tsconfig.json" "{}"
                         "README.md" "# Hi"})
      (testing "the project is not walked when only the named files matter"
        (with-redefs [host-fs/discover-files (fn [_] (throw (ex-info "walked the project" {})))]
          (is (= {:files [{:path "src/a.clj" :content "(ns a)"}] :contexts {}}
                 (extract {:files ["src/a.clj"]})
                 (extract {:files ["src/a.clj"] :analyze-code? true})))
          (is (= {:files [{:path "README.md" :content "# Hi"}] :contexts {}}
                 (extract {:files ["README.md"]
                           :analyze-code? true
                           :load-graph-context? true})))))

      (testing "TypeScript gets project paths and tsconfig.json, but no other sources"
        (let [facts (extract {:files ["web/app.ts"] :analyze-code? true})]
          (is (= ["README.md" "src/a.clj" "src/b.clj" "tsconfig.json" "web/app.ts"]
                 (:snapshot-paths facts)))
          (is (= {"tsconfig.json" "{}"} (:snapshot-configs facts)))
          (is (not (contains? facts :all-files)))))

      (testing "graph analysis loads the surrounding source files"
        (let [facts (extract {:files ["src/a.clj"]
                              :analyze-code? true
                              :load-graph-context? true})]
          (is (= ["src/a.clj"] (map :path (:files facts))))
          (is (= ["src/a.clj" "src/b.clj" "web/app.ts"] (map :path (:all-files facts))))))
      (finally
        (fs/delete-tree tmp)))))
