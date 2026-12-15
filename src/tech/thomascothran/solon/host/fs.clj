(ns tech.thomascothran.solon.host.fs
  "Babashka filesystem adapter: discovers repo files respecting .gitignore and
   solon.edn :ignore patterns, reads UTF-8 file contents, and resolves external
   context specs safely within the project root."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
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

(defn read-safe-file
  "Read a UTF-8 file at repo-relative path REL-PATH under ROOT-PATH.
   Fails closed with {:type :solon/context-error} if the path is invalid, missing,
   not a regular file, or escapes ROOT-PATH (including via symlinks)."
  [root-path rel-path]
  (let [root-canon (fs/canonicalize root-path)
        norm (config/normalize-rel-path rel-path)
        segs (str/split norm #"/")]
    (when (or (str/blank? norm)
              (str/starts-with? (str/replace (str rel-path) "\\" "/") "/")
              (re-find #"^[A-Za-z]:" (str rel-path))
              (some #{".."} segs))
      (throw (ex-info (str "Context file path escapes project root: " (pr-str rel-path))
                      {:type :solon/context-error
                       :path rel-path
                       :root (str root-canon)})))
    (let [candidate (fs/path root-canon norm)]
      (when-not (fs/regular-file? candidate)
        (throw (ex-info (str "Context file not found: " norm)
                        {:type :solon/context-error
                         :path norm
                         :root (str root-canon)})))
      (let [canon (fs/canonicalize candidate)]
        (when-not (fs/starts-with? canon root-canon)
          (throw (ex-info (str "Context file resolves outside project root: " norm)
                          {:type :solon/context-error
                           :path norm
                           :root (str root-canon)})))
        (slurp (str canon))))))

(defn resolve-contexts
  "Resolve CONTEXT-SPECS against the filesystem under :root.
   Returns a map of {spec -> resolved-value} where:
   - {:text s}         -> s
   - {:file p}         -> file content string
   - {:files {k p}}    -> sorted map of {k content}
   - {:files [globs]}  -> sorted map of {relative-path content}
   Fails closed with {:type :solon/context-error} if any file is missing, escapes
   :root, or if a glob matches zero files."
  [{:keys [root ignore context-specs discovered-files]}]
  (if (empty? context-specs)
    {}
    (let [root-path (fs/canonicalize root)
          files-delay (delay (or discovered-files
                                 (discover-files {:root root-path :ignore ignore})))]
      (into {}
            (map (fn [spec]
                   [spec
                    (cond
                      (contains? spec :text)
                      (:text spec)

                      (contains? spec :file)
                      (read-safe-file root-path (:file spec))

                      (map? (:files spec))
                      (into (sorted-map-by (fn [a b] (compare (pr-str a) (pr-str b))))
                            (map (fn [[k p]]
                                   [k (read-safe-file root-path p)]))
                            (:files spec))

                      (sequential? (:files spec))
                      (let [matched (selector/select-files (:files spec) @files-delay)]
                        (when (empty? matched)
                          (throw (ex-info (str "Context file patterns matched no files: "
                                               (pr-str (:files spec)))
                                          {:type :solon/context-error
                                           :patterns (:files spec)
                                           :root (str root-path)})))
                        (into (sorted-map)
                              (map (fn [rel]
                                     [rel (read-safe-file root-path rel)]))
                              matched))

                      :else
                      (throw (ex-info (str "Unsupported context spec: " (pr-str spec))
                                      {:type :solon/context-error
                                       :spec spec})))]))
            context-specs))))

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

(defn extract-facts
  "Discover non-ignored files under :root, read target file contents, and resolve
   any declared :context-specs. Returns {:files [...] :contexts {...}}."
  [{:keys [root ignore context-specs]}]
  (let [root-path (fs/canonicalize root)
        paths (discover-files {:root root-path :ignore ignore})
        contexts (resolve-contexts {:root root-path
                                    :ignore ignore
                                    :context-specs context-specs
                                    :discovered-files paths})
        files (mapv (fn [rel]
                      {:path rel
                       :content (slurp (str (fs/path root-path rel)))})
                    paths)]
    {:files files
     :contexts contexts}))
