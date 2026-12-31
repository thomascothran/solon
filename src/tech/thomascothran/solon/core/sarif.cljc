(ns tech.thomascothran.solon.core.sarif
  "Pure mapping from canonical Solon report data to a SARIF 2.1.0 log, shaped so
   GitHub code scanning can show the findings."
  (:require [clojure.string :as str]))

(def schema-uri "https://json.schemastore.org/sarif-2.1.0.json")

(def ^:private max-description-length
  "GitHub's limit for shortDescription and fullDescription."
  1024)

(defn- id-str
  "Render an identifier without a keyword's leading colon."
  [x]
  (if (keyword? x)
    (subs (str x) 1)
    (str x)))

(defn- level
  [severity]
  (if (= :fail severity) "error" "warning"))

(defn- truncate
  [s n]
  (if (> (count s) n)
    (str (subs s 0 (dec n)) "…")
    s))

;; ---------------------------------------------------------------------------
;; Rules
;; ---------------------------------------------------------------------------

(defn- default-severity
  [{:keys [severity questions verdict]}]
  (cond
    severity severity
    (some :fail (cons verdict (vals questions))) :fail
    :else :warn))

(defn- rule-descriptor
  [{:keys [id message questions check] :as rule}]
  (let [asks (keep :ask (map val (sort-by (comp str key) questions)))
        summary (or message
                    (when (= 1 (count asks)) (first asks))
                    (id-str id))
        help (str/join "\n" (cond-> [summary]
                              (:type check) (conj (str "Check: " (id-str (:type check))))
                              (seq asks) (into (comp (remove #{summary})
                                                     (map #(str "Question: " %)))
                                               asks)))]
    {:id (id-str id)
     :shortDescription {:text (truncate summary max-description-length)}
     :fullDescription {:text (truncate help max-description-length)}
     :help {:text help}
     :defaultConfiguration {:level (level (default-severity rule))}}))

(defn- all-rules
  "Configured rules, then any rule only named by a finding or error (plugins can
   emit their own rule ids)."
  [configured findings errors]
  (let [known (set (map :id configured))]
    (into (vec configured)
          (comp (keep :rule-id)
                (remove known)
                (distinct)
                (map (fn [id] {:id id :severity :fail})))
          (concat findings errors))))

;; ---------------------------------------------------------------------------
;; Locations
;; ---------------------------------------------------------------------------

(defn- encode-segment
  [s]
  #?(:clj (str/replace (java.net.URLEncoder/encode ^String s "UTF-8") "+" "%20")
     :cljs (js/encodeURIComponent s)))

(defn- path->uri
  [path-prefix path]
  (->> (str/split (str path-prefix path) #"/")
       (map encode-segment)
       (str/join "/")))

(defn- region
  "SARIF regions, like Solon locations, are 1-based with an exclusive end column.
   A whole-file target points at line 1, because GitHub requires a start line."
  [{:keys [line col end-line end-col]}]
  (if-not (integer? line)
    {:startLine 1}
    (let [end? (and (integer? end-line) (>= end-line line))]
      (cond-> {:startLine line}
        (integer? col) (assoc :startColumn col)
        end? (assoc :endLine end-line)
        (and end? (integer? col) (integer? end-col)
             (or (> end-line line) (>= end-col col)))
        (assoc :endColumn end-col)))))

(defn- sarif-location
  [path-prefix {:keys [path symbol location]}]
  (cond-> {:physicalLocation {:artifactLocation {:uri (path->uri path-prefix path)
                                                 :uriBaseId "%SRCROOT%"}
                              :region (region location)}}
    symbol (assoc :logicalLocations [{:fullyQualifiedName (str symbol)}])))

(defn- code-flow
  [path-prefix trace-steps]
  {:threadFlows
   [{:locations (mapv (fn [{:keys [label] :as step}]
                        {:location (assoc (sarif-location path-prefix step)
                                          :message {:text label})})
                      trace-steps)}]})

;; ---------------------------------------------------------------------------
;; Results and notifications
;; ---------------------------------------------------------------------------

(defn- fingerprint-basis
  "What makes a finding the same finding in a later run. Leaves out line numbers,
   messages, and model scores, which change without the problem changing."
  [{:keys [rule-id question-id check-type target evidence leaf]}]
  (pr-str [rule-id question-id check-type (:path target) (some-> (:symbol target) str)
           (when (map? evidence) (sort-by first (map (fn [[k v]] [(str k) (str v)]) evidence)))
           (:node-id leaf)]))

(defn- digest
  [s]
  #?(:clj (str (java.util.UUID/nameUUIDFromBytes (.getBytes ^String s "UTF-8")))
     :cljs (str (hash s))))

(defn- fingerprints
  "One fingerprint per finding. Findings that are otherwise alike are numbered in
   report order."
  [findings]
  (->> findings
       (reduce (fn [[seen out] finding]
                 (let [basis (fingerprint-basis finding)
                       n (inc (get seen basis 0))]
                   [(assoc seen basis n) (conj out (str (digest basis) ":" n))]))
               [{} []])
       second))

(defn- result
  [path-prefix rule-index
   {:keys [rule-id question-id check-type severity message target trace trace-steps answer answers barrier]}
   fingerprint]
  (let [properties (cond-> {}
                     question-id (assoc :questionId question-id)
                     check-type (assoc :checkType check-type)
                     answer (assoc :answer answer)
                     (seq answers) (assoc :answers answers)
                     (seq trace) (assoc :trace trace)
                     barrier (assoc :barrier barrier))]
    (cond-> {:ruleId (id-str rule-id)
             :ruleIndex (get rule-index rule-id)
             :level (level severity)
             :message {:text (if (str/blank? message) (id-str rule-id) message)}
             ;; GitHub matches alerts between runs on this key alone. Without it,
             ;; the upload action hashes the source line, which is the same for
             ;; every question asked about one file.
             :partialFingerprints {:primaryLocationLineHash fingerprint}}
      (:path target) (assoc :locations [(sarif-location path-prefix target)])
      (seq trace-steps) (assoc :codeFlows [(code-flow path-prefix trace-steps)])
      (seq properties) (assoc :properties properties))))

(defn- notification
  [path-prefix rule-index {:keys [type rule-id message target]}]
  (cond-> {:level "error"
           :descriptor {:id (id-str (or type :solon/error))}
           :message {:text (if (str/blank? message) "Evaluation failed closed." message)}}
    rule-id (assoc :associatedRule {:id (id-str rule-id) :index (get rule-index rule-id)})
    (:path target) (assoc :locations [(sarif-location path-prefix target)])))

(defn sarif-log
  "Build a SARIF 2.1.0 log from ordered REPORT-DATA (see report/report-data).

   Errors are not problems in the code, so they become tool notifications and
   mark the run unsuccessful instead of appearing as results.

   Options:
   - :config       resolved config, whose rules are described in the log
   - :path-prefix  path from the repository root to the Solon root, ending in /"
  [{:keys [verdict exit-code strict? counts findings errors git-scope]}
   {:keys [config path-prefix]}]
  (let [rules (all-rules (:rules config) findings errors)
        rule-index (into {} (map-indexed (fn [i rule] [(:id rule) i])) rules)]
    {:$schema schema-uri
     :version "2.1.0"
     :runs [{:tool {:driver {:name "Solon"
                             :informationUri "https://github.com/thomascothran/solon"
                             :rules (mapv rule-descriptor rules)}}
             :columnKind "utf16CodeUnits"
             :invocations [(cond-> {:executionSuccessful (empty? errors)
                                    :toolExecutionNotifications
                                    (mapv #(notification path-prefix rule-index %) errors)}
                             exit-code (assoc :exitCode exit-code))]
             :results (mapv #(result path-prefix rule-index %1 %2)
                            findings (fingerprints findings))
             :properties (cond-> {:verdict verdict :strict strict? :counts counts}
                           git-scope (assoc :gitScope git-scope))}]}))
