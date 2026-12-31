(ns tech.thomascothran.solon.host.git
  "Git host adapter for Solon: resolves affected non-deleted files for a commit,
   diff range, base branch, working tree, or staged index, filters them by --root,
   .gitignore, and config :ignore, and reads file contents from the appropriate
   Git object, Git index, or working tree.

   Fails closed with {:type :solon/git-error} on invalid repositories, refs, or
   ranges so Solon never silently falls back to a full scan or an empty pass."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector]
            [tech.thomascothran.solon.host.fs :as host-fs])
  (:import [java.io ByteArrayOutputStream File IOException InputStream]
           [java.nio.charset StandardCharsets]))

(defn- read-all-bytes
  [^InputStream is]
  (let [baos (ByteArrayOutputStream.)
        buf (byte-array 8192)]
    (loop []
      (let [n (.read is buf)]
        (when (pos? n)
          (.write baos buf 0 n)
          (recur))))
    (.toByteArray baos)))

(defn- bytes->utf8
  [^bytes bs]
  (String. bs StandardCharsets/UTF_8))

(defn run-git
  "Execute git with ARGS in DIR and return {:exit :out :err :args}.
   Throws {:type :solon/git-error} if the git binary cannot be launched."
  [dir args]
  (let [cmd (into ["git"] args)]
    (try
      (let [pb (doto (ProcessBuilder. ^java.util.List cmd)
                 (.directory (File. (str dir))))
            proc (.start pb)
            err-atom (atom nil)
            err-thread (doto (Thread.
                              (fn []
                                (try
                                  (with-open [es (.getErrorStream proc)]
                                    (reset! err-atom (read-all-bytes es)))
                                  (catch Throwable _))))
                         (.setDaemon true))]
        (.start err-thread)
        (let [out-bytes (with-open [os (.getInputStream proc)]
                          (read-all-bytes os))
              _ (.join err-thread)
              exit (.waitFor proc)
              err-bytes (or @err-atom (byte-array 0))]
          {:exit exit
           :out (bytes->utf8 out-bytes)
           :err (bytes->utf8 err-bytes)
           :args args}))
      (catch IOException e
        (throw (ex-info (str "Failed to execute git: " (.getMessage e))
                        {:type :solon/git-error
                         :dir (str dir)
                         :args args}
                        e))))))

(defn- run-git!
  "Execute git with ARGS in DIR; throw {:type :solon/git-error} on non-zero exit."
  [dir args error-prefix]
  (let [{:keys [exit out err]} (run-git dir args)]
    (if (zero? exit)
      out
      (let [detail (str/trim (if (str/blank? err) out err))]
        (throw (ex-info (str error-prefix
                             (when-not (str/blank? detail)
                               (str ": " detail)))
                        {:type :solon/git-error
                         :dir (str dir)
                         :args args
                         :exit exit
                         :stderr err}))))))

(defn- valid-ref-token?
  [s]
  (and (string? s)
       (not (str/blank? s))
       (not (str/starts-with? (str/trim s) "-"))))

(defn- validate-ref-token!
  [flag-name value]
  (let [trimmed (when (string? value) (str/trim value))]
    (when-not (valid-ref-token? trimmed)
      (throw (ex-info (str "Invalid git reference for " flag-name ": " (pr-str value))
                      {:type :solon/invalid-config
                       :option flag-name
                       :value value})))
    trimmed))

(defn- parse-diff-spec
  [spec]
  (let [trimmed (validate-ref-token! "--diff" spec)]
    (cond
      (str/includes? trimmed "...")
      (let [[raw-left raw-right] (str/split trimmed #"\.\.\." 2)
            left (if (str/blank? raw-left) "HEAD" (str/trim raw-left))
            right (if (str/blank? raw-right) "HEAD" (str/trim raw-right))]
        (when (and (str/blank? raw-left) (str/blank? raw-right))
          (throw (ex-info (str "Invalid git diff range: " (pr-str spec))
                          {:type :solon/invalid-config
                           :option :diff
                           :value spec})))
        (validate-ref-token! "--diff" left)
        (validate-ref-token! "--diff" right)
        {:mode :diff-range
         :range trimmed
         :dots :three
         :from left
         :to right
         :source :git-object})

      (str/includes? trimmed "..")
      (let [[raw-left raw-right] (str/split trimmed #"\.\." 2)
            left (if (str/blank? raw-left) "HEAD" (str/trim raw-left))
            right (if (str/blank? raw-right) "HEAD" (str/trim raw-right))]
        (when (and (str/blank? raw-left) (str/blank? raw-right))
          (throw (ex-info (str "Invalid git diff range: " (pr-str spec))
                          {:type :solon/invalid-config
                           :option :diff
                           :value spec})))
        (validate-ref-token! "--diff" left)
        (validate-ref-token! "--diff" right)
        {:mode :diff-range
         :range trimmed
         :dots :two
         :from left
         :to right
         :source :git-object})

      :else
      {:mode :diff-working
       :ref trimmed
       :source :working-tree})))

(defn scope-opts?
  "Return true if any git scope option is present in OPTS."
  [{:keys [commit diff base working? staged?]}]
  (boolean (or (some? commit)
               (some? diff)
               (some? base)
               working?
               staged?)))

(defn parse-scope-opts
  "Validate and normalize git scope options {:commit :diff :base :working? :staged?}.
   Returns nil when no git scope is requested, or a normalized scope spec map.
   Only :base composes with :working?; all other combinations, including any git
   scope option with :files, throw {:type :solon/invalid-config}."
  [{:keys [commit diff base working? staged? files]}]
  (let [working? (boolean working?)
        staged? (boolean staged?)
        active (cond-> []
                 (some? commit) (conj "--commit")
                 (some? diff)   (conj "--diff")
                 (some? base)   (conj "--base")
                 working?       (conj "--working")
                 staged?        (conj "--staged")
                 (some? files)  (conj "--files"))]
    (cond
      (contains? #{[] ["--files"]} active)
      nil

      (and (some? base) working? (= 2 (count active)))
      {:mode :base-working
       :base (validate-ref-token! "--base" base)
       :source :working-tree}

      (> (count active) 1)
      (throw (ex-info (str "Incompatible scope options: "
                           (str/join ", " active)
                           " (only --base <ref> may be combined with --working)")
                      {:type :solon/invalid-config
                       :git-options active}))

      (some? commit)
      {:mode :commit
       :ref (validate-ref-token! "--commit" commit)
       :source :git-object}

      (some? diff)
      (parse-diff-spec diff)

      (some? base)
      {:mode :base
       :base (validate-ref-token! "--base" base)
       :source :git-object}

      working?
      {:mode :working
       :source :working-tree}

      staged?
      {:mode :staged
       :source :index})))

(defn- parse-nul-paths
  [raw-out]
  (if (empty? raw-out)
    []
    (->> (str/split raw-out #"\u0000")
         (remove empty?)
         (map selector/normalize-path)
         distinct
         vec)))

(defn- resolve-repo-root
  [root-path]
  (let [raw (run-git! root-path
                      ["rev-parse" "--show-toplevel"]
                      (str "Not a Git repository: " root-path))]
    (fs/canonicalize (str/trim raw))))

(defn- compute-root-prefix
  [repo-root root-path]
  (if (= repo-root root-path)
    ""
    (let [rel (selector/normalize-path (str (fs/relativize repo-root root-path)))]
      (when (or (str/blank? rel) (str/starts-with? rel ".."))
        (throw (ex-info (str "Target root is outside Git repository: " root-path)
                        {:type :solon/git-error
                         :root (str root-path)
                         :repo-root (str repo-root)})))
      rel)))

(defn repo-path-prefix
  "Path from the repository root to ROOT, ending in /, or an empty string when ROOT is the
   repository root or is not in a Git repository."
  [root]
  (try
    (let [{:keys [exit out]} (run-git root ["rev-parse" "--show-prefix"])]
      (if (zero? exit) (str/trim-newline out) ""))
    (catch clojure.lang.ExceptionInfo _ "")))

(defn- rev-parse-commit!
  [repo-root ref]
  (str/trim
   (run-git! repo-root
             ["rev-parse" "--verify" "--quiet" (str ref "^{commit}")]
             (str "Invalid Git commit reference '" ref "'"))))

(defn- try-rev-parse-commit
  [repo-root ref]
  (let [{:keys [exit out]} (run-git repo-root ["rev-parse" "--verify" "--quiet" (str ref "^{commit}")])]
    (when (zero? exit)
      (str/trim out))))

(defn- resolve-merge-base!
  [repo-root left-sha right-sha label]
  (str/trim
   (run-git! repo-root
             ["merge-base" left-sha right-sha]
             (str "Could not compute Git merge-base for " label))))

(defn- list-untracked-files
  [repo-root]
  (parse-nul-paths
   (run-git! repo-root
             ["-c" "core.quotepath=false"
              "ls-files" "--others" "--exclude-standard" "-z"]
             "Failed to list untracked Git files")))

(defn- read-git-blob
  "Read UTF-8 contents of a blob from <rev>:<repo-rel> (or :<repo-rel> for index).
   Returns nil when optional? is true and the path does not exist in that rev/index."
  [repo-root obj-spec {:keys [optional?] :or {optional? false}}]
  (if optional?
    (let [{:keys [exit out]} (run-git repo-root ["cat-file" "blob" obj-spec])]
      (when (zero? exit)
        out))
    (run-git! repo-root
              ["cat-file" "blob" obj-spec]
              (str "Failed to read Git object '" obj-spec "'"))))

(defn- read-gitignore-from-source
  [repo-root repo-rel source target-sha]
  (let [raw (case source
              :working-tree
              (let [p (fs/path repo-root repo-rel)]
                (when (fs/regular-file? p)
                  (slurp (str p))))

              :git-object
              (read-git-blob repo-root (str target-sha ":" repo-rel) {:optional? true})

              :index
              (read-git-blob repo-root (str ":" repo-rel) {:optional? true}))]
    (selector/parse-gitignore-lines raw)))

(defn- repo-rel->root-rel
  [root-prefix repo-rel]
  (if (empty? root-prefix)
    repo-rel
    (let [prefix-slash (str root-prefix "/")]
      (when (str/starts-with? repo-rel prefix-slash)
        (subs repo-rel (count prefix-slash))))))

(defn- resolve-affected-paths
  "Return {:repo-paths [...] :target-sha <sha-or-nil> :git-scope <enriched-scope-map>}."
  [repo-root scope]
  (case (:mode scope)
    :commit
    (let [sha (rev-parse-commit! repo-root (:ref scope))
          out (run-git! repo-root
                        ["-c" "diff.relative=false"
                         "-c" "core.quotepath=false"
                         "diff-tree" "--no-commit-id" "--name-only"
                         "-r" "-m" "--first-parent" "--root" "-z"
                         "--diff-filter=ACMR" sha]
                        (str "Failed to inspect Git commit '" (:ref scope) "'"))]
      {:repo-paths (parse-nul-paths out)
       :target-sha sha
       :git-scope (assoc scope :resolved-ref sha)})

    :diff-range
    (let [from-sha (rev-parse-commit! repo-root (:from scope))
          to-sha (rev-parse-commit! repo-root (:to scope))
          merge-base-sha (when (= :three (:dots scope))
                           (resolve-merge-base! repo-root from-sha to-sha (:range scope)))
          diff-base (or merge-base-sha from-sha)
          out (run-git! repo-root
                        ["-c" "diff.relative=false"
                         "-c" "core.quotepath=false"
                         "diff" "--name-only" "-z"
                         "--ignore-submodules=all"
                         "--diff-filter=ACMR"
                         diff-base to-sha]
                        (str "Failed to compute Git diff for '" (:range scope) "'"))]
      {:repo-paths (parse-nul-paths out)
       :target-sha to-sha
       :git-scope (cond-> (assoc scope
                                 :resolved-from from-sha
                                 :resolved-to to-sha)
                    merge-base-sha (assoc :merge-base merge-base-sha))})

    :diff-working
    (let [ref-sha (rev-parse-commit! repo-root (:ref scope))
          diff-out (run-git! repo-root
                             ["-c" "diff.relative=false"
                              "-c" "core.quotepath=false"
                              "diff" "--name-only" "-z"
                              "--ignore-submodules=all"
                              "--diff-filter=ACMR"
                              ref-sha]
                             (str "Failed to compute Git diff against '" (:ref scope) "'"))
          tracked (parse-nul-paths diff-out)
          untracked (list-untracked-files repo-root)]
      {:repo-paths (vec (distinct (concat tracked untracked)))
       :untracked-paths (set untracked)
       :target-sha nil
       :git-scope (assoc scope :resolved-ref ref-sha)})

    :base
    (let [base-sha (rev-parse-commit! repo-root (:base scope))
          head-sha (rev-parse-commit! repo-root "HEAD")
          mb-sha (resolve-merge-base! repo-root base-sha head-sha (str (:base scope) "...HEAD"))
          out (run-git! repo-root
                        ["-c" "diff.relative=false"
                         "-c" "core.quotepath=false"
                         "diff" "--name-only" "-z"
                         "--ignore-submodules=all"
                         "--diff-filter=ACMR"
                         mb-sha head-sha]
                        (str "Failed to compute Git PR diff against base '" (:base scope) "'"))]
      {:repo-paths (parse-nul-paths out)
       :target-sha head-sha
       :git-scope (assoc scope
                         :resolved-base base-sha
                         :resolved-head head-sha
                         :merge-base mb-sha)})

    :base-working
    (let [base-sha (rev-parse-commit! repo-root (:base scope))
          head-sha (rev-parse-commit! repo-root "HEAD")
          mb-sha (resolve-merge-base! repo-root base-sha head-sha (str (:base scope) "...HEAD"))
          diff-out (run-git! repo-root
                             ["-c" "diff.relative=false"
                              "-c" "core.quotepath=false"
                              "diff" "--name-only" "-z"
                              "--ignore-submodules=all"
                              "--diff-filter=ACMR"
                              mb-sha]
                             (str "Failed to compute Git working diff against base '" (:base scope) "'"))
          tracked (parse-nul-paths diff-out)
          untracked (list-untracked-files repo-root)]
      {:repo-paths (vec (distinct (concat tracked untracked)))
       :untracked-paths (set untracked)
       :target-sha nil
       :git-scope (assoc scope
                         :resolved-base base-sha
                         :resolved-head head-sha
                         :merge-base mb-sha)})

    :working
    (let [head-sha (try-rev-parse-commit repo-root "HEAD")
          diff-args (if head-sha
                      ["-c" "diff.relative=false"
                       "-c" "core.quotepath=false"
                       "diff" "--name-only" "-z"
                       "--ignore-submodules=all"
                       "--diff-filter=ACMR"
                       head-sha]
                      ["-c" "diff.relative=false"
                       "-c" "core.quotepath=false"
                       "diff" "--cached" "--name-only" "-z"
                       "--ignore-submodules=all"
                       "--diff-filter=ACMR"])
          diff-out (run-git! repo-root diff-args "Failed to compute Git working-tree diff")
          tracked (parse-nul-paths diff-out)
          untracked (list-untracked-files repo-root)]
      {:repo-paths (vec (distinct (concat tracked untracked)))
       :untracked-paths (set untracked)
       :target-sha nil
       :git-scope (cond-> scope
                    head-sha (assoc :resolved-head head-sha))})

    :staged
    (let [out (run-git! repo-root
                        ["-c" "diff.relative=false"
                         "-c" "core.quotepath=false"
                         "diff" "--cached" "--name-only" "-z"
                         "--ignore-submodules=all"
                         "--diff-filter=ACMR"]
                        "Failed to inspect Git staged index")]
      {:repo-paths (parse-nul-paths out)
       :target-sha nil
       :git-scope scope})))

(defn- root-rel->repo-rel
  [root-prefix root-rel]
  (let [norm (config/normalize-rel-path root-rel)]
    (if (empty? root-prefix)
      norm
      (str root-prefix "/" norm))))

(defn- read-context-file-from-source
  [{:keys [root-path repo-root root-prefix source target-sha]} rel-path]
  (let [norm (config/normalize-rel-path rel-path)]
    (case source
      :working-tree
      (host-fs/read-safe-file root-path norm)

      :git-object
      (let [repo-rel (root-rel->repo-rel root-prefix norm)
            content (read-git-blob repo-root (str target-sha ":" repo-rel) {:optional? true})]
        (when (nil? content)
          (throw (ex-info (str "Context file not found at Git commit " target-sha ": " norm)
                          {:type :solon/context-error
                           :path norm
                           :source :git-object
                           :ref target-sha})))
        content)

      :index
      (let [repo-rel (root-rel->repo-rel root-prefix norm)
            content (read-git-blob repo-root (str ":" repo-rel) {:optional? true})]
        (when (nil? content)
          (throw (ex-info (str "Context file not found in Git index: " norm)
                          {:type :solon/context-error
                           :path norm
                           :source :index})))
        content))))

(defn- list-source-files
  [{:keys [root-path repo-root root-prefix ignore source target-sha repo-gitignore root-ignores]}]
  (case source
    :working-tree
    (host-fs/discover-files {:root root-path :ignore ignore})

    :git-object
    (let [out (run-git! repo-root
                        ["-c" "core.quotepath=false"
                         "ls-tree" "-r" "--name-only" "-z" target-sha]
                        (str "Failed to list files at Git commit " target-sha))]
      (->> (parse-nul-paths out)
           (keep (fn [repo-rel]
                   (when-let [root-rel (repo-rel->root-rel root-prefix repo-rel)]
                     (when (and (not (and repo-gitignore
                                          (selector/matches-compiled? repo-gitignore repo-rel)))
                                (not (selector/matches-compiled? root-ignores root-rel)))
                       root-rel))))
           sort
           vec))

    :index
    (let [out (run-git! repo-root
                        ["-c" "core.quotepath=false"
                         "ls-files" "-z"]
                        "Failed to list files in Git index")]
      (->> (parse-nul-paths out)
           (keep (fn [repo-rel]
                   (when-let [root-rel (repo-rel->root-rel root-prefix repo-rel)]
                     (when (and (not (and repo-gitignore
                                          (selector/matches-compiled? repo-gitignore repo-rel)))
                                (not (selector/matches-compiled? root-ignores root-rel)))
                       root-rel))))
           sort
           vec))))

(defn- resolve-git-contexts
  [source-ctx context-specs]
  (if (empty? context-specs)
    {}
    (let [files-delay (delay (list-source-files source-ctx))]
      (into {}
            (map (fn [spec]
                   [spec
                    (cond
                      (contains? spec :text)
                      (:text spec)

                      (contains? spec :file)
                      (read-context-file-from-source source-ctx (:file spec))

                      (map? (:files spec))
                      (into (sorted-map-by (fn [a b] (compare (pr-str a) (pr-str b))))
                            (map (fn [[k p]]
                                   [k (read-context-file-from-source source-ctx p)]))
                            (:files spec))

                      (sequential? (:files spec))
                      (let [matched (selector/select-files (:files spec) @files-delay)]
                        (when (empty? matched)
                          (throw (ex-info (str "Context file patterns matched no files ("
                                               (name (:source source-ctx)) "): "
                                               (pr-str (:files spec)))
                                          {:type :solon/context-error
                                           :patterns (:files spec)
                                           :source (:source source-ctx)})))
                        (into (sorted-map)
                              (map (fn [rel]
                                     [rel (read-context-file-from-source source-ctx rel)]))
                              matched))

                      :else
                      (throw (ex-info (str "Unsupported context spec: " (pr-str spec))
                                      {:type :solon/context-error
                                       :spec spec})))]))
            context-specs))))

(defn parse-unified-diff-hunks
  "Parse unified diff (-U0) text into {repo-rel-path -> [[start-line end-line] ...]}.
   Pure deletions (+start,0) map to [(max 1 start) (max 1 start)] so enclosing
   symbols are treated as modified."
  [diff-text]
  (if (or (nil? diff-text) (str/blank? diff-text))
    {}
    (loop [lines (str/split-lines diff-text)
           cur-path nil
           acc {}]
      (if-not (seq lines)
        acc
        (let [line (first lines)
              more (next lines)]
          (cond
            (str/starts-with? line "+++ /dev/null")
            (recur more nil acc)

            (str/starts-with? line "+++ b/")
            (let [p (selector/normalize-path (subs line 6))]
              (recur more p (update acc p #(or % []))))

            (and cur-path (str/starts-with? line "@@ "))
            (if-let [[_ start-s cnt-s] (re-find #"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@" line)]
              (let [start (parse-long start-s)
                    cnt (if cnt-s (parse-long cnt-s) 1)
                    rng (if (zero? cnt)
                          [(max 1 start) (max 1 start)]
                          [start (+ start cnt -1)])]
                (recur more cur-path (update acc cur-path (fnil conj []) rng)))
              (recur more cur-path acc))

            :else
            (recur more cur-path acc)))))))

(defn- resolve-changed-lines-by-repo-path
  [repo-root scope git-scope untracked-paths]
  (let [diff-args
        (case (:mode scope)
          :commit
          ["-c" "diff.relative=false"
           "-c" "core.quotepath=false"
           "diff-tree" "--no-commit-id" "-p" "-U0"
           "-r" "-m" "--first-parent" "--root"
           "--diff-filter=ACMR" (:resolved-ref git-scope)]

          :diff-range
          (let [diff-base (or (:merge-base git-scope) (:resolved-from git-scope))]
            ["-c" "diff.relative=false"
             "-c" "core.quotepath=false"
             "diff" "-U0" "--ignore-submodules=all"
             "--diff-filter=ACMR" diff-base (:resolved-to git-scope)])

          :diff-working
          ["-c" "diff.relative=false"
           "-c" "core.quotepath=false"
           "diff" "-U0" "--ignore-submodules=all"
           "--diff-filter=ACMR" (:resolved-ref git-scope)]

          :base
          ["-c" "diff.relative=false"
           "-c" "core.quotepath=false"
           "diff" "-U0" "--ignore-submodules=all"
           "--diff-filter=ACMR" (:merge-base git-scope) (:resolved-head git-scope)]

          :base-working
          ["-c" "diff.relative=false"
           "-c" "core.quotepath=false"
           "diff" "-U0" "--ignore-submodules=all"
           "--diff-filter=ACMR" (:merge-base git-scope)]

          :working
          (if-let [head-sha (:resolved-head git-scope)]
            ["-c" "diff.relative=false"
             "-c" "core.quotepath=false"
             "diff" "-U0" "--ignore-submodules=all"
             "--diff-filter=ACMR" head-sha]
            ["-c" "diff.relative=false"
             "-c" "core.quotepath=false"
             "diff" "--cached" "-U0" "--ignore-submodules=all"
             "--diff-filter=ACMR"])

          :staged
          ["-c" "diff.relative=false"
           "-c" "core.quotepath=false"
           "diff" "--cached" "-U0" "--ignore-submodules=all"
           "--diff-filter=ACMR"])
        diff-out (run-git! repo-root diff-args "Failed to compute Git diff hunks")
        parsed (parse-unified-diff-hunks diff-out)]
    (reduce (fn [acc p]
              (assoc acc (selector/normalize-path p) :all))
            parsed
            (or untracked-paths #{}))))

(defn- read-source-file-content
  [{:keys [repo-root source target-sha]} repo-rel]
  (case source
    :working-tree
    (let [full-path (fs/path repo-root repo-rel)]
      (when (fs/regular-file? full-path)
        (slurp (str full-path))))

    :git-object
    (read-git-blob repo-root (str target-sha ":" repo-rel) {:optional? true})

    :index
    (read-git-blob repo-root (str ":" repo-rel) {:optional? true})))

(defn extract-git-file-facts
  "Resolve affected non-deleted files for a validated Git scope, filter them by
   --root, .gitignore, and config :ignore, compute hunk-level :changed-lines,
   and read their contents (plus any declared :context-specs and, when
   :load-graph-context? is true, all surrounding Clojure files from the same
   Git snapshot) from the target Git object, Git index, or working tree.

   Returns {:git-scope <metadata-map>
            :files [{:path root-rel :content string} ...]
            :changed-lines {root-rel -> :all | [[start end] ...]}
            :all-files [{:path root-rel :content string} ...] (when :load-graph-context?)
            :contexts {spec -> resolved-value}}."
  [{:keys [root ignore scope context-specs load-graph-context?]}]
  (let [root-path (fs/canonicalize root)
        repo-root (resolve-repo-root root-path)
        root-prefix (compute-root-prefix repo-root root-path)
        {:keys [repo-paths untracked-paths target-sha git-scope]} (resolve-affected-paths repo-root scope)
        source (:source git-scope)
        repo-gitignore (when-not (empty? root-prefix)
                         (selector/compile-patterns
                          (read-gitignore-from-source repo-root ".gitignore" source target-sha)
                          {:directory-prefix? true}))
        root-gitignore-path (if (empty? root-prefix)
                              ".gitignore"
                              (str root-prefix "/.gitignore"))
        root-gitignore-patterns (read-gitignore-from-source repo-root root-gitignore-path source target-sha)
        root-ignores (selector/compile-patterns
                      (-> [".git/**"]
                          (into root-gitignore-patterns)
                          (into ignore))
                      {:directory-prefix? true})
        entries (->> repo-paths
                     (keep (fn [repo-rel]
                             (when-let [root-rel (repo-rel->root-rel root-prefix repo-rel)]
                               (when (and (not (and repo-gitignore
                                                    (selector/matches-compiled? repo-gitignore repo-rel)))
                                          (not (selector/matches-compiled? root-ignores root-rel)))
                                 {:repo-rel repo-rel
                                  :root-rel root-rel}))))
                     (sort-by :root-rel)
                     vec)
        hunks-by-repo (if (seq entries)
                        (resolve-changed-lines-by-repo-path repo-root scope git-scope untracked-paths)
                        {})
        source-ctx {:root-path root-path
                    :repo-root repo-root
                    :root-prefix root-prefix
                    :ignore ignore
                    :source source
                    :target-sha target-sha
                    :repo-gitignore repo-gitignore
                    :root-ignores root-ignores}
        files (->> entries
                   (keep (fn [{:keys [repo-rel root-rel]}]
                           (when-some [content (read-source-file-content source-ctx repo-rel)]
                             {:path root-rel
                              :content content})))
                   vec)
        files-by-root-rel (into {} (map (fn [f] [(:path f) (:content f)])) files)
        changed-lines (into {}
                            (keep (fn [{:keys [repo-rel root-rel]}]
                                    (when (contains? files-by-root-rel root-rel)
                                      (let [h (get hunks-by-repo (selector/normalize-path repo-rel))]
                                        [root-rel (if (or (= :all h) (empty? h))
                                                    :all
                                                    h)]))))
                            entries)
        file-paths (map :path files)
        needs-snapshot-paths? (lang/needs-snapshot-paths-for-paths? file-paths)
        listed-source-paths (when (or load-graph-context? needs-snapshot-paths?)
                              (list-source-files source-ctx))
        all-files (when load-graph-context?
                    (let [all-rel-paths (->> listed-source-paths
                                             (filter lang/supported-code-file?)
                                             (concat file-paths)
                                             distinct
                                             sort)]
                      (->> all-rel-paths
                           (keep (fn [root-rel]
                                   (if (contains? files-by-root-rel root-rel)
                                     {:path root-rel
                                      :content (get files-by-root-rel root-rel)}
                                     (let [repo-rel (root-rel->repo-rel root-prefix root-rel)]
                                       (when-some [content (read-source-file-content source-ctx repo-rel)]
                                         {:path root-rel
                                          :content content})))))
                           vec)))
        config-filenames (lang/snapshot-config-files-for-paths
                          (concat file-paths (map :path all-files)))
        snapshot-configs (when (seq config-filenames)
                           (reduce (fn [acc cfg-name]
                                     (if-some [content (or (get files-by-root-rel cfg-name)
                                                           (read-source-file-content
                                                            source-ctx
                                                            (root-rel->repo-rel root-prefix cfg-name)))]
                                       (assoc acc cfg-name content)
                                       acc))
                                   {}
                                   config-filenames))
        contexts (resolve-git-contexts source-ctx context-specs)]
    (cond-> {:git-scope (assoc git-scope :affected-files (count files))
             :files files
             :changed-lines changed-lines
             :contexts contexts}
      (some? all-files)           (assoc :all-files all-files)
      (seq listed-source-paths)   (assoc :snapshot-paths (vec listed-source-paths))
      (seq snapshot-configs)      (assoc :snapshot-configs snapshot-configs
                                         :ts-configs snapshot-configs))))
