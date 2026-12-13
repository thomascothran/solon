(ns tech.thomascothran.solon.core.predicates
  "Pure evaluation of declarative :warn/:fail predicates for :noul, :score, :choice,
   and compound rule-level :verdict expressions. :fail always takes precedence over :warn.")

(defn compare-number
  "Evaluate a numeric comparison predicate [op threshold] against value."
  [value [op threshold]]
  (when (and (number? value) (number? threshold))
    (let [v (double value)
          t (double threshold)]
      (case op
        :>= (>= v t)
        :>  (> v t)
        :<= (<= v t)
        :<  (< v t)
        :=  (== v t)
        :!= (not (== v t))
        false))))

(defn match-choice-predicate?
  "Evaluate a :choice predicate map ({:is :not :in :p :confidence}) against a :choice answer."
  [answer pred]
  (let [chosen (:choice answer)
        chosen-prob (get-in answer [:probabilities chosen])
        conf (:confidence answer)]
    (and (if (contains? pred :is)
           (= chosen (:is pred))
           true)
         (if (contains? pred :not)
           (not= chosen (:not pred))
           true)
         (if (contains? pred :in)
           (contains? (:in pred) chosen)
           true)
         (if (contains? pred :p)
           (boolean (compare-number chosen-prob (:p pred)))
           true)
         (if (contains? pred :confidence)
           (boolean (compare-number conf (:confidence pred)))
           true))))

(defn match-score-predicate?
  "Evaluate a :score predicate (shorthand [op threshold] or map {:score :confidence})
   against a :score answer."
  [answer pred]
  (when (and answer pred)
    (cond
      (vector? pred)
      (boolean (compare-number (:score answer) pred))

      (map? pred)
      (and (if (contains? pred :score)
             (boolean (compare-number (:score answer) (:score pred)))
             true)
           (if (contains? pred :confidence)
             (boolean (compare-number (:confidence answer) (:confidence pred)))
             true))

      :else false)))

(defn match-question-predicate?
  "Evaluate an inline :warn or :fail predicate against a question's normalized answer."
  [question answer pred]
  (when (and answer pred)
    (case (:type question)
      :noul   (boolean (compare-number (:noul answer) pred))
      :score  (boolean (match-score-predicate? answer pred))
      :choice (boolean (match-choice-predicate? answer pred))
      false)))

(defn- answer-numeric-value
  [answer]
  (case (:type answer)
    :noul   (:noul answer)
    :score  (:score answer)
    :choice (get-in answer [:probabilities (:choice answer)])
    nil))

(defn eval-verdict-expr
  "Evaluate a compound :verdict expression (:and, :or, :not, numeric comparisons, :choice, :score)
   against the full answers map for a rule."
  [answers expr]
  (when (and (vector? expr) (seq expr))
    (let [op (first expr)
          args (rest expr)]
      (case op
        :and (every? #(eval-verdict-expr answers %) args)
        :or  (boolean (some #(eval-verdict-expr answers %) args))
        :not (not (eval-verdict-expr answers (first args)))
        :choice (let [[q-id choice-pred] args]
                  (boolean (match-choice-predicate? (get answers q-id) choice-pred)))
        :score  (let [[q-id score-pred] args]
                  (boolean (match-score-predicate? (get answers q-id) score-pred)))
        ;; Numeric comparison: [op :q-id threshold]
        (let [[q-id threshold] args
              ans (get answers q-id)]
          (boolean (compare-number (answer-numeric-value ans) [op threshold])))))))

(defn- default-question-message
  [rule-id q-id question]
  (str (name rule-id) "/" (name q-id) ": " (:ask question)))

(defn- default-verdict-message
  [rule-id]
  (str "Rule " (name rule-id) " verdict gate tripped."))

(defn evaluate-rule
  "Evaluate all inline question predicates and optional compound :verdict for a single
   (rule, target, answers) triple. Returns a vector of structured finding maps.
   :fail always takes precedence over :warn for any given question or verdict."
  [rule target answers]
  (let [rule-id (:id rule)
        inline-findings
        (reduce-kv
          (fn [acc q-id question]
            (let [answer (get answers q-id)
                  fail-pred (:fail question)
                  warn-pred (:warn question)
                  severity (cond
                             (and fail-pred (match-question-predicate? question answer fail-pred)) :fail
                             (and warn-pred (match-question-predicate? question answer warn-pred)) :warn
                             :else nil)]
              (if severity
                (conj acc
                      {:rule-id rule-id
                       :question-id q-id
                       :target target
                       :severity severity
                       :predicate (if (= severity :fail) fail-pred warn-pred)
                       :answer answer
                       :message (or (:message question)
                                    (:message rule)
                                    (default-question-message rule-id q-id question))})
                acc)))
          []
          (:questions rule))
        verdict (:verdict rule)
        verdict-severity (when verdict
                           (cond
                             (and (:fail verdict) (eval-verdict-expr answers (:fail verdict))) :fail
                             (and (:warn verdict) (eval-verdict-expr answers (:warn verdict))) :warn
                             :else nil))
        verdict-finding (when verdict-severity
                          {:rule-id rule-id
                           :question-id nil
                           :target target
                           :severity verdict-severity
                           :predicate (if (= verdict-severity :fail)
                                        (:fail verdict)
                                        (:warn verdict))
                           :answers answers
                           :message (or (:message rule)
                                        (default-verdict-message rule-id))})]
    (cond-> inline-findings
      verdict-finding (conj verdict-finding))))
