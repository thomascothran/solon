(ns tech.thomascothran.solon.extractor.java
  "Host-side Java fact extraction powered by the JDK's built-in Compiler Tree
   API (jdk.compiler JavacTask + TreePathScanner + DocTrees, bundled in
   resources/solon/JavaExtractor.java).

   Invokes `java <script>` (JEP 330 single-file source launch) over JSON
   stdin/stdout so working-tree files, Git commit blobs, Git diff snapshots,
   and staged index files all behave identically without writing target source
   files to disk.

   Fails closed with {:type :solon/extractor-error :extractor :java ...} when
   java or jdk.compiler is unavailable, when the helper exits non-zero, or when
   output JSON is malformed."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.solon.core.facts.common :as facts-common]
            [tech.thomascothran.solon.core.facts.java :as facts-java]
            [tech.thomascothran.solon.core.lang :as lang]
            [tech.thomascothran.solon.core.selector :as selector])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.nio.charset StandardCharsets]))

(def ^:private script-resource-path
  "solon/JavaExtractor.java")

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

(defn- resolve-java-bin
  [java-bin]
  (or (when (and (string? java-bin) (not (str/blank? java-bin)))
        java-bin)
      (let [env-bin (System/getenv "SOLON_JAVA_BIN")]
        (when (and (string? env-bin) (not (str/blank? env-bin)))
          env-bin))
      "java"))

(defn- resolve-script-path!
  "Resolve resources/solon/JavaExtractor.java to a filesystem path runnable via
   `java <script>` (preserving the .java filename extension required by JEP 330).
   Returns {:path <str> :temp-dir <Path-or-nil>}."
  []
  (if-let [res (io/resource script-resource-path)]
    (if (= "file" (.getProtocol res))
      {:path (.getPath (io/file res))
       :temp-dir nil}
      (let [tmp-dir (fs/create-temp-dir {:prefix "solon-java-extractor-"})
            dest (fs/path tmp-dir "JavaExtractor.java")]
        (with-open [in (.openStream res)]
          (io/copy in (io/file (str dest))))
        {:path (str dest)
         :temp-dir tmp-dir}))
    (throw (ex-info (str "Bundled Java extractor source not found on classpath: "
                         script-resource-path)
                    {:type :solon/extractor-error
                     :extractor :java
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

(defn- run-java-subprocess!
  [{:keys [payload java-bin]}]
  (let [bin (resolve-java-bin java-bin)
        {:keys [path temp-dir]} (resolve-script-path!)]
    (try
      (let [pb (ProcessBuilder. ^java.util.List [bin path])
            proc (try
                   (.start pb)
                   (catch java.io.IOException e
                     (throw (ex-info (str "Failed to start Java executable '" bin
                                          "' for Java extraction: "
                                          (ex-message e)
                                          ". Ensure a JDK (>= 11) is installed and on PATH (or set SOLON_JAVA_BIN / :java-bin).")
                                     {:type :solon/extractor-error
                                      :extractor :java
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
                              (str "Java extractor failed with exit code " exit-code))]
              (throw (ex-info err-msg
                              (cond-> {:type :solon/extractor-error
                                       :extractor :java
                                       :binary bin
                                       :exit-code exit-code
                                       :stderr stderr-str}
                                (:code err-info) (assoc :code (:code err-info)))))))
          (try
            (let [parsed (json/read-str stdout-str)]
              (when-not (map? parsed)
                (throw (ex-info "Java extractor returned non-map JSON output"
                                {:type :solon/extractor-error
                                 :extractor :java
                                 :binary bin})))
              parsed)
            (catch clojure.lang.ExceptionInfo e
              (throw e))
            (catch Exception e
              (throw (ex-info (str "Failed to parse JSON output from Java extractor: "
                                   (ex-message e))
                              {:type :solon/extractor-error
                               :extractor :java
                               :binary bin}
                              e))))))
      (finally
        (when temp-dir
          (try
            (fs/delete-tree temp-dir)
            (catch Exception _ nil)))))))

(defn run-java-extractor
  "Run the Java extractor over an in-memory sequence of {:path :content} Java files.

   Options:
   - :files          sequence of {:path :content} Java files to analyze
   - :snapshot-paths optional seq of all repo-relative paths in the active snapshot
   - :root           optional project root directory (default \".\")
   - :java-runner    optional custom fn (fn [{:keys [root files snapshot-paths]}] -> raw-map)
   - :java-bin       optional java executable name/path (default SOLON_JAVA_BIN or \"java\")"
  [{:keys [files snapshot-paths root java-runner java-bin]}]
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
          eff-root (or root ".")]
      (if java-runner
        (java-runner {:root eff-root
                      :files norm-files
                      :snapshot-paths norm-snapshot})
        (let [payload {:root eff-root
                       :files norm-files
                       :snapshotPaths norm-snapshot}]
          (run-java-subprocess! {:payload payload
                                 :java-bin java-bin}))))))

(defn extract-java-facts
  "Extract normalized Java code facts from a sequence of file maps {:path :content}.
   Non-Java files are ignored (and java is never spawned when no .java files match).
   Returns the canonical code fact map produced by core.facts.java/normalize-java-analysis."
  [{:keys [files all-files snapshot-paths root java-runner java-bin]}]
  (let [java-files (->> files
                        (map #(update % :path selector/normalize-path))
                        (filter #(lang/lang-file? :java (:path %)))
                        vec)]
    (if (empty? java-files)
      (facts-common/empty-code-facts)
      (let [eff-snapshot-paths (->> (concat snapshot-paths
                                            (map :path all-files)
                                            (map :path files))
                                    (map selector/normalize-path)
                                    distinct
                                    sort
                                    vec)
            raw (run-java-extractor {:files java-files
                                     :snapshot-paths eff-snapshot-paths
                                     :root root
                                     :java-runner java-runner
                                     :java-bin java-bin})]
        (facts-java/normalize-java-analysis {:files java-files
                                             :analysis raw})))))
