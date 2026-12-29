(ns tech.thomascothran.solon.core.engine.policy
  "Pure Pavlov bthread for routing findings and errors through default or custom
   policy routers with fail-closed error handling."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.policy :as policy]))

(def ^:private valid-verdicts #{:pass :warn :fail})

(defn- valid-policy-result?
  [res]
  (and (map? res)
       (contains? valid-verdicts (:verdict res))
       (integer? (:exit-code res))))

(defn- fail-closed-policy-result
  [event opts msg]
  (policy/route (update event :errors (fnil conj [])
                        {:type :solon/policy-error
                         :message msg})
                opts))

(defn make-policy-bthread
  "Pure bthread handling :solon/route-policy using POLICY-FN (default: core.policy/route).
   Custom policy routers receive [results opts] where opts includes :strict?,
   :git-scope, :config (optional :policy :config map), and :default-route
   (core.policy/route). Exceptions or invalid return shapes fail closed."
  ([] (make-policy-bthread policy/route nil))
  ([policy-fn] (make-policy-bthread policy-fn nil))
  ([policy-fn policy-config]
   (b/scenario
    [{:wait-on #{:solon/route-policy}}
     (fn [{:keys [event state]}]
       (let [{:keys [router policy-config replies]} state
             opts (cond-> {:strict? (:strict? event)
                           :default-route policy/route}
                    (:git-scope event) (assoc :git-scope (:git-scope event))
                    (some? policy-config) (assoc :config policy-config))
             policy-result
             (try
               (let [res (router event opts)]
                 (if (valid-policy-result? res)
                   res
                   (fail-closed-policy-result
                    event opts
                    (str "Custom policy router returned invalid result (expected :verdict in #{:pass :warn :fail} and integer :exit-code): "
                         (pr-str res)))))
               (catch #?(:clj Exception :cljs :default) e
                 (fail-closed-policy-result
                  event opts
                  (str "Custom policy router threw exception: " (ex-message e)))))]
         {:bid {:wait-on #{:solon/route-policy}
                :bthreads {[::policy-resp replies]
                           (single-bid/make-single-bid-bthread
                            {:request #{{:type :solon/policy-routed
                                         :policy-result policy-result}}})}}
          :state (update state :replies inc)
          :next-step :current}))]
    {:initial-state {:router (or policy-fn policy/route)
                     :policy-config policy-config
                     :replies 0}})))
