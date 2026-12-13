(ns tech.thomascothran.solon.core.engine.policy
  "Pure Pavlov bthread for routing findings and errors through policy."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.policy :as policy]))

(defn make-policy-bthread
  "Pure bthread handling :solon/route-policy using core.policy/route."
  []
  (b/scenario
   [{:wait-on #{:solon/route-policy}}
    (fn [{:keys [event state]}]
      (let [policy-result (policy/route event (cond-> {:strict? (:strict? event)}
                                                (:git-scope event) (assoc :git-scope (:git-scope event))))]
        {:bid {:wait-on #{:solon/route-policy}
               :bthreads {[::policy-resp state]
                          (b/scenario [{:request #{{:type :solon/policy-routed
                                                    :policy-result policy-result}}}])}}
         :state (inc state)
         :next-step :current}))]
   {:initial-state 0}))
