(ns tech.thomascothran.solon.core.report
  "Pure multi-format reporters (terminal, Markdown, EDN, JSON, SARIF) for Solon policy
   results and findings."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.core.sarif :as sarif]
            #?(:clj [clojure.pprint :as pprint])
            #?(:clj [tech.thomascothran.pavlov.ai.json :as json])))

(def report-schema-version 1)

(def valid-formats
  #{:terminal :markdown :edn :json :sarif})

(defn- fmt-num
  [n]
  (if (number? n)
    (let [rounded (/ #?(:clj (Math/round (* (double n) 100.0))
                        :cljs (js/Math.round (* (double n) 100.0)))
                     100.0)]
      (str rounded))
    (str n)))

(defn- format-answer
  [answer]
  (case (:type answer)
    :noul
    (str "noul=" (fmt-num (:noul answer)))

    :score
    (str "score=" (fmt-num (:score answer))
         (when (number? (:confidence answer))
           (str " (confidence=" (fmt-num (:confidence answer)) ")")))

    :choice
    (let [ch (:choice answer)
          p (get-in answer [:probabilities ch])]
      (str "choice=" ch
           " (p=" (fmt-num p)
           (when (number? (:confidence answer))
             (str ", confidence=" (fmt-num (:confidence answer))))
           ")"))

    (pr-str answer)))

(defn- format-answers-map
  [answers]
  (->> answers
       (sort-by (comp str key))
       (map (fn [[k v]] (str k " -> " (format-answer v))))
       (str/join ", ")))

(defn- format-barrier
  "The answers that kept a graph finding's path from being allowed."
  [{:keys [asked]}]
  (->> asked
       (map (fn [{:keys [label answer]}]
              (str label " -> " (if answer (format-answer answer) "no answer"))))
       (str/join ", ")))

(defn- severity-rank
  [sev]
  (case sev
    :fail 0
    :warn 1
    2))

(defn- sort-findings
  [findings]
  (vec
    (sort-by (fn [f]
               [(severity-rank (:severity f))
                (get-in f [:target :path] "")
                (get-in f [:target :location :line] 0)
                (get-in f [:target :location :col] 0)
                (get-in f [:target :symbol] "")
                (str (:rule-id f))
                (str (:question-id f))
                (str/join "->" (:trace f))
                (str (:message f))])
             findings)))

(defn- sort-errors
  [errors]
  (vec
    (sort-by (fn [e]
               [(get-in e [:target :path] "")
                (get-in e [:target :location :line] 0)
                (get-in e [:target :location :col] 0)
                (get-in e [:target :symbol] "")
                (str (:rule-id e))
                (str (:type e))])
             errors)))

(defn- sort-units
  [units]
  (vec
    (sort-by (fn [u]
               (if (map? u)
                 [(get-in u [:target :path] "")
                  (get-in u [:target :location :line] 0)
                  (get-in u [:target :location :col] 0)
                  (get-in u [:target :symbol] "")
                  (str (:rule-id u))]
                 [(str u) 0 0 "" ""]))
             units)))

(defn- format-path-location
  [target]
  (let [path (or (:path target) "<unknown>")
        {:keys [line col]} (:location target)]
    (cond
      (and (integer? line) (integer? col)) (str path ":" line ":" col)
      (integer? line) (str path ":" line)
      :else path)))

(defn- format-target-location
  [target]
  (let [path+loc (format-path-location target)
        sym (:symbol target)]
    (if (and (string? sym) (not (str/blank? sym)))
      (str path+loc " (" sym ")")
      path+loc)))

(defn- format-git-scope-label
  [{:keys [mode ref range base]}]
  (case mode
    :commit       (str "git commit " ref)
    :diff-range   (str "git diff " range)
    :diff-working (str "git diff " ref " (working tree)")
    :base         (str "git base " base)
    :base-working (str "git base " base " + working tree")
    :working      "git working tree"
    :staged       "git staged index"
    (str "git " (name (or mode :unknown)))))

(defn- format-git-scope-terminal
  [git-scope]
  (let [source (:source git-scope)
        affected (:affected-files git-scope)
        meta-parts (cond-> []
                     source (conj (str "source: " (name source)))
                     (some? affected) (conj (str "affected files: " affected)))]
    (str "Scope: " (format-git-scope-label git-scope)
         (when (seq meta-parts)
           (str " (" (str/join ", " meta-parts) ")")))))

(defn- format-git-scope-markdown
  [git-scope]
  (let [source (:source git-scope)
        affected (:affected-files git-scope)
        meta-parts (cond-> []
                     source (conj (str "source: `" (name source) "`"))
                     (some? affected) (conj (str "affected files: " affected)))]
    (str "- **Scope:** `" (format-git-scope-label git-scope) "`"
         (when (seq meta-parts)
           (str " (" (str/join ", " meta-parts) ")")))))

(defn report-data
  "Produce the canonical, deterministically ordered report data map shared by
   EDN and JSON reporters (schema version 1)."
  ([policy-result] (report-data policy-result {}))
  ([{:keys [verdict exit-code strict? counts findings errors evaluated-units skipped-units git-scope]} opts]
   (let [effective-git-scope (or git-scope (:git-scope opts))]
     (cond-> {:schema-version report-schema-version
              :verdict verdict
              :exit-code exit-code
              :strict? (boolean strict?)
              :counts {:fail (or (:fail counts) 0)
                       :warn (or (:warn counts) 0)
                       :errors (or (:errors counts) 0)
                       :evaluated (or (:evaluated counts) 0)
                       :cached (or (:cached counts) 0)
                       :skipped (or (:skipped counts) 0)}
              :findings (sort-findings findings)
              :errors (sort-errors errors)
              :evaluated-units (sort-units evaluated-units)
              :skipped-units (sort-units skipped-units)}
       effective-git-scope (assoc :git-scope effective-git-scope)))))

(defn- format-finding-id-label
  [{:keys [rule-id question-id check-type graph-rule?]}]
  (cond
    question-id (str rule-id " / " question-id)
    check-type  (str rule-id " / " check-type)
    graph-rule? (str rule-id " / :graph")
    :else       (str rule-id " / :verdict")))

(defn- format-finding-detail-terminal
  [{:keys [answer answers predicate trace evidence]}]
  (cond
    (seq trace)
    (str "Trace: " (str/join " -> " trace)
         (when (seq answers)
           (str " | Leaf answers: " (format-answers-map answers))))

    answer
    (str "Answer: " (format-answer answer) " | Gate: " (pr-str predicate))

    (seq answers)
    (str "Answers: " (format-answers-map answers) " | Gate: " (pr-str predicate))

    (map? evidence)
    (str "Evidence: " (pr-str evidence))

    (some? predicate)
    (str "Gate: " (pr-str predicate))

    :else nil))

(defn- format-finding
  [{:keys [severity target message barrier] :as finding}]
  (let [tag (str "[" (str/upper-case (name severity)) "]")
        loc (format-target-location target)
        id-label (format-finding-id-label finding)
        detail (format-finding-detail-terminal finding)]
    (cond-> (str tag " " loc " (" id-label ")\n"
                 "  " message)
      detail (str "\n  " detail)
      barrier (str "\n  Barrier question: " (format-barrier barrier)
                   " | Gate: " (pr-str (:predicate barrier))))))

(defn- format-error
  [{:keys [type target rule-id message]}]
  (let [loc (format-target-location target)]
    (str "[ERROR] " loc
         (when rule-id (str " (" rule-id ")"))
         " — " (or type :solon/error) "\n"
         "  " (or message "Evaluation failed closed."))))

(defn format-terminal
  "Render a policy-result map into a human-readable plain-text terminal report."
  ([policy-result] (format-terminal policy-result {}))
  ([{:keys [verdict strict? counts findings errors git-scope]} opts]
   (let [{:keys [fail warn evaluated cached skipped] err-cnt :errors} counts
         cached (or cached 0)
         effective-git-scope (or git-scope (:git-scope opts))
         header (str "Solon Verdict: " (str/upper-case (name verdict))
                     " (fail: " fail
                     ", warn: " warn
                     ", errors: " err-cnt
                     ", evaluated: " evaluated
                     (when (pos? cached) (str ", cached: " cached))
                     ", skipped: " skipped ")"
                     (when (and strict? (= verdict :warn))
                       " [strict: exit 1]"))
         sorted-findings (sort-findings findings)
         sorted-errors (sort-errors errors)
         sections
         (cond-> [header]
           effective-git-scope
           (conj (format-git-scope-terminal effective-git-scope))
           (seq sorted-findings)
           (-> (conj "" "Findings:")
               (into (map format-finding) sorted-findings))

           (seq sorted-errors)
           (-> (conj "" "Errors (fail-closed):")
               (into (map format-error) sorted-errors))

           (and (empty? sorted-findings) (empty? sorted-errors))
           (conj "" (if (and (zero? evaluated) (pos? skipped))
                      (str "Dry run complete: " skipped " rule/file unit(s) matched; no model calls executed.")
                      "No violations found.")))]
     (str/join "\n" sections))))

(defn- md-escape-cell
  [s]
  (-> (str s)
      (str/replace "|" "\\|")
      (str/replace #"\r?\n" " ")))

(defn- format-md-target-location
  [target]
  (let [path+loc (format-path-location target)
        sym (:symbol target)]
    (if (and (string? sym) (not (str/blank? sym)))
      (str "`" (md-escape-cell path+loc) "` (`" (md-escape-cell sym) "`)")
      (str "`" (md-escape-cell path+loc) "`"))))

(defn- format-finding-detail-md
  [{:keys [answer answers predicate trace evidence barrier]}]
  (cond
    (seq trace)
    (str "Trace: " (str/join " -> " trace)
         (when (seq answers)
           (str " (" (format-answers-map answers) ")"))
         (when barrier
           (str "; barrier question: " (format-barrier barrier)
                " (gate `" (pr-str (:predicate barrier)) "`)")))

    answer
    (str (format-answer answer) " (gate `" (pr-str predicate) "`)")

    (seq answers)
    (str (format-answers-map answers) " (gate `" (pr-str predicate) "`)")

    (map? evidence)
    (str "`" (pr-str evidence) "`")

    (some? predicate)
    (str "gate `" (pr-str predicate) "`")

    :else "—"))

(defn- format-md-finding-row
  [{:keys [severity target message] :as finding}]
  (let [sev (str "**" (str/upper-case (name severity)) "**")
        loc (format-md-target-location target)
        rule-col (str "`" (md-escape-cell (format-finding-id-label finding)) "`")
        detail (format-finding-detail-md finding)]
    (str "| " sev
         " | " loc
         " | " rule-col
         " | " (md-escape-cell message)
         " | " (md-escape-cell detail) " |")))

(defn- format-md-error-item
  [{:keys [type target rule-id message]}]
  (let [loc (format-md-target-location target)]
    (str "- **ERROR** " loc
         (when rule-id (str " (`" rule-id "`)"))
         " — `" (or type :solon/error) "`: "
         (or message "Evaluation failed closed."))))

(defn format-markdown
  "Render a policy-result map into a GitHub-Flavored Markdown report."
  ([policy-result] (format-markdown policy-result {}))
  ([{:keys [verdict strict? counts findings errors git-scope]} opts]
   (let [{:keys [fail warn evaluated cached skipped] err-cnt :errors} counts
         cached (or cached 0)
         effective-git-scope (or git-scope (:git-scope opts))
         sorted-findings (sort-findings findings)
         sorted-errors (sort-errors errors)
         heading (str "## Solon Verdict: **" (str/upper-case (name verdict)) "**"
                      (when (and strict? (= verdict :warn))
                        " *(strict: exit 1)*"))
         summary (str "- **Fail:** " fail
                      " | **Warn:** " warn
                      " | **Errors:** " err-cnt
                      " | **Evaluated:** " evaluated
                      (when (pos? cached) (str " (" cached " cached)"))
                      " | **Skipped:** " skipped)
         sections
         (cond-> [heading "" summary]
           effective-git-scope
           (conj (format-git-scope-markdown effective-git-scope))
           (seq sorted-findings)
           (-> (conj "" "### Findings" ""
                     "| Severity | File | Rule / Question | Message | Evidence |"
                     "| --- | --- | --- | --- | --- |")
               (into (map format-md-finding-row) sorted-findings))

           (seq sorted-errors)
           (-> (conj "" "### Errors (fail-closed)" "")
               (into (map format-md-error-item) sorted-errors))

           (and (empty? sorted-findings) (empty? sorted-errors))
           (conj "" (if (and (zero? evaluated) (pos? skipped))
                      (str "_Dry run complete: " skipped " rule/file unit(s) matched; no model calls executed._")
                      "_No violations found._")))]
     (str/join "\n" sections))))

(defn format-edn
  "Render a policy-result map as pretty-printed canonical EDN."
  ([policy-result] (format-edn policy-result {}))
  ([policy-result opts]
   (let [data (report-data policy-result opts)]
     #?(:clj (str/trim-newline (with-out-str (pprint/pprint data)))
        :cljs (pr-str data)))))

(defn- json-friendly
  "Convert Clojure data into clean JSON-serializable values (preserving qualified
   keywords like :solon/context-budget-exceeded as \"solon/context-budget-exceeded\")."
  [x]
  (cond
    (keyword? x)
    (if-let [ns-part (namespace x)]
      (str ns-part "/" (name x))
      (name x))

    (map? x)
    (into {} (map (fn [[k v]] [(json-friendly k) (json-friendly v)])) x)

    (set? x)
    (mapv json-friendly (sort-by pr-str x))

    (sequential? x)
    (mapv json-friendly x)

    :else x))

(defn- write-json
  [data]
  #?(:clj (json/write-str (json-friendly data))
     :cljs (js/JSON.stringify (clj->js (json-friendly data)))))

(defn format-json
  "Render a policy-result map as a canonical JSON string."
  ([policy-result] (format-json policy-result {}))
  ([policy-result opts]
   (write-json (report-data policy-result opts))))

(defn format-sarif
  "Render a policy-result map as a SARIF 2.1.0 JSON string. OPTS may include the
   resolved :config and a :path-prefix (see sarif/sarif-log)."
  ([policy-result] (format-sarif policy-result {}))
  ([policy-result opts]
   (write-json (sarif/sarif-log (report-data policy-result opts) opts))))

(defn formatter-for
  "Return the 2-arity formatter function for FMT (one of valid-formats)."
  [fmt]
  (let [k (keyword (or fmt :terminal))]
    (case k
      :terminal format-terminal
      :markdown format-markdown
      :edn      format-edn
      :json     format-json
      :sarif    format-sarif
      (throw (ex-info (str "Unsupported report format: " fmt
                           " (expected one of :terminal, :markdown, :edn, :json, :sarif)")
                      {:type :solon/invalid-config
                       :format fmt})))))

(defn format-report
  "Format POLICY-RESULT using FMT (one of valid-formats)."
  ([fmt policy-result] (format-report fmt policy-result {}))
  ([fmt policy-result opts]
   ((formatter-for fmt) policy-result opts)))
