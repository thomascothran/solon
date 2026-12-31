(ns tech.thomascothran.solon.host.fs
  "Babashka filesystem adapter: discovers repo files respecting .gitignore and
   config :ignore patterns, reads UTF-8 file contents, and resolves external
   context specs safely within the project root."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]))

(defn read-gitignore
  "Read <root>/.gitignore if present and parse into ordered pattern strings."
  [root]
  (let [gi (fs/path root ".gitignore")]
    (if (fs/regular-file? gi)
      (selector/parse-gitignore-lines (slurp (str gi)))
      [])))

(defn- compile-ignores
  "Compile the patterns that hide files from Solon: .git, <root>/.gitignore,
   then config IGNORE patterns."
  [root-path ignore]
  (selector/compile-patterns (-> [".git/**"]
                                 (into (read-gitignore root-path))
                                 (into ignore))
                             {:directory-prefix? true}))

(defn discover-files
  "Walk root directory, skipping files/directories matched by .gitignore and ignore-patterns.
   Returns sorted vector of normalized relative POSIX path strings."
  [{:keys [root ignore]}]
  (let [root-path (fs/canonicalize root)
        compiled-ignores (compile-ignores root-path ignore)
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
   Fails closed if the path is invalid, missing, not a regular file, or escapes
   ROOT-PATH (including via symlinks). The error's :type is ERROR-TYPE (default
   :solon/context-error), and its message calls the file LABEL."
  ([root-path rel-path]
   (read-safe-file root-path rel-path {:error-type :solon/context-error
                                       :label "Context file"}))
  ([root-path rel-path {:keys [error-type label]}]
   (let [root-canon (fs/canonicalize root-path)
         norm (config/normalize-rel-path rel-path)
         segs (str/split norm #"/")]
     (when (or (str/blank? norm)
               (str/starts-with? (str/replace (str rel-path) "\\" "/") "/")
               (re-find #"^[A-Za-z]:" (str rel-path))
               (some #{".."} segs))
       (throw (ex-info (str label " path escapes project root: " (pr-str rel-path))
                       {:type error-type
                        :path rel-path
                        :root (str root-canon)})))
     (let [candidate (fs/path root-canon norm)]
       (when-not (fs/regular-file? candidate)
         (throw (ex-info (str label " not found: " norm)
                         {:type error-type
                          :path norm
                          :root (str root-canon)})))
       (let [canon (fs/canonicalize candidate)]
         (when-not (fs/starts-with? canon root-canon)
           (throw (ex-info (str label " resolves outside project root: " norm)
                           {:type error-type
                            :path norm
                            :root (str root-canon)})))
         (slurp (str canon)))))))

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

(defn- invalid-file!
  [message root-path file]
  (throw (ex-info (str message ": " (pr-str file))
                  {:type :solon/invalid-config
                   :file file
                   :root (str root-path)})))

(defn- file->root-rel
  "Resolve FILE (absolute, or relative to ROOT-PATH) to its path under ROOT-PATH.
   Throws when it is not an existing regular file inside ROOT-PATH. Symlinked
   directories are resolved; a symlinked file keeps its own name, as it does in
   discover-files."
  [root-path file]
  (let [path (fs/path root-path file)]
    (cond
      (fs/directory? path)
      (invalid-file! "--files takes files, not directories" root-path file)

      (not (fs/regular-file? path))
      (invalid-file! "File not found" root-path file))
    (let [resolved (fs/path (fs/canonicalize (fs/parent path)) (fs/file-name path))]
      (when-not (fs/starts-with? resolved root-path)
        (invalid-file! "File is outside project root" root-path file))
      (selector/normalize-path (str (fs/relativize root-path resolved))))))

(defn- ignored-path?
  "True when REL or any directory above it is ignored, matching discover-files,
   which never descends into an ignored directory."
  [compiled-ignores rel]
  (->> (str/split rel #"/")
       (reductions #(str %1 "/" %2))
       (some #(selector/matches-compiled? compiled-ignores %))
       boolean))

(defn select-named-files
  "Resolve FILES to a sorted vector of distinct paths relative to :root, leaving
   out ignored files. Throws {:type :solon/invalid-config} when FILES is not a
   non-empty collection of path strings, or when a path is missing, is a
   directory, or is outside :root."
  [{:keys [root ignore files]}]
  (when-not (and (coll? files)
                 (seq files)
                 (every? #(and (string? %) (not (str/blank? %))) files))
    (throw (ex-info "--files (:files) needs one or more file paths"
                    {:type :solon/invalid-config
                     :files files})))
  (let [root-path (fs/canonicalize root)
        compiled-ignores (compile-ignores root-path ignore)
        selected (->> files
                      (map (fn [file] [(file->root-rel root-path file) file]))
                      (remove (fn [[rel _]] (ignored-path? compiled-ignores rel)))
                      (into (sorted-map)))]
    (doseq [[rel file] selected]
      (when-not (fs/starts-with? (fs/canonicalize (fs/path root-path rel)) root-path)
        (invalid-file! "File resolves outside project root" root-path file)))
    (vec (keys selected))))

(defn extract-named-file-facts
  "Like extract-facts, but :files holds only the files named in :files.

   The rest of the project is touched only when the named code files need it:
   - :load-graph-context? reads every source file into :all-files
   - :analyze-code? lists paths (:snapshot-paths) and reads configs such as
     tsconfig.json (:snapshot-configs) for languages that resolve imports by path"
  [{:keys [root ignore files context-specs load-graph-context? analyze-code?]}]
  (let [root-path (fs/canonicalize root)
        selected (select-named-files {:root root-path :ignore ignore :files files})
        read-file (fn [rel]
                    {:path rel
                     :content (slurp (str (fs/path root-path rel)))})
        code-paths (filter lang/supported-code-file? selected)
        graph? (and load-graph-context? (seq code-paths))
        discovered (when (or graph?
                             (and analyze-code?
                                  (lang/needs-snapshot-paths-for-paths? code-paths)))
                     (discover-files {:root root-path :ignore ignore}))
        all-paths (when graph?
                    (->> discovered
                         (filter lang/supported-code-file?)
                         (concat selected)
                         distinct
                         sort))
        configs (when discovered
                  (into {}
                        (comp (filter (set discovered))
                              (map (juxt identity (comp :content read-file))))
                        (lang/snapshot-config-files-for-paths (or all-paths code-paths))))]
    (cond-> {:files (mapv read-file selected)
             :contexts (resolve-contexts {:root root-path
                                          :ignore ignore
                                          :context-specs context-specs
                                          :discovered-files discovered})}
      graph?            (assoc :all-files (mapv read-file all-paths))
      (seq discovered)  (assoc :snapshot-paths discovered)
      (seq configs)     (assoc :snapshot-configs configs))))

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
