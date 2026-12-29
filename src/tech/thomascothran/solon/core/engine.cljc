(ns tech.thomascothran.solon.core.engine
  "Pavlov behavioral program wiring Solon's order-bringing pipeline from
   dedicated bthread implementation namespaces, custom Pavlov plugin bthreads,
   custom policy routers, and pavlov-ai's non-blocking pavlov.io subscriber seam."
  (:refer-clojure :exclude [run!])
  (:require [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bp]
            [tech.thomascothran.pavlov.io :as io]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.cache :as cache]
            [tech.thomascothran.solon.core.engine.extractor :as extractor]
            [tech.thomascothran.solon.core.engine.model-batch :as model-batch]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.provider :as provider]
            [tech.thomascothran.solon.core.engine.reporter :as reporter]
            [tech.thomascothran.solon.core.report :as report]))

(defn- instantiate-plugin-bthreads
  "Instantiate resolved plugin specs [{:id :bthread-fn :await :config} ...] into
   [name bthread] pairs for the bprogram. Each plugin constructor may return
   either a single Pavlov bthread or a map of {sub-id bthread}."
  [plugins ctx]
  (vec
   (mapcat
    (fn [{:keys [id bthread-fn bthread config]}]
      (let [ctor (or bthread-fn bthread)]
        (when-not (fn? ctor)
          (throw (ex-info (str "Plugin " (pr-str id) " requires a callable :bthread function")
                          {:type :solon/plugin-error
                           :plugin-id id})))
        (let [built (try
                      (ctor (assoc ctx
                                   :id id
                                   :plugin-config (or config {})))
                      (catch #?(:clj Exception :cljs :default) e
                        (throw (ex-info (str "Plugin " (pr-str id) " failed to initialize: " (ex-message e))
                                        {:type :solon/plugin-error
                                         :plugin-id id}
                                        e))))]
          (cond
            (nil? built) []
            (map? built) (mapv (fn [[k bt]] [[::plugin id k] bt]) built)
            :else [[[ ::plugin id] built]]))))
    plugins)))

(defn run!
  "Execute a complete Solon behavioral program and return
   {:policy-result ... :report ... :terminal-event ...}.

   Options:
   - :config        resolved Solon config map
   - :root          project root path
   - :dry-run?      skip cache and decision-model calls (default false)
   - :strict?       treat :warn as exit code 1 (default false)
   - :extract-fn    (fn [{:keys [root ignore]}] -> [{:path :content}] or facts map)
   - :budget-fn     pre-flight budget guard (default decisions/check-budget)
   - :ai-config     pavlov-ai config {:provider ... :provider-options ...}
   - :ai-handler    optional custom pavlov.io handler for :solon/evaluate-model
                    (overrides :ai-config when supplied)
   - :io-dispatch!  optional custom :dispatch! fn for pavlov.io/make-subscriber!
   - :cache-bthread optional cache bthread (default in-memory noop cache bthreads)
   - :plugins       optional seq of resolved plugin specs [{:id :bthread-fn :await :config}]
   - :policy-fn     optional custom policy router fn (default core.policy/route)
   - :policy-config optional config map passed to :policy-fn
   - :git-scope     optional resolved git scope metadata map
   - :format-fn     report formatter (default report/format-terminal)
   - :kill-after    timeout ms (default 120000)"
  [{:keys [config root dry-run? strict? git-scope extract-fn budget-fn
           ai-config ai-handler io-dispatch! cache-bthread plugins
           policy-fn policy-config format-fn kill-after]
    :or {dry-run? false
         strict? false
         kill-after 120000}}]
  (let [budget-fn (or budget-fn decisions/check-budget)
        handler (or ai-handler
                    (when ai-config
                      (ai/make-handler ai-config)))
        io-opts (cond-> {}
                  io-dispatch! (assoc :dispatch! io-dispatch!))
        subscribers (when handler
                      {:ai (io/make-subscriber! {:solon/evaluate-model handler} io-opts)})
        effective-plugins (or plugins
                              (when (seq (:plugins config))
                                (:plugins config))
                              [])
        expected-plugin-ids (->> effective-plugins
                                 (filter :await)
                                 (map :id)
                                 set)
        plugin-ctx (cond-> {:config config
                            :root root
                            :dry-run? dry-run?
                            :strict? strict?}
                     git-scope (assoc :git-scope git-scope))
        plugin-bthreads (instantiate-plugin-bthreads effective-plugins plugin-ctx)
        eff-policy-fn (or policy-fn
                          (when (fn? (get-in config [:policy :router]))
                            (get-in config [:policy :router])))
        eff-policy-cfg (if (some? policy-config)
                         policy-config
                         (get-in config [:policy :config]))
        bthreads (-> [[:orchestrator (orchestrator/make-run-orchestrator)]
                      [:extractor (extractor/make-extractor-bthread extract-fn)]]
                     (into (if cache-bthread
                             [[:cache cache-bthread]]
                             (cache/make-noop-cache-bthreads)))
                     (into [[:budget-check (provider/make-budget-check-bthread budget-fn)]
                            [:policy (engine-policy/make-policy-bthread eff-policy-fn eff-policy-cfg)]
                            [:reporter (reporter/make-reporter-bthread
                                        (or format-fn report/format-terminal))]])
                     (into plugin-bthreads)
                     ;; Last means lowest priority: batches close only once no
                     ;; other bthread, plugins included, can progress.
                     (conj [:model-batcher (model-batch/make-model-batcher-bthread budget-fn)]))
        terminal @(bp/execute! bthreads
                               (cond-> {:request-event (cond-> {:type :solon/run-started
                                                                :config config
                                                                :root root
                                                                :dry-run? dry-run?
                                                                :strict? strict?
                                                                :expected-plugin-ids expected-plugin-ids}
                                                         git-scope (assoc :git-scope git-scope))
                                        :terminate-on-deadlock false
                                        :kill-after kill-after}
                                 subscribers (assoc :subscribers subscribers)))]
    (when-not (= :solon/run-completed (:type terminal))
      (throw (ex-info (str "Solon engine terminated unexpectedly: " (:type terminal))
                      {:type :solon/engine-error
                       :terminal-event terminal})))
    {:policy-result (:policy-result terminal)
     :report (:report terminal)
     :terminal-event terminal}))
