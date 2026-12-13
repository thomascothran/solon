(ns tech.thomascothran.solon.core.engine
  "Pavlov behavioral program wiring Solon's order-bringing pipeline from
   dedicated bthread implementation namespaces and pavlov-ai's non-blocking
   pavlov.io subscriber seam."
  (:refer-clojure :exclude [run!])
  (:require [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bp]
            [tech.thomascothran.pavlov.io :as io]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.cache :as cache]
            [tech.thomascothran.solon.core.engine.extractor :as extractor]
            [tech.thomascothran.solon.core.engine.orchestrator :as orchestrator]
            [tech.thomascothran.solon.core.engine.policy :as engine-policy]
            [tech.thomascothran.solon.core.engine.provider :as provider]
            [tech.thomascothran.solon.core.engine.reporter :as reporter]
            [tech.thomascothran.solon.core.report :as report]))

(defn run!
  "Execute a complete Solon behavioral program and return
   {:policy-result ... :report ... :terminal-event ...}.

   Options:
   - :config        resolved solon.edn config map
   - :root          project root path
   - :dry-run?      skip cache and decision-model calls (default false)
   - :strict?       treat :warn as exit code 1 (default false)
   - :extract-fn    (fn [{:keys [root ignore]}] -> [{:path :content}])
   - :budget-fn     pre-flight budget guard (default decisions/check-budget)
   - :ai-config     pavlov-ai config {:provider ... :provider-options ...}
   - :ai-handler    optional custom pavlov.io handler for :solon/evaluate-model
                    (overrides :ai-config when supplied)
   - :io-dispatch!  optional custom :dispatch! fn for pavlov.io/make-subscriber!
   - :cache-bthread optional cache bthread (default in-memory cache bthreads)
   - :git-scope     optional resolved git scope metadata map
   - :format-fn     report formatter (default report/format-terminal)
   - :kill-after    timeout ms (default 120000)"
  [{:keys [config root dry-run? strict? git-scope extract-fn budget-fn
           ai-config ai-handler io-dispatch! cache-bthread format-fn kill-after]
    :or {dry-run? false
         strict? false
         kill-after 120000}}]
  (let [handler (or ai-handler
                    (when ai-config
                      (ai/make-handler ai-config)))
        io-opts (cond-> {}
                  io-dispatch! (assoc :dispatch! io-dispatch!))
        subscribers (when handler
                      {:ai (io/make-subscriber! {:solon/evaluate-model handler} io-opts)})
        bthreads (-> [[:orchestrator (orchestrator/make-run-orchestrator)]
                      [:extractor (extractor/make-extractor-bthread extract-fn)]]
                     (into (if cache-bthread
                             [[:cache cache-bthread]]
                             (cache/make-noop-cache-bthreads)))
                     (into [[:budget-check (provider/make-budget-check-bthread
                                            (or budget-fn decisions/check-budget))]
                            [:policy (engine-policy/make-policy-bthread)]
                            [:reporter (reporter/make-reporter-bthread
                                        (or format-fn report/format-terminal))]]))
        terminal @(bp/execute! bthreads
                               (cond-> {:request-event (cond-> {:type :solon/run-started
                                                                :config config
                                                                :root root
                                                                :dry-run? dry-run?
                                                                :strict? strict?}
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
