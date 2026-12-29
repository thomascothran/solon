(ns tech.thomascothran.solon.provider.mock
  "Pure deterministic :solon/mock provider registered with pavlov-ai's
   provider/call! multimethod for offline demos, tests, and CI.

   Accepts ergonomic Solon mock responses (including 1-based :score values like
   examples/basic/mock-responses.edn) and converts them into wire-shaped
   Decisions answers so they flow through the exact same Malli schema validation
   and answer normalization pipeline as live OpenRouter and TypeSafe providers."
  (:require [tech.thomascothran.pavlov.ai.provider :as ai-provider]))

(defn- default-wire-answer-for-question
  [q]
  (case (keyword (:type q))
    :noul
    {:type "noul" :noul 0.05}

    :score
    (let [criteria (:criteria q)
          n (count criteria)
          last-idx (dec n)
          probs (into {} (map (fn [i]
                                [(keyword (str i))
                                 (if (= i last-idx) 1.0 0.0)])
                              (range n)))
          legend (into {} (map-indexed (fn [i label] [(keyword (str i)) label]) criteria))]
      {:type "score"
       :score (double last-idx)
       :confidence 0.95
       :probabilities probs
       :legend legend})

    :choice
    (let [ks (vec (sort (map keyword (keys (:criteria q)))))
          first-k (first ks)
          rest-prob (/ 0.05 (max 1 (dec (count ks))))
          probs (into {} (map (fn [k] [k (if (= k first-k) 0.95 rest-prob)]) ks))]
      {:type "choice"
       :choice (name first-k)
       :probabilities probs
       :confidence 0.95})))

(defn- mock-answer->wire
  "Convert a user-authored mock answer into wire-shaped Decisions answer format."
  [q ans]
  (case (keyword (:type q))
    :noul
    {:type "noul"
     :noul (double (:noul ans))}

    :choice
    (let [criteria-ks (map keyword (keys (:criteria q)))
          chosen (keyword (:choice ans))
          probs (or (:probabilities ans)
                    (let [rest-p (/ 0.05 (max 1 (dec (count criteria-ks))))]
                      (into {} (map (fn [k] [k (if (= k chosen) 0.95 rest-p)]) criteria-ks))))]
      {:type "choice"
       :choice (name chosen)
       :probabilities (into {} (map (fn [[k v]] [(keyword k) (double v)]) probs))
       :confidence (double (or (:confidence ans) 0.95))})

    :score
    (let [criteria (:criteria q)
          n (count criteria)
          max-wire (double (dec n))
          ;; Mock fixtures author 1-based Solon scores (1..N) unless :raw-score is given.
          wire-score (if (contains? ans :raw-score)
                       (double (:raw-score ans))
                       (max 0.0 (min max-wire (- (double (:score ans)) 1.0))))
          nearest (long #?(:clj (Math/round wire-score) :cljs (js/Math.round wire-score)))
          probs (or (:probabilities ans)
                    (into {} (map (fn [i]
                                    [(keyword (str i))
                                     (if (= i nearest) 1.0 0.0)])
                                  (range n))))
          legend (or (:legend ans)
                     (into {} (map-indexed (fn [i label] [(keyword (str i)) label]) criteria)))]
      {:type "score"
       :score wire-score
       :confidence (double (or (:confidence ans) 0.95))
       :probabilities (into {} (map (fn [[k v]] [(keyword (name k)) (double v)]) probs))
       :legend (into {} (map (fn [[k v]] [(keyword (name k)) (str v)]) legend))})))

(defn- lookup-response
  [responses {:keys [rule-id target] :as ctx}]
  (let [path (:path target)
        sym (:symbol target)]
    (cond
      (fn? responses)
      (responses ctx)

      (map? responses)
      (or (when sym (get responses [rule-id path sym]))
          (when sym (get responses [rule-id sym]))
          (when sym (get responses sym))
          (get responses [rule-id path])
          (get responses path)
          (get responses rule-id)
          (get responses :default))

      :else nil)))

(defn- should-fail?
  [fail-on {:keys [rule-id target] :as ctx}]
  (let [path (:path target)
        sym (:symbol target)]
    (and fail-on
         (or (true? fail-on)
             (and (set? fail-on)
                  (or (and sym (contains? fail-on [rule-id path sym]))
                      (and sym (contains? fail-on [rule-id sym]))
                      (and sym (contains? fail-on sym))
                      (contains? fail-on [rule-id path])
                      (contains? fail-on path)
                      (contains? fail-on rule-id)))
             (and (fn? fail-on) (fail-on ctx))))))

(defn- mock-answers
  [responses {:keys [input] :as ctx}]
  (let [override (lookup-response responses ctx)]
    (reduce-kv
     (fn [acc q-id q]
       (assoc acc q-id (if-let [ov (get override q-id)]
                         (mock-answer->wire q ov)
                         (default-wire-answer-for-question q))))
     {}
     (:questions input))))

(defn- member-ctx
  "View one rule's part of a shared call as if that rule had called alone, so
   fixtures keep addressing rules and question ids rather than wire keys."
  [input {:keys [rule-id target wire-keys]}]
  {:rule-id rule-id
   :target target
   :input (assoc input :questions (update-vals wire-keys #(get (:questions input) %)))})

(defmethod ai-provider/call! :solon/mock
  [_provider {:keys [input responses fail-on calls-atom]
              :solon/keys [rule-id target members]}]
  (let [ctxs (if members
               (mapv #(member-ctx input %) members)
               [{:rule-id rule-id :target target :input input}])]
    (when calls-atom
      (swap! calls-atom conj (if members
                               {:rule-ids (mapv :rule-id members) :target target}
                               {:rule-id rule-id :target target})))
    (if (some #(should-fail? fail-on %) ctxs)
      {:cognitect.anomalies/category :cognitect.anomalies/unavailable
       :cognitect.anomalies/message "Simulated mock provider failure"
       :kind :mock-failure}
      {:data (if members
               (into {}
                     (mapcat (fn [{:keys [wire-keys]} ctx]
                               (update-keys (mock-answers responses ctx) wire-keys))
                             members ctxs))
               (mock-answers responses (first ctxs)))})))

(defn make-mock-ai-config
  "Build a pavlov-ai config map targeting the :solon/mock provider.
   Options:
   - :model      model id string (default \"mock/decision-model\")
   - :responses  map keyed by [rule-id path symbol], [rule-id symbol], symbol,
                 [rule-id path], path, rule-id, or :default -> {q-id answer},
                 or a function (fn [{:keys [rule-id target input]}] -> {q-id answer})
   - :fail-on    true, set of target/symbol/path/rule-id keys, or predicate fn
   - :calls-atom optional atom recording every model call as {:rule-id :target},
                 or {:rule-ids :target} when several rules shared the call"
  ([] (make-mock-ai-config {}))
  ([{:keys [model responses fail-on calls-atom]}]
   {:provider :solon/mock
    :provider-options (cond-> {:model (or model "mock/decision-model")}
                        (some? responses) (assoc :responses responses)
                        (some? fail-on) (assoc :fail-on fail-on)
                        (some? calls-atom) (assoc :calls-atom calls-atom))}))
