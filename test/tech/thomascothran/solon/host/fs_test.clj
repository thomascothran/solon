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
