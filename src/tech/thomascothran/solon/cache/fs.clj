(ns tech.thomascothran.solon.cache.fs
  "Local disk content-hash evaluation cache for Solon.

   What is hashed (SHA-256):
     - Cache schema version
     - Provider keyword and effective model ID
     - Canonicalized Decisions API :input (formatted target path + file content,
       plus each question's :type, :instructions, and :criteria)

   Why gates (:warn / :fail / :message) are intentionally excluded from the key:
     Decision models return calibrated probabilities independent of Solon's
     deterministic threshold gates. Tweaking a :warn or :fail threshold in
     the config therefore hits the disk cache and re-evaluates gates instantly
     with zero model API calls, while changing code, file path, question text,
     options/levels, or model version invalidates the key automatically.

   Plugs directly into Solon's :solon/cache-lookup and :solon/cache-store event
   seam via :cache-bthread with atomic writes and corruption-resilient reads."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid])
  (:import [java.security MessageDigest]))

(def cache-version 2)

(defn- canonicalize
  "Recursively sort maps so pr-str produces a deterministic representation."
  [x]
  (cond
    (map? x)
    (into (sorted-map-by (fn [a b] (compare (pr-str a) (pr-str b))))
          (map (fn [[k v]] [k (canonicalize v)]))
          x)

    (set? x)
    (into (sorted-set-by (fn [a b] (compare (pr-str a) (pr-str b))))
          (map canonicalize)
          x)

    (vector? x)
    (mapv canonicalize x)

    (sequential? x)
    (mapv canonicalize x)

    :else x))

(defn sha256-hex
  "Compute lowercase hex SHA-256 digest of UTF-8 string S."
  [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bytes (.digest md (.getBytes s "UTF-8"))
        sb (StringBuilder. (* 2 (alength bytes)))]
    (dotimes [i (alength bytes)]
      (.append sb (format "%02x" (bit-and 0xff (aget bytes i)))))
    (.toString sb)))

(defn cache-key
  "Compute deterministic SHA-256 cache key for an evaluation unit and provider/model."
  [{:keys [rule target state context provider model]}]
  (let [effective-model (or (:model rule) model)
        input (decisions/build-input {:rule rule :target target :state state :context context})
        payload (canonicalize {:cache-version cache-version
                               :provider (keyword (or provider :unknown))
                               :model (str effective-model)
                               :input input})]
    (sha256-hex (pr-str payload))))

(defn entry-path
  "Return the filesystem path for cache entry KEY inside CACHE-DIR."
  [cache-dir key]
  (str (fs/path cache-dir (str key ".edn"))))

(defn- valid-entry?
  [entry expected-key rule]
  (and (map? entry)
       (= cache-version (:cache-version entry))
       (= expected-key (:key entry))
       (map? (:answers entry))
       (every? #(contains? (:answers entry) %) (keys (:questions rule)))))

(defn read-entry
  "Read and validate a cached answers map from disk. Returns nil on miss or corruption."
  [cache-dir key rule]
  (let [p (entry-path cache-dir key)]
    (when (fs/regular-file? p)
      (try
        (let [entry (edn/read-string (slurp p))]
          (when (valid-entry? entry key rule)
            (:answers entry)))
        (catch Exception _ nil)))))

(defn write-entry!
  "Atomically write a cache entry to disk. Swallows IO errors (cache-store is cold)."
  [cache-dir {:keys [key provider model rule target answers]}]
  (try
    (fs/create-dirs cache-dir)
    (let [dest (entry-path cache-dir key)
          tmp (str (fs/path cache-dir (str key "." (random-uuid) ".tmp")))
          payload {:cache-version cache-version
                   :key key
                   :provider provider
                   :model (or (:model rule) model)
                   :rule-id (:id rule)
                   :target target
                   :answers answers}]
      (spit tmp (pr-str payload))
      (try
        (fs/move tmp dest {:replace-existing true :atomic-move true})
        (catch Exception _
          (fs/move tmp dest {:replace-existing true})))
      dest)
    (catch Exception _ nil)))

(defn make-lookup-bthread
  "Disk-backed :solon/cache-lookup bthread replying with addressed
   [:solon/cache-hit unit-id] or [:solon/cache-miss unit-id]."
  [{:keys [cache-dir provider model]}]
  (b/scenario
   [{:wait-on #{:solon/cache-lookup}}
    (fn [{:keys [event state]}]
      (let [{:keys [cache-dir provider model replies]} state
            uid (:unit-id event)
            rule (:rule event)
            k (try
                (cache-key {:rule rule
                            :target (:target event)
                            :state (:state event)
                            :context (:context event)
                            :provider provider
                            :model model})
                (catch Exception _ nil))
            cached (when k (read-entry cache-dir k rule))]
        {:bid {:wait-on #{:solon/cache-lookup}
               :bthreads {[::lookup-resp replies]
                          (single-bid/make-single-bid-bthread
                           (if cached
                             {:request #{{:type [:solon/cache-hit uid]
                                          :unit-id uid
                                          :answers cached}}}
                             {:request #{{:type [:solon/cache-miss uid]
                                          :unit-id uid}}}))}}
         :state (update state :replies inc)
         :next-step :current}))]
   {:initial-state {:cache-dir cache-dir
                    :provider provider
                    :model model
                    :replies 0}}))

(defn make-store-bthread
  "Disk-backed :solon/cache-store bthread persisting answers by SHA-256 content key."
  [{:keys [cache-dir provider model]}]
  (b/scenario
   [{:wait-on #{:solon/cache-store}}
    (fn [{:keys [event state]}]
      (let [{:keys [cache-dir provider model]} state
            rule (:rule event)
            target (:target event)
            k (try
                (cache-key {:rule rule
                            :target target
                            :state (:state event)
                            :context (:context event)
                            :provider provider
                            :model model})
                (catch Exception _ nil))]
        (when k
          (write-entry! cache-dir {:key k
                                   :provider provider
                                   :model model
                                   :rule rule
                                   :target target
                                   :answers (:answers event)})))
      {:bid {:wait-on #{:solon/cache-store}}
       :next-step :current})]
   {:initial-state {:cache-dir cache-dir
                    :provider provider
                    :model model}}))

(defn make-fs-cache-bthreads
  "Return the pair of disk-backed cache bthreads (lookup + store)."
  [opts]
  [[::lookup (make-lookup-bthread opts)]
   [::store  (make-store-bthread opts)]])

(defn make-fs-cache-bthread
  "Single-bthread wrapper spawning the disk-backed lookup and store cache bthreads.
   Plugs directly into core.engine/run! via :cache-bthread."
  [opts]
  (b/scenario
   [(fn [{:keys [state]}]
      {:bid {:bthreads (into {} (make-fs-cache-bthreads state))}})]
   {:initial-state opts}))
