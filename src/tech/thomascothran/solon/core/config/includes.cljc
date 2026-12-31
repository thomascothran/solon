(ns tech.thomascothran.solon.core.config.includes
  "Prepare a config file named by :include-configs for merging into the top-level
   config: rewrite its paths, which are relative to its own directory, to be
   relative to the project root, and check it sets only what it may."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.config :as config]))

(def top-level-only-keys
  "Settings that apply to the whole run, so an included file cannot set them."
  [:provider :cache :policy :include-configs])

(defn- parent-dir
  "Return the directory of repo-relative PATH, or nil when it is in the root."
  [path]
  (when-let [idx (str/last-index-of path "/")]
    (subs path 0 idx)))

(defn- escapes?
  "True when path or pattern S has a '..' segment."
  [s]
  (boolean (some #{".."} (str/split (str/replace s "\\" "/") #"/"))))

(defn- absolute?
  [s]
  (boolean (re-find #"^\s*(?:[/\\]|[A-Za-z]:)" s)))

(defn rebase-pattern
  "Make gitignore-style PATTERN, written relative to DIR, relative to the root.
   A pattern with no inner slash matches at any depth, but only under DIR.
   Returns values that are not usable patterns unchanged."
  [dir pattern]
  (if-not (and dir (string? pattern))
    pattern
    (let [trimmed (str/trim pattern)
          negated? (str/starts-with? trimmed "!")
          body (cond-> trimmed negated? (subs 1))
          anchored? (str/includes? (str/replace body #"/+$" "") "/")
          clean (str/replace body #"^/+" "")]
      (if (str/blank? clean)
        pattern
        (str (when negated? "!") dir (if anchored? "/" "/**/") clean)))))

(defn- rebase-path
  "Prefix PATH with DIR. Leaves a value that is not a path inside DIR unchanged, so
   that validation rejects what the user wrote."
  [dir path]
  (if (and dir (string? path) (not (str/blank? path))
           (not (absolute? path)) (not (escapes? path)))
    (str dir "/" (config/normalize-rel-path path))
    path))

(defn- rebase-glob
  "Like rebase-pattern, but leaves absolute patterns unchanged: contexts reject them."
  [dir pattern]
  (if (and (string? pattern) (absolute? (str/replace pattern #"^\s*!" "")))
    pattern
    (rebase-pattern dir pattern)))

(defn- update-some
  "Update K in M with F when M is a map whose K satisfies PRED."
  [m k pred f]
  (if (and (map? m) (pred (get m k)))
    (update m k f)
    m))

(defn- update-patterns
  [m k dir]
  (update-some m k sequential? (partial mapv #(rebase-pattern dir %))))

(defn- rebase-context
  "Rebase the document paths of context SPEC. Code contexts (with a :type) keep
   their keys as written: those belong to the context's method."
  [dir spec]
  (if (or (not (map? spec)) (contains? spec :type))
    spec
    (-> spec
        (update-some :file string? #(rebase-path dir %))
        (update-some :files map? (fn [m] (update-vals m #(rebase-path dir %))))
        (update-some :files sequential? (partial mapv #(rebase-glob dir %))))))

(defn- rebase-rule
  [dir ignore rule]
  (if-not (map? rule)
    rule
    (cond-> (-> rule
                (update-patterns :files dir)
                (update-some :graph map?
                             (fn [graph]
                               (-> graph
                                   (update-patterns :leaves dir)
                                   (update-some :barrier map? #(update-patterns % :files dir)))))
                (update-some :check map?
                             (fn [check]
                               (-> check
                                   (update-patterns :forbid-files dir)
                                   (update-patterns :allow-files dir)
                                   (update-patterns :allow-from dir)
                                   (update-some :module-pattern string?
                                                #(rebase-pattern dir (config/normalize-rel-path %))))))
                (update-some :context map? (fn [m] (update-vals m #(rebase-context dir %)))))
      (seq ignore) (assoc :solon/ignore (mapv #(rebase-pattern dir %) ignore)))))

(defn- rule-patterns
  "Return [label value] for each file pattern in RULE."
  [rule]
  (for [[k v] (concat (select-keys rule [:files])
                      (when (map? (:graph rule)) (select-keys (:graph rule) [:leaves]))
                      (when (map? (get-in rule [:graph :barrier]))
                        (update-keys (select-keys (get-in rule [:graph :barrier]) [:files])
                                     #(str ":barrier " %)))
                      (when (map? (:check rule))
                        (select-keys (:check rule) [:forbid-files :allow-files :allow-from :module-pattern])))
        pattern (if (sequential? v) v [v])]
    [(str "Rule " (pr-str (:id rule)) " " k) pattern]))

(defn- include-errors
  [{:keys [ignore rules] :as raw}]
  (let [ignore-ok? (or (nil? ignore)
                       (and (sequential? ignore)
                            (every? #(and (string? %) (not (str/blank? %))) ignore)))]
    (vec
     (concat
      (for [k top-level-only-keys
            :when (contains? raw k)]
        (str k " can only be set in the top-level config"))
      (when-not ignore-ok?
        [":ignore must be a sequence of non-blank pattern strings"])
      (for [[label pattern] (concat (when ignore-ok? (map #(vector ":ignore" %) ignore))
                                    (when (sequential? rules)
                                      (mapcat rule-patterns (filter map? rules))))
            :when (and (string? pattern) (escapes? pattern))]
        (str label " " (pr-str pattern) " points outside this file's directory;"
             " put rules about other directories in the top-level config"))))))

(defn prepare
  "Prepare RAW, the unresolved config read from repo-relative PATH, for merging.
   Returns {:path :config :errors}. The file's :ignore moves onto each of its rules
   as :solon/ignore, so it affects no other rule."
  [path raw]
  (if-not (map? raw)
    {:path path :config {} :errors ["Config must be a map"]}
    (let [errors (include-errors raw)
          dir (parent-dir path)
          ignore (when (sequential? (:ignore raw)) (:ignore raw))]
      {:path path
       :errors errors
       :config (-> (select-keys raw [:catalogs :contexts :plugins :rules])
                   (update-some :contexts map? (fn [m] (update-vals m #(rebase-context dir %))))
                   (update-some :rules sequential? (partial mapv #(rebase-rule dir ignore %))))})))
