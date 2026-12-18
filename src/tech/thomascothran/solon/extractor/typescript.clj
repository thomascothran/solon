(ns tech.thomascothran.solon.extractor.typescript
  "Host-side JavaScript & TypeScript fact extraction powered by Node and the
   TypeScript Compiler API (bundled in resources/solon/ts_extractor.mjs).

   Invokes Node over JSON stdin/stdout so working-tree files, Git commit blobs,
   Git diff snapshots, and staged index files all behave identically without
   writing target source files to disk.

   Fails closed with {:type :solon/extractor-error} when node or the typescript
   package is unavailable, when the helper exits non-zero, or when output JSON
   is malformed."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.core.facts.common :as facts-common]
            [tech.thomascothran.solon.core.facts.typescript :as facts-ts]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.nio.charset StandardCharsets]))

(def ^:private script-resource-path
  "solon/ts_extractor.mjs")

(def ^:private ts-config-filenames
  (set (:snapshot-config-files (lang/language-for-id :js-ts))))

(defn- read-all-bytes
  [^InputStream in]
  (let [buf (byte-array 8192)
        out (ByteArrayOutputStream.)]
    (loop []
      (let [n (.read in buf)]
        (if (neg? n)
          (.toByteArray out)
          (do
            (.write out buf 0 n)
            (recur)))))))

(defn- bytes->utf8
  [^bytes bs]
  (String. bs StandardCharsets/UTF_8))

(defn- resolve-script-path!
  "Resolve resources/solon/ts_extractor.mjs to a filesystem path runnable by Node.
   Returns {:path <str> :temp-dir <Path-or-nil>}."
  []
  (if-let [res (io/resource script-resource-path)]
    (if (= "file" (.getProtocol res))
      {:path (.getPath (io/file res))
       :temp-dir nil}
      (let [tmp-dir (fs/create-temp-dir {:prefix "solon-ts-extractor-"})
            dest (fs/path tmp-dir "ts_extractor.mjs")]
        (with-open [in (.openStream res)]
          (io/copy in (io/file (str dest))))
        {:path (str dest)
         :temp-dir tmp-dir}))
    (throw (ex-info (str "Bundled TypeScript extractor script not found on classpath: "
                         script-resource-path)
                    {:type :solon/extractor-error
                     :extractor :typescript
                     :resource script-resource-path}))))

(defn- parse-error-stderr
  [stderr-str]
  (let [trimmed (str/trim (or stderr-str ""))]
    (when-not (str/blank? trimmed)
      (try
        (let [parsed (json/read-str trimmed)]
          (when (map? parsed)
            parsed))
        (catch Exception _
          {:error trimmed})))))

(defn- run-ts-subprocess!
  [{:keys [payload node-bin]}]
  (let [bin (or node-bin "node")
        {:keys [path temp-dir]} (resolve-script-path!)]
    (try
      (let [pb (ProcessBuilder. ^java.util.List [bin path])
            proc (try
                   (.start pb)
                   (catch java.io.IOException e
                     (throw (ex-info (str "Failed to start Node executable '" bin
                                          "' for TypeScript/JavaScript extraction: "
                                          (ex-message e)
                                          ". Ensure Node.js is installed and on PATH (or pass :node-bin).")
                                     {:type :solon/extractor-error
                                      :extractor :typescript
                                      :binary bin}
                                     e))))
            payload-bytes (.getBytes (json/write-str payload) StandardCharsets/UTF_8)
            stdout-fut (future (bytes->utf8 (read-all-bytes (.getInputStream proc))))
            stderr-fut (future (bytes->utf8 (read-all-bytes (.getErrorStream proc))))]
        (with-open [stdin (.getOutputStream proc)]
          (.write stdin payload-bytes)
          (.flush stdin))
        (let [exit-code (.waitFor proc)
              stdout-str @stdout-fut
              stderr-str @stderr-fut]
          (when-not (zero? exit-code)
            (let [err-info (parse-error-stderr stderr-str)
                  err-msg (or (:error err-info)
                              (str "TypeScript/JavaScript extractor failed with exit code " exit-code))]
              (throw (ex-info err-msg
                              (cond-> {:type :solon/extractor-error
                                       :extractor :typescript
                                       :binary bin
                                       :exit-code exit-code
                                       :stderr stderr-str}
                                (:code err-info) (assoc :code (:code err-info)))))))
          (try
            (let [parsed (json/read-str stdout-str)]
              (when-not (map? parsed)
                (throw (ex-info "TypeScript/JavaScript extractor returned non-map JSON output"
                                {:type :solon/extractor-error
                                 :extractor :typescript
                                 :binary bin})))
              parsed)
            (catch clojure.lang.ExceptionInfo e
              (throw e))
            (catch Exception e
              (throw (ex-info (str "Failed to parse JSON output from TypeScript/JavaScript extractor: "
                                   (ex-message e))
                              {:type :solon/extractor-error
                               :extractor :typescript
                               :binary bin}
                              e))))))
      (finally
        (when temp-dir
          (try
            (fs/delete-tree temp-dir)
            (catch Exception _ nil)))))))

(defn- collect-config-files
  [explicit-configs all-files files]
  (let [from-files (reduce (fn [acc {:keys [path content]}]
                             (let [norm (selector/normalize-path path)]
                               (if (and (contains? ts-config-filenames norm)
                                        (string? content)
                                        (not (contains? acc norm)))
                                 (assoc acc norm content)
                                 acc)))
                           {}
                           (concat files all-files))]
    (merge from-files
           (into {}
                 (map (fn [[k v]] [(selector/normalize-path (name k)) v]))
                 (or explicit-configs {})))))

(defn run-ts-extractor
  "Run the TypeScript/JavaScript extractor over an in-memory sequence of
   {:path :content} JS/TS files.

   Options:
   - :files          sequence of {:path :content} JS/TS files to analyze
   - :snapshot-paths optional seq of all repo-relative paths in the active snapshot
   - :config-files   optional map of {\"tsconfig.json\" content, ...}
   - :root           optional project root directory (default \".\")
   - :ts-runner      optional custom fn (fn [{:keys [root files snapshot-paths config-files ts-module-path]}] -> raw-map)
   - :node-bin       optional node executable name/path (default \"node\")
   - :ts-module-path optional explicit path to the typescript npm package"
  [{:keys [files snapshot-paths config-files root ts-runner node-bin ts-module-path]}]
  (if (empty? files)
    {:namespaces []
     :requires []
     :definitions []
     :var-usages []
     :errors []}
    (let [norm-files (mapv (fn [{:keys [path content]}]
                             {:path (selector/normalize-path path)
                              :content (or content "")})
                           files)
          norm-snapshot (->> (concat (map :path norm-files) snapshot-paths)
                             (map selector/normalize-path)
                             distinct
                             sort
                             vec)
          eff-root (or root ".")
          eff-configs (or config-files {})]
      (if ts-runner
        (ts-runner (cond-> {:root eff-root
                            :files norm-files
                            :snapshot-paths norm-snapshot
                            :config-files eff-configs}
                     ts-module-path (assoc :ts-module-path ts-module-path)))
        (let [payload (cond-> {:root eff-root
                               :files norm-files
                               :snapshotPaths norm-snapshot
                               :configFiles eff-configs}
                        ts-module-path (assoc :tsModulePath ts-module-path))]
          (run-ts-subprocess! {:payload payload
                               :node-bin node-bin}))))))

(defn extract-typescript-facts
  "Extract normalized JS/TS code facts from a sequence of file maps {:path :content}.
   Non-JS/TS files are ignored (and Node is never spawned when no JS/TS files match).
   Returns the canonical code fact map produced by core.facts.typescript/normalize-ts-analysis."
  [{:keys [files all-files snapshot-paths config-files root ts-runner node-bin ts-module-path]}]
  (let [js-ts-files (->> files
                         (map #(update % :path selector/normalize-path))
                         (filter #(lang/lang-file? :js-ts (:path %)))
                         vec)]
    (if (empty? js-ts-files)
      (facts-common/empty-code-facts)
      (let [eff-snapshot-paths (->> (concat snapshot-paths
                                            (map :path all-files)
                                            (map :path files))
                                    (map selector/normalize-path)
                                    distinct
                                    sort
                                    vec)
            eff-configs (collect-config-files config-files all-files files)
            raw (run-ts-extractor {:files js-ts-files
                                   :snapshot-paths eff-snapshot-paths
                                   :config-files eff-configs
                                   :root root
                                   :ts-runner ts-runner
                                   :node-bin node-bin
                                   :ts-module-path ts-module-path})]
        (facts-ts/normalize-ts-analysis
         {:files js-ts-files
          :analysis raw})))))
