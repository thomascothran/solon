(ns tech.thomascothran.solon.core.decisions
  "Pure translation between Solon's declarative rules and pavlov-ai's native
   Decisions API providers (:openrouter-decisions, :typesafe-decisions, :solon/mock).

   What it owns:
     - Formatting a target + code content into Decisions :input {:state ... :questions ...}.
     - Pre-flight fail-closed byte/char budget checks (never truncating input).
     - Generating strict Malli answer schemas so pavlov-ai decodes and validates
       all :noul, :choice, and :score responses (including probability ranges,
       key sets, and sum-to-1 invariants).
     - Normalizing wire 0-based :score (0..N-1) into Solon's 1-based scale (1..N).
     - Mapping pavlov-ai Cognitect anomalies into structured Solon failure maps."
  (:require [clojure.string :as str]
            [tech.thomascothran.pavlov.ai.json :as json]))

(def default-max-bytes 512000)

(def max-questions-per-call 256)

(def max-batch-question-bytes
  "Most serialized question text that rules may pool into one shared call.
   Jev allows 32k tokens for the state plus any one question and 64k for the
   whole request. Any unit that fits alone therefore still fits in a batch if the
   pooled questions stay under 32k tokens; 64000 bytes is that limit at a
   conservative 2 bytes per token."
  64000)

(defn- unit-number?
  [x]
  (and (number? x)
       #?(:clj (and (not (Double/isNaN (double x)))
                    (not (Double/isInfinite (double x))))
          :cljs (js/Number.isFinite x))
       (<= 0.0 (double x) 1.0)))

(defn- probabilities-sum-to-one?
  [probs]
  (and (map? probs)
       (seq probs)
       (every? unit-number? (vals probs))
       (let [total (reduce + 0.0 (map double (vals probs)))]
         (<= (abs (- total 1.0)) 0.02))))

(defn- model-scope
  "The :scope label the model sees for TARGET. A public function is labelled
   :public-fn even when a :fn rule asks, because the label changes answers about
   visibility, and so that :fn and :public-fn rules can share a call."
  [{:keys [scope private?]}]
  (if (and (= :fn scope) (false? private?))
    :public-fn
    (or scope :file)))

(defn format-state
  "Format target metadata, source content, and optional resolved rule :context
   into the structured decision-model :state map. Intentionally omits volatile
   :location line/column fields so shifting a symbol inside a file preserves
   SHA-256 disk cache hits while findings still report exact file:line:col.
   When TARGET is nil (ad-hoc decision calls), passes STATE directly and attaches
   non-empty CONTEXT."
  [{:keys [target state context]}]
  (if target
    (let [formatted-target
          (cond-> {:path (:path target)
                   :scope (model-scope target)
                   :content state}
            (some? (:symbol target))
            (assoc :symbol (:symbol target))

            (some? (:kind target))
            (assoc :kind (:kind target))

            (seq (:arglists target))
            (assoc :arglists (vec (:arglists target)))

            (contains? target :missing-docstring?)
            (assoc :missing-docstring? (boolean (:missing-docstring? target))))]
      (cond-> {:target formatted-target}
        (seq context)
        (assoc :context context)))
    (if (seq context)
      (if (map? state)
        (assoc state :context context)
        {:state state :context context})
      state)))

(defn normalize-question
  "Convert a Solon question map (:type, :ask, :options/:levels) into a pavlov-ai
   Decisions API question map (:type, :instructions, :criteria)."
  [q]
  (let [t (keyword (:type q))
        instructions (or (:ask q) (:instructions q))]
    (when-not (contains? #{:noul :choice :score} t)
      (throw (ex-info (str "Unsupported decision question type: " (:type q))
                      {:type :solon/invalid-request
                       :question-type (:type q)})))
    (when (or (not (string? instructions)) (str/blank? instructions))
      (throw (ex-info "Decision questions require non-empty string :ask"
                      {:type :solon/invalid-request})))
    (case t
      :noul
      {:type :noul
       :instructions instructions}

      :choice
      (let [raw-opts (or (:options q) (:criteria q))
            crit (cond
                   (map? raw-opts)
                   (into {} (map (fn [[k v]] [(keyword k) (str v)]) raw-opts))

                   (sequential? raw-opts)
                   (into {} (map (fn [opt] [(keyword opt) (name (keyword opt))]) raw-opts))

                   :else nil)]
        (when (or (not (map? crit)) (< (count crit) 2) (> (count crit) 255))
          (throw (ex-info "Choice questions require 2-255 options"
                          {:type :solon/invalid-request
                           :option-count (count crit)})))
        {:type :choice
         :instructions instructions
         :criteria crit})

      :score
      (let [levels (or (:levels q) (:criteria q))]
        (when (or (not (sequential? levels)) (< (count levels) 2) (> (count levels) 10))
          (throw (ex-info "Score questions require 2-10 levels"
                          {:type :solon/invalid-request
                           :level-count (count levels)})))
        {:type :score
         :instructions instructions
         :criteria (mapv str levels)}))))

(defn build-input
  "Build the pavlov-ai Decisions :input map {:state ... :questions ...} for a unit
   or ad-hoc decision request."
  [{:keys [rule questions target state context]}]
  (let [qs (or (:questions rule) questions)]
    (when (or (not (map? qs)) (empty? qs) (> (count qs) max-questions-per-call))
      (throw (ex-info "Decision API requires 1-256 questions per call"
                      {:type :solon/invalid-request
                       :question-count (count qs)})))
    {:state (format-state {:target target :state state :context context})
     :questions (into {} (map (fn [[k q]] [k (normalize-question q)]) qs))}))

(defn- utf8-byte-length
  ^long [^String s]
  #?(:clj (alength (.getBytes s "UTF-8"))
     :cljs (.-length s)))

(defn questions-batchable?
  "True when QUESTIONS pooled from several rules are small enough for one call."
  [questions]
  (and (<= (count questions) max-questions-per-call)
       (<= (utf8-byte-length (json/write-str (update-vals questions normalize-question)))
           max-batch-question-bytes)))

(defn check-budget
  "Pre-flight fail-closed context budget check for {:rule :target :state :context}.
   Checks :max-chars (against serialized structured :state, if configured) and
   serialized UTF-8 :max-bytes (default 512000). Never truncates input."
  ([request] (check-budget request {}))
  ([request {:keys [model max-bytes max-chars]
             :or {model "typesafe/jev-1.16"
                  max-bytes default-max-bytes}}]
   (let [input (build-input request)
         state-json (json/write-str (:state input))
         char-len (count state-json)]
     (if (and max-chars (> char-len max-chars))
       {:ok? false
        :error {:type :solon/context-budget-exceeded
                :char-len char-len
                :max-chars max-chars
                :message (str "Input exceeds context budget ("
                              char-len " > " max-chars
                              " chars); failing closed without truncation.")}}
       (let [body-json (json/write-str {:model model
                                        :state (:state input)
                                        :questions (:questions input)})
             byte-len (utf8-byte-length body-json)]
         (if (and max-bytes (> byte-len max-bytes))
           {:ok? false
            :error {:type :solon/context-budget-exceeded
                    :byte-len byte-len
                    :max-bytes max-bytes
                    :message (str "Input exceeds transport budget ("
                                  byte-len " > " max-bytes
                                  " bytes); failing closed without truncation.")}}
           {:ok? true
            :char-len char-len
            :byte-len byte-len
            :max-bytes max-bytes}))))))

(defn- question-answer-schema
  [q]
  (let [unit-prob [:and number? [:fn {:error/message "probability must be in [0, 1]"} unit-number?]]]
    (case (keyword (:type q))
      :noul
      [:map
       [:type [:enum :noul]]
       [:noul unit-prob]]

      :choice
      (let [raw-opts (or (:options q) (:criteria q))
            opt-keys (cond
                       (map? raw-opts) (keys raw-opts)
                       (sequential? raw-opts) raw-opts
                       :else [])
            sorted-opts (vec (sort (map keyword opt-keys)))
            probs-map (into [:map {:closed true}] (map (fn [k] [k unit-prob]) sorted-opts))]
        [:map
         [:type [:enum :choice]]
         [:choice (into [:enum] sorted-opts)]
         [:confidence unit-prob]
         [:probabilities
          [:and
           probs-map
           [:fn {:error/message "choice probabilities must sum to 1"} probabilities-sum-to-one?]]]])

      :score
      (let [n-levels (count (or (:levels q) (:criteria q)))
            max-int (dec n-levels)
            max-wire (double max-int)
            probs-map (into [:map {:closed true}]
                            (map (fn [i] [(keyword (str i)) unit-prob]) (range n-levels)))]
        [:map
         [:type [:enum :score]]
         [:score [:or
                  [:int {:min 0 :max max-int}]
                  [:double {:min 0.0 :max max-wire}]]]
         [:confidence unit-prob]
         [:legend [:map-of :keyword :string]]
         [:probabilities
          [:and
           probs-map
           [:fn {:error/message "score probabilities must sum to 1"} probabilities-sum-to-one?]]]]))))

(defn build-answer-schema
  "Build a closed Malli schema validating every question answer for RULE."
  [rule]
  (into [:map {:closed true}]
        (map (fn [[q-id q]]
               [q-id (question-answer-schema q)]))
        (:questions rule)))

(defn normalize-answers
  "Normalize schema-validated pavlov-ai wire answers into Solon's canonical answer
   format for core/predicates. Converts wire 0-based :score (0..N-1) to Solon's
   1-based scale (1..N) while retaining :raw-score."
  [rule wire-answers]
  (reduce-kv
    (fn [acc q-id q]
      (let [a (get wire-answers q-id)]
        (assoc acc q-id
               (case (keyword (:type q))
                 :noul
                 {:type :noul
                  :noul (double (:noul a))}

                 :choice
                 {:type :choice
                  :choice (keyword (:choice a))
                  :probabilities (into {} (map (fn [[k v]] [(keyword k) (double v)])
                                               (:probabilities a)))
                  :confidence (double (:confidence a))}

                 :score
                 (let [raw (double (:score a))]
                   {:type :score
                    :score (+ 1.0 raw)
                    :raw-score raw
                    :probabilities (into {} (map (fn [[k v]] [(name k) (double v)])
                                                 (:probabilities a)))
                    :confidence (double (:confidence a))
                    :legend (into {} (map (fn [[k v]] [(name k) v])
                                          (:legend a)))})))))
    {}
    (:questions rule)))

(defn- context-budget-anomaly?
  [{:keys [status] :cognitect.anomalies/keys [message]}]
  (or (= status 413)
      (and (contains? #{400 422} status)
           (string? message)
           (boolean (re-find #"(?i)(max.?tokens.?exceeded|context.?length|token.?limit|too.?long|maximum.?context|exceeds.*limit)"
                             message)))))

(defn- anomaly-message
  [err-type {:cognitect.anomalies/keys [message]}]
  (if (= :solon/context-budget-exceeded err-type)
    (str "Input is too big for the model. Use a narrower scope such as :fn, "
         "or attach less context."
         (when message (str " Provider said: " message)))
    (or message "Decision model evaluation failed")))

(defn anomaly->error
  "Translate a pavlov-ai Cognitect anomaly into a structured Solon error map."
  [rule-id target anomaly]
  (let [kind (:kind anomaly)
        err-type (cond
                   (context-budget-anomaly? anomaly)
                   :solon/context-budget-exceeded

                   (contains? #{:schema-violation :invalid-json :malformed-response} kind)
                   :solon/invalid-response

                   :else
                   :solon/provider-error)]
    (cond-> {:type err-type
             :rule-id rule-id
             :target target
             :message (anomaly-message err-type anomaly)}
      (:cognitect.anomalies/category anomaly)
      (assoc :anomaly-category (:cognitect.anomalies/category anomaly))

      kind
      (assoc :kind kind)

      (:status anomaly)
      (assoc :status (:status anomaly)))))
