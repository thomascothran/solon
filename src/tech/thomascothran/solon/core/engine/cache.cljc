(ns tech.thomascothran.solon.core.engine.cache
  "Evaluation-cache Pavlov bthreads (:solon/cache-lookup and :solon/cache-store).

   What is cached:
     The calibrated probability answer to each individual question about a
     specific decision-model state. Entries are per question, so editing one
     question leaves its siblings cached, and a miss reports the answers it did
     find under :answers so only the remaining questions are asked.

   Why it matters:
     Decision-model API calls are the slow, paid, networked step in Solon, and
     most files or functions do not change between runs. Memoizing model answers
     behind an explicit event boundary lets unchanged code skip the provider
     call and feed cached probabilities straight into deterministic predicate
     evaluation, while letting Pavlov's model checker prove that a cache hit
     never triggers a model call.

   What happens without it:
     Every run re-queries the decision model for every matched rule/target unit,
     multiplying latency and API cost linearly with codebase size, introducing
     unnecessary network failure surface on unchanged code, and forcing callers
     to wire caching ad hoc outside the bprogram where it cannot be checked or
     swapped cleanly (e.g., for disk or CI/remote caches in Milestone 1.5).

   Note: the default implementation here is an in-memory per-run atom holding
   the event seam open for tests and model checking; persistent content-hash
   storage plugs into these same events."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]))

(defn lookup-response
  "Build the addressed reply to a lookup for RULE given CACHED {q-id answer}:
   a hit when every question is answered, else a miss carrying any partial
   :answers."
  [unit-id rule cached]
  (let [q-ids (keys (:questions rule))]
    (if (and (seq q-ids) (every? #(contains? cached %) q-ids))
      {:type [:solon/cache-hit unit-id] :unit-id unit-id :answers cached}
      (cond-> {:type [:solon/cache-miss unit-id] :unit-id unit-id}
        (seq cached) (assoc :answers cached)))))

(defn- question-keys
  "Return {q-id cache-key} for a lookup or store event, or nil when its input is
   invalid (the budget check then fails the unit closed)."
  [{:keys [rule] :as event}]
  (try
    (let [{:keys [state questions]} (decisions/build-input event)]
      (update-vals questions (fn [q] [(:model rule) state q])))
    (catch #?(:clj Exception :cljs :default) _ nil)))

(defn make-lookup-bthread
  "Handle :solon/cache-lookup against an in-memory cache atom, replying with
   addressed [:solon/cache-hit unit-id] or [:solon/cache-miss unit-id]."
  [mem-atom]
  (b/scenario
   [{:wait-on #{:solon/cache-lookup}}
    (fn [{:keys [event state]}]
      (let [{:keys [mem-atom replies]} state
            entries @mem-atom
            cached (into {}
                         (keep (fn [[q-id k]]
                                 (when-let [answer (get entries k)]
                                   [q-id answer])))
                         (question-keys event))]
        {:bid {:wait-on #{:solon/cache-lookup}
               :bthreads {[::lookup-resp replies]
                          (single-bid/make-single-bid-bthread
                           {:request #{(lookup-response (:unit-id event) (:rule event) cached)}})}}
         :state (update state :replies inc)
         :next-step :current}))]
   {:initial-state {:mem-atom mem-atom
                    :replies 0}}))

(defn make-store-bthread
  "Handle :solon/cache-store by writing answers into an in-memory cache atom."
  [mem-atom]
  (b/scenario
   [{:wait-on #{:solon/cache-store}}
    (fn [{:keys [event] {:keys [mem-atom]} :state}]
      (swap! mem-atom into
             (keep (fn [[q-id k]]
                     (when-let [answer (get (:answers event) q-id)]
                       [k answer])))
             (question-keys event))
      {:bid {:wait-on #{:solon/cache-store}}
       :next-step :current})]
   {:initial-state {:mem-atom mem-atom}}))

(defn make-noop-cache-bthreads
  "Return the pair of in-memory cache bthreads (lookup + store)."
  ([] (make-noop-cache-bthreads (atom {})))
  ([mem-atom]
   [[::lookup (make-lookup-bthread mem-atom)]
    [::store  (make-store-bthread mem-atom)]]))

(defn make-noop-cache-bthread
  "Single-bthread wrapper spawning the in-memory lookup and store cache bthreads.
   Can be swapped for a disk-backed cache bthread in Milestone 1.5 without touching core orchestration."
  ([] (make-noop-cache-bthread (atom {})))
  ([mem-atom]
   (b/scenario
    [(fn [{{:keys [mem-atom]} :state}]
       {:bid {:bthreads (into {} (make-noop-cache-bthreads mem-atom))}})]
    {:initial-state {:mem-atom mem-atom}})))
