(ns tech.thomascothran.solon.core.lang
  "Pure, portable language descriptor registry and metadata lookup helpers.

   Centralizes language-varying metadata (extensions, dialects, qualified symbol
   separators, barrel facade filenames, docstring column offsets, and Git
   snapshot config files) as plain .cljc data so core rules, unit expansion, and
   Git snapshot plumbing remain language-agnostic."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.selector :as selector]))

(def languages
  "Registered Solon language descriptors keyed by :lang-id."
  {:clojure
   {:id :clojure
    :extensions #{".clj" ".cljs" ".cljc" ".bb"}
    :langs #{:clj :cljs :cljc :bb}
    :default-lang-by-ext {".cljs" :cljs
                          ".bb"   :bb
                          ".cljc" :clj
                          ".clj"  :clj}
    :symbol-sep "/"
    :barrel-filenames #{}
    :docstring-col-offset 1
    :needs-snapshot-paths? false
    :snapshot-config-files []}

   :js-ts
   {:id :js-ts
    :extensions #{".js" ".jsx" ".mjs" ".cjs" ".ts" ".tsx" ".mts" ".cts"}
    :langs #{:js :jsx :mjs :cjs :ts :tsx :mts :cts}
    :default-lang-by-ext {".tsx" :tsx
                          ".mts" :mts
                          ".cts" :cts
                          ".ts"  :ts
                          ".jsx" :jsx
                          ".mjs" :mjs
                          ".cjs" :cjs
                          ".js"  :js}
    :symbol-sep "#"
    :barrel-filenames #{"index.js" "index.jsx" "index.mjs" "index.cjs"
                        "index.ts" "index.tsx" "index.mts" "index.cts"}
    :docstring-col-offset 0
    :needs-snapshot-paths? true
    :snapshot-config-files ["tsconfig.json" "jsconfig.json"]}

   :java
   {:id :java
    :extensions #{".java"}
    :langs #{:java}
    :default-lang-by-ext {".java" :java}
    :symbol-sep "#"
    :barrel-filenames #{}
    :docstring-col-offset 0
    :needs-snapshot-paths? true
    :snapshot-config-files []}})

(def ^:private regex-meta-chars
  #{\. \^ \$ \* \+ \? \( \) \[ \] \{ \} \\ \|})

(defn- escape-regex-literal
  [s]
  (apply str
         (map (fn [ch]
                (if (contains? regex-meta-chars ch)
                  (str "\\" ch)
                  (str ch)))
              s)))

(defn language-for-id
  "Return the language descriptor for LANG-ID (or nil if unregistered)."
  ([lang-id]
   (language-for-id languages lang-id))
  ([registry lang-id]
   (get registry lang-id)))

(defn supported-extensions
  "Return the union set of all supported source file extensions across REGISTRY."
  ([]
   (supported-extensions languages))
  ([registry]
   (reduce (fn [acc desc]
             (into acc (:extensions desc)))
           #{}
           (vals registry))))

(defn- matched-extension
  [desc lower-path]
  (->> (:extensions desc)
       (sort-by (fn [ext] [(- (count ext)) ext]))
       (some (fn [ext]
               (when (str/ends-with? lower-path ext)
                 ext)))))

(defn language-for-path
  "Return the language descriptor matching file PATH (or nil if unsupported)."
  ([path]
   (language-for-path languages path))
  ([registry path]
   (when (string? path)
     (let [lower (str/lower-case (selector/normalize-path path))]
       (some (fn [[_ desc]]
               (when (matched-extension desc lower)
                 desc))
             (sort-by key registry))))))

(defn language-for-dialect
  "Return the language descriptor owning dialect keyword LANG-KW (or nil)."
  ([lang-kw]
   (language-for-dialect languages lang-kw))
  ([registry lang-kw]
   (when (keyword? lang-kw)
     (or (get registry lang-kw)
         (some (fn [[_ desc]]
                 (when (contains? (:langs desc) lang-kw)
                   desc))
               (sort-by key registry))))))

(defn supported-code-file?
  "Return true when PATH has a source extension supported by a registered language."
  ([path]
   (supported-code-file? languages path))
  ([registry path]
   (boolean (language-for-path registry path))))

(defn lang-file?
  "Return true when PATH belongs to the registered language LANG-ID."
  ([lang-id path]
   (lang-file? languages lang-id path))
  ([registry lang-id path]
   (when-let [desc (get registry lang-id)]
     (boolean (when (string? path)
                (matched-extension desc (str/lower-case (selector/normalize-path path))))))))

(defn default-dialect-for-path
  "Infer the default dialect keyword from a file PATH using its registered
   language descriptor (returns nil if PATH is not a supported code file)."
  ([path]
   (default-dialect-for-path languages path))
  ([registry path]
   (when (string? path)
     (let [lower (str/lower-case (selector/normalize-path path))]
       (when-let [desc (language-for-path registry lower)]
         (when-let [ext (matched-extension desc lower)]
           (or (get (:default-lang-by-ext desc) ext)
               (:id desc))))))))

(defn symbol-separator
  "Return the qualified symbol separator string (e.g. '/' or '#') for
   LANGS-OR-PATH (a file path string, dialect/lang-id keyword, or collection of
   dialect keywords). Defaults to '/' when unrecognized."
  ([langs-or-path]
   (symbol-separator languages langs-or-path))
  ([registry langs-or-path]
   (let [desc (cond
                (string? langs-or-path)  (language-for-path registry langs-or-path)
                (keyword? langs-or-path) (language-for-dialect registry langs-or-path)
                (coll? langs-or-path)    (some #(language-for-dialect registry %) langs-or-path)
                :else nil)]
     (or (:symbol-sep desc) "/"))))

(defn qualified-symbol
  "Format a qualified symbol string from MODULE-OR-NS and NAME-STR using the
   separator defined by the language descriptor for LANGS-OR-PATH."
  ([module-or-ns name-str langs-or-path]
   (qualified-symbol languages module-or-ns name-str langs-or-path))
  ([registry module-or-ns name-str langs-or-path]
   (when (and module-or-ns name-str)
     (str module-or-ns (symbol-separator registry langs-or-path) name-str))))

(defn barrel-subpath?
  "Return true when SUBPATH is a top-level barrel facade filename for any
   registered language (e.g. 'index.ts', 'index.js')."
  ([subpath]
   (barrel-subpath? languages subpath))
  ([registry subpath]
   (when (string? subpath)
     (let [lower (str/lower-case subpath)]
       (boolean
        (some (fn [desc]
                (contains? (:barrel-filenames desc) lower))
              (vals registry)))))))

(defn docstring-col-offset
  "Return the first-line column offset for docstring literal matches in PATH
   (e.g. 1 for Clojure string literals' opening quote, 0 for JSDoc)."
  ([path]
   (docstring-col-offset languages path))
  ([registry path]
   (or (:docstring-col-offset (language-for-path registry path)) 0)))

(defn needs-snapshot-paths-for-paths?
  "Return true when any path in PATHS belongs to a language requiring the full
   snapshot path listing (e.g. JS/TS module resolution)."
  ([paths]
   (needs-snapshot-paths-for-paths? languages paths))
  ([registry paths]
   (boolean
    (some (fn [p]
            (true? (:needs-snapshot-paths? (language-for-path registry p))))
          paths))))

(defn snapshot-config-files-for-paths
  "Return the deduplicated vector of :snapshot-config-files required by the
   languages present in PATHS, ordered deterministically by language ID."
  ([paths]
   (snapshot-config-files-for-paths languages paths))
  ([registry paths]
   (let [present-ids (into #{}
                           (keep (fn [p]
                                   (:id (language-for-path registry p))))
                           paths)]
     (->> (sort present-ids)
          (mapcat (fn [lang-id]
                    (:snapshot-config-files (get registry lang-id))))
          distinct
          vec))))

(defn extension-regex-alternation
  "Return a regex alternation string matching all registered source extensions
   (without leading dots, ordered longest-first then alphabetically), suitable
   for module path parsing."
  ([]
   (extension-regex-alternation languages))
  ([registry]
   (->> (supported-extensions registry)
        (map (fn [ext]
               (if (str/starts-with? ext ".")
                 (subs ext 1)
                 ext)))
        (sort-by (fn [s] [(- (count s)) s]))
        (map escape-regex-literal)
        (str/join "|"))))
