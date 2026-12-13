(ns tech.thomascothran.solon.host.fs
  "Babashka filesystem adapter: discovers repo files respecting .gitignore and
   solon.edn :ignore patterns, and reads UTF-8 file contents."
  (:require [babashka.fs :as fs]
            [tech.thomascothran.solon.core.selector :as selector]))

(defn read-gitignore
  "Read <root>/.gitignore if present and parse into ordered pattern strings."
  [root]
  (let [gi (fs/path root ".gitignore")]
    (if (fs/regular-file? gi)
      (selector/parse-gitignore-lines (slurp (str gi)))
      [])))

(defn discover-files
  "Walk root directory, skipping files/directories matched by .gitignore and ignore-patterns.
   Returns sorted vector of normalized relative POSIX path strings."
  [{:keys [root ignore]}]
  (let [root-path (fs/canonicalize root)
        gitignore-patterns (read-gitignore root-path)
        all-ignores (-> [".git/**"]
                        (into gitignore-patterns)
                        (into ignore))
        compiled-ignores (selector/compile-patterns all-ignores {:directory-prefix? true})
        results (volatile! [])]
    (fs/walk-file-tree
      root-path
      {:pre-visit-dir
       (fn [dir _attrs]
         (if (= (fs/canonicalize dir) root-path)
           :continue
           (let [rel (selector/normalize-path (str (fs/relativize root-path dir)))]
             (if (selector/matches-compiled? compiled-ignores rel)
               :skip-subtree
               :continue))))
       :visit-file
       (fn [file _attrs]
         (let [rel (selector/normalize-path (str (fs/relativize root-path file)))]
           (when-not (selector/matches-compiled? compiled-ignores rel)
             (vswap! results conj rel)))
         :continue)})
    (vec (sort @results))))

(defn extract-file-facts
  "Discover non-ignored files under :root and read their contents into
   [{:path rel-path :content string} ...]."
  [{:keys [root ignore]}]
  (let [root-path (fs/canonicalize root)
        paths (discover-files {:root root-path :ignore ignore})]
    (mapv (fn [rel]
            {:path rel
             :content (slurp (str (fs/path root-path rel)))})
          paths)))
