(ns tech.thomascothran.solon.core.engine.extractor
  "Host-adapter Pavlov bthread bridging :solon/extract-facts to codebase
   fact extraction."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]))

(defn make-extractor-bthread
  "Host-adapter bthread handling :solon/extract-facts using an injected extract-fn.
   extract-fn may return either a sequence of file facts [{:path :content} ...]
   or a map {:files [...] :all-files [...] :changed-lines {...} :contexts {...} :clojure {...}}."
  [extract-fn]
  (b/scenario
   [{:wait-on #{:solon/extract-facts}}
    (fn [{:keys [event state]}]
      (let [{:keys [extract-fn replies]} state
            req (cond-> {:root (:root event)
                         :ignore (:ignore event)
                         :context-specs (:context-specs event)}
                  (contains? event :capabilities)
                  (assoc :capabilities (:capabilities event)))
            res (extract-fn req)
            files (if (map? res) (:files res) res)
            contexts (if (map? res) (or (:contexts res) {}) {})
            code-facts (when (map? res) (:code res))
            clojure-facts (when (map? res) (:clojure res))
            all-files (when (map? res) (:all-files res))
            changed-lines (when (map? res) (:changed-lines res))
            extracted-ev (cond-> {:type :solon/facts-extracted
                                  :files files
                                  :contexts contexts}
                           (some? code-facts)    (assoc :code code-facts)
                           (some? clojure-facts) (assoc :clojure clojure-facts)
                           (some? all-files)     (assoc :all-files all-files)
                           (some? changed-lines) (assoc :changed-lines changed-lines))]
        {:bid {:wait-on #{:solon/extract-facts}
               :bthreads {[::facts-resp replies]
                          (single-bid/make-single-bid-bthread {:request #{extracted-ev}})}}
         :state (update state :replies inc)
         :next-step :current}))]
   {:initial-state {:extract-fn extract-fn
                    :replies 0}}))
