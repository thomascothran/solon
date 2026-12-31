(ns tech.thomascothran.solon.api
  "Embeddable Babashka/Clojure library entrypoint for Solon.

   Primary functions:
   - load-config        Load and resolve a solon.json or solon.edn config file
   - resolve-config     Validate and resolve an in-memory config map
   - config-json-schema Return the JSON Schema map (or string via config/json-schema-string) for solon.json
   - format-report      Render a policy-result as :terminal, :markdown, :edn, :json, or :sarif
   - evaluate!          Run a single ad-hoc typed decision evaluation with fail-closed budget & schema validation
   - check!             Run Solon against a project root and return structured results"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.ai.provider :as ai-provider]
            [tech.thomascothran.solon.cache.fs :as cache-fs]
            [tech.thomascothran.solon.context :as context]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.core.config.includes :as includes]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine :as engine]
            [tech.thomascothran.solon.core.facts :as facts]
            [tech.thomascothran.solon.core.report :as report]
            [tech.thomascothran.solon.core.rules :as rules]
            [tech.thomascothran.solon.core.selector :as selector]
            [tech.thomascothran.solon.extractor.registry :as extractor-registry]
            [tech.thomascothran.solon.host.credentials :as creds]
            [tech.thomascothran.solon.host.fs :as host-fs]
            [tech.thomascothran.solon.host.git :as host-git]
            [tech.thomascothran.solon.provider.mock :as mock]))

(def default-openrouter-model "typesafe/jev-1.16")
(def default-typesafe-model "jev-1.16.0")
(def default-timeout-ms 30000)

(defn config-json-schema
  "Return the Draft 2020-12 JSON Schema map for solon.json."
  []
  (config/json-schema))

(defn- discover-config-path
  "Discover default config path in ROOT-DIR checking solon.json and solon.edn.
   Fails closed with :solon/invalid-config if both exist or neither exists."
  [root-dir]
  (let [json-path (str (fs/path root-dir "solon.json"))
        edn-path  (str (fs/path root-dir "solon.edn"))
        has-json? (fs/regular-file? json-path)
        has-edn?  (fs/regular-file? edn-path)]
    (cond
      (and has-json? has-edn?)
      (throw (ex-info (str "Ambiguous Solon configuration in " root-dir
                           ": both solon.json and solon.edn exist. "
                           "Pass --config / :config explicitly or remove one.")
                      {:type :solon/invalid-config
                       :reason :ambiguous-config
                       :root root-dir
                       :candidates [json-path edn-path]}))

      has-json? json-path
      has-edn?  edn-path

      :else
      (throw (ex-info (str "Config file not found in " root-dir
                           ": expected solon.json or solon.edn")
                      {:type :solon/invalid-config
                       :root root-dir
                       :candidates [json-path edn-path]})))))

(defn- throw-invalid-config-arg!
  [message value]
  (throw (ex-info (str message " (got " (pr-str value) ")")
                  {:type :solon/invalid-config
                   :config value})))

(defn- include-paths
  "Expand PATTERNS, the :include-configs of the config at TOP-PATH (nil for a config
   map), to repo-relative paths. Each file is listed once. A glob skips ignored files
   and the top-level config, and must match at least one other file."
  [root ignore patterns top-path]
  (let [canonical #(str (fs/canonicalize %))
        top (some-> top-path canonical)
        paths-delay (delay
                      (->> (host-fs/discover-files
                            {:root root
                             ;; resolve-config reports a malformed :ignore.
                             :ignore (when (sequential? ignore) (filter string? ignore))})
                           (remove #(= top (canonical (fs/path root %))))))
        expand (fn [pattern]
                 (if-not (re-find #"[*?]" pattern)
                   [pattern]
                   (or (seq (selector/select-files [pattern] @paths-delay))
                       (throw (ex-info (str ":include-configs " (pr-str pattern)
                                            " matched no config files")
                                       {:type :solon/invalid-config
                                        :pattern pattern
                                        :root (str root)})))))]
    (->> (mapcat expand patterns)
         (reduce (fn [[seen paths] path]
                   (let [id (canonical (fs/path root path))]
                     (if (contains? seen id)
                       [seen paths]
                       [(conj seen id) (conj paths path)])))
                 [#{} []])
         second)))

(defn- load-include
  "Read the included config at repo-relative PATH and prepare it for merging.
   Every failure is a config error that names PATH."
  [root path]
  (let [content (host-fs/read-safe-file root path {:error-type :solon/invalid-config
                                                   :label "Included config"})
        fmt (or (config/config-format-for-path path)
                (throw (ex-info (str "Unsupported config file extension for included config "
                                     path " (expected .json or .edn)")
                                {:type :solon/invalid-config
                                 :config-path path})))
        raw (try
              (config/read-config-string content fmt)
              (catch clojure.lang.ExceptionInfo e
                (throw (ex-info (str path ": " (ex-message e))
                                (assoc (ex-data e) :config-path path)
                                e))))]
    (includes/prepare path raw)))

(defn- resolve-with-includes
  "Resolve RAW-CONFIG after reading the files its :include-configs names under ROOT.
   TOP-PATH is the file RAW-CONFIG came from, or nil."
  [raw-config root top-path]
  (let [patterns (config/include-patterns raw-config)]
    (if (empty? patterns)
      (config/resolve-config raw-config)
      (config/resolve-config
       raw-config
       (mapv #(load-include root %)
             (include-paths root (:ignore raw-config) patterns top-path))))))

(defn resolve-config
  "Validate and resolve an in-memory Solon config map. Files named by its
   :include-configs are found relative to :root (default \".\"), and merged in."
  ([raw-config] (resolve-config raw-config {}))
  ([raw-config {:keys [root]}]
   (resolve-with-includes raw-config (or root ".") nil)))

(defn load-config
  "Load, validate, and resolve solon.json or solon.edn from PATH or {:root :config}.
   Files named by its :include-configs are found relative to :root (default \".\"),
   and merged in.
   When an explicit path is given, dispatches by extension (.json or .edn).
   When omitted, discovers <root>/solon.json or <root>/solon.edn and fails closed
   if both exist."
  [path-or-opts]
  (let [root (or (when (map? path-or-opts) (:root path-or-opts)) ".")
        explicit-path (cond
                        (string? path-or-opts) path-or-opts
                        (map? path-or-opts)    (:config path-or-opts)
                        (nil? path-or-opts)    nil
                        :else (throw-invalid-config-arg!
                               "load-config expects a path string or an options map"
                               path-or-opts))
        config-path (if (some? explicit-path)
                      (do
                        (when-not (string? explicit-path)
                          (throw-invalid-config-arg! ":config must be a path string" explicit-path))
                        (when-not (fs/regular-file? explicit-path)
                          (throw (ex-info (str "Config file not found: " explicit-path)
                                          {:type :solon/invalid-config
                                           :config-path explicit-path})))
                        explicit-path)
                      (discover-config-path root))
        fmt (config/config-format-for-path config-path)]
    (when-not fmt
      (throw (ex-info (str "Unsupported config file extension for " config-path
                           " (expected .json or .edn)")
                      {:type :solon/invalid-config
                       :config-path config-path})))
    (resolve-with-includes (config/read-config-string (slurp config-path) fmt)
                           root
                           config-path)))

(defn format-report
  "Format POLICY-RESULT using FMT (:terminal, :markdown, :edn, :json)."
  ([fmt policy-result] (report/format-report fmt policy-result))
  ([fmt policy-result opts] (report/format-report fmt policy-result opts)))

(defn- normalize-provider-type
  [prov-type]
  (case prov-type
    (:openrouter :openrouter-decisions) :openrouter-decisions
    (:typesafe :typesafe-decisions)     :typesafe-decisions
    (:mock :solon/mock)                 :solon/mock
    (throw (ex-info (str "Unsupported provider type: " prov-type)
                    {:type :solon/invalid-config}))))

(defn build-ai-setup
  "Build {:provider :model :ai-config :budget-fn} from a resolved config and options."
  [resolved-config {:keys [provider model api-key mock-responses dry-run? http-post-fn]}]
  (let [cfg-prov (:provider resolved-config)
        inferred-prov (or provider
                          (when (some? mock-responses) :mock)
                          (:type cfg-prov)
                          :openrouter)
        prov-key (normalize-provider-type inferred-prov)
        max-bytes (or (:max-bytes cfg-prov) decisions/default-max-bytes)
        max-chars (:max-chars cfg-prov)]
    (case prov-key
      (:openrouter-decisions :typesafe-decisions)
      (let [default-model (if (= prov-key :typesafe-decisions)
                            default-typesafe-model
                            default-openrouter-model)
            ;; Providers name models differently, so a model configured for
            ;; one provider is not used when an option selects another.
            cfg-model (when (or (nil? (:type cfg-prov))
                                (= prov-key (normalize-provider-type (:type cfg-prov))))
                        (:model cfg-prov))
            effective-model (or model cfg-model default-model)
            resolved-key (if http-post-fn
                           (or api-key (:api-key cfg-prov) "test-key")
                           (creds/resolve-api-key prov-key (cond-> cfg-prov
                                                             api-key (assoc :api-key api-key))))
            url (or (:url cfg-prov) (:endpoint cfg-prov))
            timeout-ms (or (:timeout-ms cfg-prov) default-timeout-ms)]
        (when (and (not dry-run?) (nil? resolved-key))
          (throw (ex-info (if (= prov-key :typesafe-decisions)
                            "TypeSafe API key missing: set TYPESAFE_API_KEY or pass :api-key"
                            "OpenRouter API key missing: set OPENROUTER_API_KEY or pass :api-key")
                          {:type :solon/missing-credentials})))
        {:provider prov-key
         :model effective-model
         :ai-config {:provider prov-key
                     :provider-options (cond-> {:model effective-model
                                                :timeout-ms timeout-ms}
                                         resolved-key (assoc :api-key resolved-key)
                                         url (assoc :url url)
                                         (:headers cfg-prov) (assoc :headers (:headers cfg-prov))
                                         (:extra-body cfg-prov) (assoc :extra-body (:extra-body cfg-prov))
                                         http-post-fn (assoc :post! http-post-fn))}
         :budget-fn #(decisions/check-budget % {:model effective-model
                                                :max-bytes max-bytes
                                                :max-chars max-chars})})

      :solon/mock
      (let [effective-model (or model (:model cfg-prov) "mock/decision-model")
            responses (cond
                        (map? mock-responses) mock-responses
                        (fn? mock-responses) mock-responses
                        (string? mock-responses)
                        (do
                          (when-not (fs/regular-file? mock-responses)
                            (throw (ex-info (str "Mock responses file not found: " mock-responses)
                                            {:type :solon/invalid-config})))
                          (edn/read-string (slurp mock-responses)))
                        :else nil)]
        {:provider :solon/mock
         :model effective-model
         :ai-config (mock/make-mock-ai-config {:model effective-model
                                               :responses responses})
         :budget-fn #(decisions/check-budget % {:model effective-model
                                                :max-bytes max-bytes
                                                :max-chars max-chars})}))))

(defn- resolve-cache-bthread
  [resolved-config {:keys [root cache? cache-dir cache-bthread http-post-fn]} prov-key effective-model]
  (cond
    cache-bthread
    cache-bthread

    :else
    (let [cfg-cache (:cache resolved-config)
          explicit-enabled? (cond
                              (some? cache?) (boolean cache?)
                              (some? (:enabled cfg-cache)) (boolean (:enabled cfg-cache))
                              :else nil)
          has-explicit-dir? (boolean (or cache-dir (:dir cfg-cache)))
          default-enabled? (cond
                             has-explicit-dir? true
                             (= prov-key :solon/mock) false
                             (some? http-post-fn) false
                             :else true)
          enabled? (if (some? explicit-enabled?) explicit-enabled? default-enabled?)]
      (when enabled?
        (let [dir (or cache-dir
                      (when-let [cfg-dir (:dir cfg-cache)]
                        (if (fs/absolute? cfg-dir)
                          cfg-dir
                          (str (fs/path root cfg-dir))))
                      (str (fs/path root ".solon-cache")))]
          (cache-fs/make-fs-cache-bthread {:cache-dir dir
                                           :provider prov-key
                                           :model effective-model}))))))

(defn- normalize-ad-hoc-mock-responses
  [mock-responses questions]
  (if (and (map? mock-responses)
           (map? questions)
           (not (contains? mock-responses :default))
           (some #(contains? questions %) (keys mock-responses)))
    {:default mock-responses}
    mock-responses))

(defn evaluate!
  "Run a single ad-hoc typed decision evaluation against OpenRouter, TypeSafe
   Decisions, or :solon/mock with pre-flight fail-closed budget checking, Malli
   response validation, and canonical answer normalization (1-based :score with
   0-based :raw-score preserved).

   Options:
   - :state          arbitrary structured state (map or string) passed to the model
   - :questions      map of {q-id {:type :noul|:choice|:score :ask/:instructions ...}}
   - :target         optional target map {:path ... :scope ...} (wraps :state when set)
   - :context        optional context map attached to :state
   - :rule-id        optional rule identifier for error metadata / mock lookup
   - :provider       :openrouter | :openrouter-decisions | :typesafe | :typesafe-decisions | :mock
   - :model          model ID override string
   - :api-key        explicit API key override
   - :url / :endpoint optional provider endpoint override
   - :timeout-ms     request timeout in ms (default 30000)
   - :max-bytes      UTF-8 transport payload byte limit (default 512000)
   - :max-chars      optional serialized :state character limit
   - :headers        optional extra HTTP headers
   - :extra-body     optional extra request body fields
   - :mock-responses map ({q-id ans} or {:default {q-id ans}}), fn, or EDN file path
   - :ai-config      direct pavlov-ai config override
   - :budget-fn      custom pre-flight budget guard
   - :http-post-fn   Hato-shaped HTTP stub passed as :post! to pavlov-ai

   Returns {:provider :model :answers}."
  [{:keys [state questions target context rule-id ai-config budget-fn mock-responses] :as opts}]
  (let [req (cond-> {:state state
                     :questions questions}
              target (assoc :target target)
              (some? context) (assoc :context context))
        provider-cfg (select-keys opts [:url :endpoint :timeout-ms
                                        :max-bytes :max-chars :headers :extra-body])
        setup (when-not ai-config
                (build-ai-setup {:provider provider-cfg}
                                (cond-> opts
                                  (some? mock-responses)
                                  (assoc :mock-responses
                                         (normalize-ad-hoc-mock-responses mock-responses questions)))))
        eff-ai-config (or ai-config (:ai-config setup))
        eff-provider (or (:provider setup) (:provider eff-ai-config) :custom)
        eff-model (or (:model setup) (get-in eff-ai-config [:provider-options :model]))
        eff-budget-fn (or budget-fn (:budget-fn setup) decisions/check-budget)
        budget (eff-budget-fn req)]
    (when-not (:ok? budget)
      (let [err (cond-> (:error budget)
                  rule-id (assoc :rule-id rule-id)
                  target (assoc :target target))]
        (throw (ex-info (or (:message err) "Input exceeds context budget") err))))
    (let [input (decisions/build-input req)
          schema (decisions/build-answer-schema {:questions questions})
          provider-opts (cond-> (:provider-options eff-ai-config)
                          rule-id (assoc :solon/rule-id rule-id)
                          target (assoc :solon/target target))
          result (ai/call! {:provider (:provider eff-ai-config)
                            :provider-options provider-opts
                            :input input
                            :schema schema})]
      (if (ai-provider/anomaly? result)
        (let [err (decisions/anomaly->error rule-id target result)]
          (throw (ex-info (:message err) err)))
        {:provider eff-provider
         :model eff-model
         :answers (decisions/normalize-answers {:questions questions} result)}))))

(defn- resolve-callable-ref!
  "Resolve a qualified Clojure symbol (via requiring-resolve) or function into a callable fn.
   Fails closed with {:type :solon/plugin-error} on resolution failure."
  [sym-or-fn kind id]
  (cond
    (fn? sym-or-fn)
    sym-or-fn

    (qualified-symbol? sym-or-fn)
    (let [resolved (try
                     (requiring-resolve sym-or-fn)
                     (catch Exception e
                       (throw (ex-info (str "Failed to resolve " kind " " (when id (str (pr-str id) " "))
                                            "symbol " sym-or-fn ": " (ex-message e))
                                       {:type :solon/plugin-error
                                        :kind kind
                                        :id id
                                        :symbol sym-or-fn}
                                       e))))]
      (when (nil? resolved)
        (throw (ex-info (str "Could not resolve " kind " " (when id (str (pr-str id) " "))
                             "symbol: " sym-or-fn)
                        {:type :solon/plugin-error
                         :kind kind
                         :id id
                         :symbol sym-or-fn})))
      (let [f @resolved]
        (when-not (ifn? f)
          (throw (ex-info (str "Resolved " kind " " sym-or-fn " is not callable")
                          {:type :solon/plugin-error
                           :kind kind
                           :id id
                           :symbol sym-or-fn})))
        f))

    :else
    (throw (ex-info (str "Invalid " kind " reference (expected qualified symbol or fn): "
                         (pr-str sym-or-fn))
                    {:type :solon/plugin-error
                     :kind kind
                     :id id}))))

(defn- resolve-plugins!
  [config-plugins extra-plugins]
  (let [all-plugins (into (vec (or config-plugins [])) (or extra-plugins []))]
    (mapv (fn [{:keys [id bthread bthread-fn await capabilities config]}]
            (when-not (keyword? id)
              (throw (ex-info (str "Plugin requires a keyword :id: " (pr-str id))
                              {:type :solon/plugin-error})))
            (let [f (resolve-callable-ref! (or bthread-fn bthread) "plugin" id)]
              (cond-> {:id id
                       :bthread-fn f
                       :await (boolean await)}
                (seq capabilities) (assoc :capabilities (set capabilities))
                (some? config)     (assoc :config config))))
          all-plugins)))

(defn- resolve-policy!
  [resolved-config policy-fn policy-config]
  (let [cfg-policy (:policy resolved-config)
        eff-fn (cond
                 (some? policy-fn) (resolve-callable-ref! policy-fn "policy router" :policy)
                 (some? (:router cfg-policy)) (resolve-callable-ref! (:router cfg-policy) "policy router" :policy)
                 :else nil)
        eff-cfg (if (some? policy-config)
                  policy-config
                  (:config cfg-policy))]
    {:policy-fn eff-fn
     :policy-config eff-cfg}))

(defn- code-context-error
  "Load the namespace of a namespaced context :type unless it already has a method.
   Return a message when the type still has none, else nil."
  [label {:keys [type]}]
  (let [ns-sym (some-> (namespace type) symbol)
        method? #(some? (get-method context/build-context type))
        load-error (when (and ns-sym (not (method?)))
                     (try
                       (require ns-sym)
                       nil
                       (catch Throwable e
                         (str label " :type " type ": could not load namespace " ns-sym
                              ": " (or (ex-message e) (str e))))))]
    (cond
      load-error load-error
      (not (method?)) (str label " :type " type " has no "
                           "tech.thomascothran.solon.context/build-context method"))))

(defn- load-code-contexts!
  "Load the methods for every code context in RESOLVED-CONFIG, or throw
   :solon/invalid-config naming each context whose method is missing."
  [{:keys [contexts rules]}]
  (let [declared (concat (for [[id spec] contexts]
                           [(str ":contexts " id) spec])
                         (for [rule rules
                               [id spec] (:context rule)
                               :when (not (some #{spec} (vals contexts)))]
                           [(str "Rule " (:id rule) " :context " id) spec]))
        errors (into []
                     (keep (fn [[label spec]]
                             (when (config/code-context? spec)
                               (code-context-error label spec))))
                     declared)]
    (when (seq errors)
      (throw (ex-info (str "Invalid Solon configuration:\n- " (str/join "\n- " errors))
                      {:type :solon/invalid-config
                       :errors errors})))))

(defn- rules-need-model?
  [resolved-config]
  (boolean (some #(not (rules/deterministic-rule? %)) (:rules resolved-config))))

(defn check!
  "Execute Solon against a target codebase and return:
   {:verdict :pass|:warn|:fail
    :exit-code 0|1
    :format :terminal|:markdown|:edn|:json|:sarif
    :report <formatted-string>
    :policy-result {...}
    :config <resolved-config>}.

   Options:
   - :root           project root directory (default \".\")
   - :config         config map, path to solon.json/solon.edn, or nil (discovers <root>/solon.json or <root>/solon.edn)
   - :provider       :openrouter | :openrouter-decisions | :typesafe | :typesafe-decisions | :mock
   - :model          model ID override string
   - :api-key        explicit API key override
   - :mock-responses map, fn, or EDN file path (implies :mock when :provider omitted)
   - :format         :terminal (default) | :markdown | :edn | :json | :sarif
   - :strict?        treat :warn as exit code 1 (default false)
   - :dry-run?       match rules/files without touching cache or models (default false)
   - :commit         evaluate non-deleted files touched by a single Git commit ref
   - :diff           evaluate files in a Git range (<A..B> / <A...B>) or working diff vs <ref>
   - :base           evaluate PR diff (<ref>...HEAD); combine with :working? true for branch + WIP
   - :working?       evaluate uncommitted working-tree changes (+ untracked non-ignored files)
   - :staged?        evaluate staged changes in the Git index
   - :files          evaluate only these files: path strings, absolute or relative to :root.
                     Not combinable with the Git options above or :extract-fn
   - :cache?         enable/disable disk cache (default true for live runs; false for mock/stub unless :cache-dir set)
   - :cache-dir      disk cache directory (default <root>/.solon-cache)
   - :cache-bthread  custom Pavlov cache bthread (overrides disk cache)
   - :extract-fn     custom fact extractor (default host.fs/extract-file-facts)
   - :ai-config      direct pavlov-ai config override
   - :ai-handler     direct pavlov.io handler override for :solon/evaluate-model
   - :budget-fn      custom pre-flight budget guard
   - :http-post-fn   Hato-shaped HTTP stub passed as :post! to pavlov-ai
   - :kondo-runner   optional custom clj-kondo runner fn
   - :kondo-bin      optional clj-kondo executable path
   - :ts-runner      optional custom JS/TS extractor runner fn
   - :node-bin       optional Node executable path for JS/TS extraction (default \"node\")
   - :ts-module-path optional explicit path to the typescript npm package
   - :java-runner    optional custom Java extractor runner fn
   - :java-bin       optional Java executable path for Java extraction (default SOLON_JAVA_BIN or \"java\")
   - :extractor-opts optional generic map of options forwarded to language extractors
   - :extractors     optional map of {lang-id extractor-fn} merged over default extractors
   - :kill-after     timeout ms (default 120000)"
  ([] (check! {}))
  ([{:keys [root config format dry-run? strict? files extract-fn ai-config ai-handler
            budget-fn kill-after kondo-runner kondo-bin ts-runner node-bin ts-module-path
            java-runner java-bin extractor-opts extractors plugins policy-fn policy-config]
     :or {root "."
          format :terminal
          dry-run? false
          strict? false
          kill-after 120000}
     :as opts}]
   (let [fmt (keyword format)
         formatter (report/formatter-for fmt)
         format-fn (if (= :sarif fmt)
                     ;; SARIF readers resolve paths from the repository root.
                     (fn [policy-result report-opts]
                       (formatter policy-result
                                  (assoc report-opts :path-prefix (host-git/repo-path-prefix root))))
                     formatter)
         git-scope-spec (host-git/parse-scope-opts opts)]
     (when (and git-scope-spec extract-fn)
       (throw (ex-info "Cannot combine Git scope options with a custom :extract-fn"
                       {:type :solon/invalid-config})))
     (when (and (some? files) extract-fn)
       (throw (ex-info "Cannot combine :files with a custom :extract-fn"
                       {:type :solon/invalid-config})))
     (when (and (nil? extract-fn) (not (fs/directory? root)))
       (throw (ex-info (str "Target root directory does not exist: " root)
                       {:type :solon/invalid-config
                        :root root})))
     (let [resolved (cond
                      (map? config) (resolve-with-includes config root nil)
                      (string? config) (load-config {:root root :config config})
                      (nil? config) (load-config {:root root})
                      :else (throw-invalid-config-arg!
                             ":config must be a config map, a path string, or nil" config))
           _ (load-code-contexts! resolved)
           resolved-plugins (resolve-plugins! (:plugins resolved) plugins)
           {eff-policy-fn :policy-fn eff-policy-cfg :policy-config}
           (resolve-policy! resolved policy-fn policy-config)
           context-specs (config/required-context-specs resolved)
           capabilities (reduce (fn [acc p]
                                  (if (seq (:capabilities p))
                                    (into acc (:capabilities p))
                                    acc))
                                (facts/required-capabilities resolved)
                                resolved-plugins)
           needs-graph? (facts/graph-capabilities? capabilities)
           git-extracted (when git-scope-spec
                           (host-git/extract-git-file-facts {:root root
                                                             :ignore (:ignore resolved)
                                                             :scope git-scope-spec
                                                             :context-specs context-specs
                                                             :load-graph-context? needs-graph?}))
           fs-opts {:root root
                    :ignore (:ignore resolved)
                    :context-specs context-specs}
           extracted (cond
                       extract-fn    nil
                       git-extracted git-extracted
                       (some? files) (host-fs/extract-named-file-facts
                                      (assoc fs-opts
                                             :files files
                                             :load-graph-context? needs-graph?
                                             :analyze-code? (facts/code-capabilities? capabilities)))
                       :else         (host-fs/extract-facts fs-opts))
           base-extracted (when extracted
                            (select-keys extracted [:files :contexts :changed-lines :all-files]))
           code-facts (when (and base-extracted
                                 (facts/code-capabilities? capabilities))
                        (let [source-files (or (:all-files base-extracted)
                                               (:files base-extracted))
                              plugin-wants-code? (boolean
                                                  (some #(facts/code-capabilities? (:capabilities %))
                                                        resolved-plugins))]
                          (extractor-registry/extract-code-facts
                           {:rules (:rules resolved)
                            :source-files source-files
                            :include-all? (or needs-graph? plugin-wants-code?)
                            :root root
                            :snapshot-paths (:snapshot-paths extracted)
                            :config-files (or (:snapshot-configs extracted)
                                              (:ts-configs extracted))
                            :extractors extractors
                            :extractor-opts (merge extractor-opts
                                                   (into {}
                                                         (remove (comp nil? val))
                                                         {:locals? (when (contains? capabilities :clojure/locals) true)
                                                          :kondo-runner kondo-runner
                                                          :kondo-bin kondo-bin
                                                          :ts-runner ts-runner
                                                          :node-bin node-bin
                                                          :ts-module-path ts-module-path
                                                          :java-runner java-runner
                                                          :java-bin java-bin}))})))
           eff-git-scope (:git-scope git-extracted)
           eff-extract-fn (if extract-fn
                            extract-fn
                            (constantly (cond-> base-extracted
                                          (some? code-facts) (assoc :code code-facts
                                                                    :clojure code-facts))))
           needs-ai? (or (rules-need-model? resolved)
                         (some? (:provider opts))
                         (some? (:mock-responses opts))
                         (some? (:api-key opts))
                         (some? (:http-post-fn opts)))
           setup (when (and (not (or ai-config ai-handler)) needs-ai?)
                   (build-ai-setup resolved opts))
           eff-ai-config (or ai-config (:ai-config setup))
           eff-provider (or (:provider setup) (:provider eff-ai-config) :custom)
           eff-model (or (:model setup) (get-in eff-ai-config [:provider-options :model]))
           eff-budget-fn (or budget-fn (:budget-fn setup) decisions/check-budget)
           eff-cache-bthread (when (or needs-ai? (:cache-bthread opts))
                               (resolve-cache-bthread resolved
                                                      (assoc opts :root root)
                                                      eff-provider
                                                      eff-model))
           result (engine/run! (cond-> {:config resolved
                                        :root root
                                        :dry-run? dry-run?
                                        :strict? strict?
                                        :extract-fn eff-extract-fn
                                        :budget-fn eff-budget-fn
                                        :format-fn format-fn
                                        :kill-after kill-after}
                                 eff-git-scope     (assoc :git-scope eff-git-scope)
                                 eff-ai-config     (assoc :ai-config eff-ai-config)
                                 ai-handler        (assoc :ai-handler ai-handler)
                                 eff-cache-bthread (assoc :cache-bthread eff-cache-bthread)
                                 (seq resolved-plugins) (assoc :plugins resolved-plugins)
                                 eff-policy-fn     (assoc :policy-fn eff-policy-fn)
                                 (some? eff-policy-cfg) (assoc :policy-config eff-policy-cfg)))]
       (cond-> {:verdict (get-in result [:policy-result :verdict])
                :exit-code (get-in result [:policy-result :exit-code])
                :format fmt
                :report (:report result)
                :policy-result (:policy-result result)
                :config resolved}
         eff-git-scope (assoc :git-scope eff-git-scope))))))
