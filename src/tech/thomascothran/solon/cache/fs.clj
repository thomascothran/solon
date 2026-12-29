(ns tech.thomascothran.solon.cache.fs
  "Local disk content-hash evaluation cache for Solon.

   One entry per question. What is hashed (SHA-256):
     - Cache schema version
     - Provider keyword and effective model ID
     - Hash of the canonicalized Decisions API :state (formatted target path +
       file content + resolved context)
     - That question's own :type, :instructions, and :criteria

   Adding or editing one question therefore leaves its siblings cached.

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
            [tech.thomascothran.solon.core.engine.cache :as engine-cache]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid])
  (:import [java.security MessageDigest]))

(def cache-version 3)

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

(defn question-keys
  "Return {q-id SHA-256 cache key} for the questions of :rule asked about one
   state. A key covers provider, model, state, and that question's own spec, but
   not its id or its rule, so rules asking the same question share an entry."
  [{:keys [rule target state context provider model]}]
  (let [{:keys [state questions]} (decisions/build-input {:rule rule
                                                          :target target
                                                          :state state
                                                          :context context})
        state-hash (sha256-hex (pr-str (canonicalize state)))]
    (update-vals questions
                 (fn [question]
                   (sha256-hex
                    (pr-str
                     (canonicalize {:cache-version cache-version
                                    :provider (keyword (or provider :unknown))
                                    :model (str (or (:model rule) model))
                                    :state-hash state-hash
                                    :question question})))))))

(defn entry-path
  "Return the filesystem path for cache entry KEY inside CACHE-DIR."
  [cache-dir key]
  (str (fs/path cache-dir (str key ".edn"))))

(defn- valid-entry?
  [entry expected-key question]
  (and (map? entry)
       (= cache-version (:cache-version entry))
       (= expected-key (:key entry))
       (map? (:answer entry))
       (= (keyword (:type question)) (:type (:answer entry)))))

(defn read-entry
  "Read and validate the cached answer to QUESTION. Returns nil on miss or corruption."
  [cache-dir key question]
  (let [p (entry-path cache-dir key)]
    (when (fs/regular-file? p)
      (try
        (let [entry (edn/read-string (slurp p))]
          (when (valid-entry? entry key question)
            (:answer entry)))
        (catch Exception _ nil)))))

(defn write-entry!
  "Atomically write one question's answer to disk. Swallows IO errors (cache-store is cold)."
  [cache-dir {:keys [key provider model target question answer]}]
  (try
    (fs/create-dirs cache-dir)
    (let [dest (entry-path cache-dir key)
          tmp (str (fs/path cache-dir (str key "." (random-uuid) ".tmp")))
          payload {:cache-version cache-version
                   :key key
                   :provider provider
                   :model model
                   :target target
                   :question (:ask question)
                   :answer answer}]
      (spit tmp (pr-str payload))
      (try
        (fs/move tmp dest {:replace-existing true :atomic-move true})
        (catch Exception _
          (fs/move tmp dest {:replace-existing true})))
      dest)
    (catch Exception _ nil)))

(defn- event-question-keys
  "Cache keys for a lookup or store EVENT, or nil when its input is invalid (the
   budget check then fails the unit closed)."
  [event opts]
  (try
    (question-keys (merge (select-keys event [:rule :target :state :context])
                          (select-keys opts [:provider :model])))
    (catch Exception _ nil)))

(defn make-lookup-bthread
  "Disk-backed :solon/cache-lookup bthread replying with addressed
   [:solon/cache-hit unit-id] or [:solon/cache-miss unit-id]; a miss carries the
   :answers that were found."
  [{:keys [cache-dir provider model]}]
  (b/scenario
   [{:wait-on #{:solon/cache-lookup}}
    (fn [{:keys [event state]}]
      (let [{:keys [cache-dir replies]} state
            rule (:rule event)
            cached (into {}
                         (keep (fn [[q-id k]]
                                 (when-let [answer (read-entry cache-dir k (get-in rule [:questions q-id]))]
                                   [q-id answer])))
                         (event-question-keys event state))]
        {:bid {:wait-on #{:solon/cache-lookup}
               :bthreads {[::lookup-resp replies]
                          (single-bid/make-single-bid-bthread
                           {:request #{(engine-cache/lookup-response (:unit-id event) rule cached)}})}}
         :state (update state :replies inc)
         :next-step :current}))]
   {:initial-state {:cache-dir cache-dir
                    :provider provider
                    :model model
                    :replies 0}}))

(defn make-store-bthread
  "Disk-backed :solon/cache-store bthread persisting each answer by its
   question's SHA-256 content key."
  [{:keys [cache-dir provider model]}]
  (b/scenario
   [{:wait-on #{:solon/cache-store}}
    (fn [{:keys [event state]}]
      (let [{:keys [cache-dir provider model]} state
            rule (:rule event)]
        (doseq [[q-id k] (event-question-keys event state)
                :let [answer (get (:answers event) q-id)]
                :when answer]
          (write-entry! cache-dir {:key k
                                   :provider provider
                                   :model (or (:model rule) model)
                                   :target (:target event)
                                   :question (get-in rule [:questions q-id])
                                   :answer answer})))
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
