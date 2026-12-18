(ns tech.thomascothran.solon.extractor.registry
  "Host-side language extractor registry and multi-language extraction dispatch.

   Maps registered :lang-id keywords (matching core.lang/languages) to host
   extractor functions and invokes only extractors whose matched file partitions
   are non-empty, merging their canonical code fact maps deterministically."
  (:require [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.extractor.clojure :as clj-extractor]
            [tech.thomascothran.solon.extractor.java :as java-extractor]
            [tech.thomascothran.solon.extractor.typescript :as ts-extractor]))

(def default-extractors
  "Default host extractor functions keyed by registered :lang-id."
  {:clojure clj-extractor/extract-clojure-facts
   :java    java-extractor/extract-java-facts
   :js-ts   ts-extractor/extract-typescript-facts})

(defn extract-code-facts
  "Partition SOURCE-FILES by registered language (via core.facts/select-files-by-lang),
   invoke only the extractors with non-empty file partitions, and merge their
   normalized code fact maps deterministically.

   Options:
   - :rules          resolved Solon rules
   - :source-files   sequence of {:path :content} files to consider
   - :include-all?   when true (e.g. graph rule or plugin code capability), analyze
                     every supported code file rather than only rule-matched files
   - :root           project root directory
   - :snapshot-paths optional seq of all repo-relative paths in the active snapshot
   - :config-files   optional map of {config-filename content} from the active snapshot
   - :extractors     optional map of {lang-id extractor-fn} merged over default-extractors
   - :extractor-opts optional map of host options forwarded to extractors
                     (e.g. :kondo-runner, :kondo-bin, :ts-runner, :node-bin, :ts-module-path,
                     :java-runner, :java-bin)"
  [{:keys [rules source-files include-all? root snapshot-paths config-files
           extractors extractor-opts]}]
  (let [registry (merge default-extractors extractors)
        files-by-lang (facts/select-files-by-lang rules
                                                  source-files
                                                  {:include-all? include-all?})
        base-opts (cond-> (merge {:all-files source-files
                                  :root root}
                                 (into {} (remove (comp nil? val)) extractor-opts))
                    (seq snapshot-paths) (assoc :snapshot-paths snapshot-paths)
                    (seq config-files)   (assoc :config-files config-files))
        results (->> (sort (keys files-by-lang))
                     (keep (fn [lang-id]
                             (let [lang-files (get files-by-lang lang-id)]
                               (when (seq lang-files)
                                 (when-let [extractor-fn (get registry lang-id)]
                                   (extractor-fn (assoc base-opts :files lang-files)))))))
                     vec)]
    (cond
      (empty? results)      (facts/empty-code-facts)
      (= 1 (count results)) (first results)
      :else                 (apply facts/merge-code-facts results))))
