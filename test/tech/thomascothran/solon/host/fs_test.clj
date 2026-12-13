(ns tech.thomascothran.solon.host.fs-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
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
