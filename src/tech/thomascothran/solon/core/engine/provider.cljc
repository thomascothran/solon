(ns tech.thomascothran.solon.core.engine.provider
  "Pre-flight context-budget guard Pavlov bthread (:solon/check-budget).

   What it does:
     Listens for :solon/check-budget, runs the pure budget-fn (defaulting to
     core.decisions/check-budget) without truncating input, and replies with an
     addressed [:solon/budget-ok unit-id] or [:solon/budget-exceeded unit-id]
     event (failing closed on exceptions).

   Why it is separate from model evaluation:
     Budget checking is pure and synchronous inside the bprogram so oversized
     inputs fail closed before any network call is scheduled. Actual decision-
     model calls (:solon/evaluate-model) run non-blocking outside the bprogram
     step via pavlov-ai (ai/make-handler) and pavlov.io/make-subscriber!."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.decisions :as decisions]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]))

(defn make-budget-check-bthread
  "Pure bthread handling :solon/check-budget via budget-fn (failing closed on exceptions),
   replying with addressed [:solon/budget-ok unit-id] or [:solon/budget-exceeded unit-id]."
  ([] (make-budget-check-bthread decisions/check-budget))
  ([budget-fn]
   (b/scenario
    [{:wait-on #{:solon/check-budget}}
     (fn [{:keys [event state]}]
       (let [{:keys [budget-fn replies]} state
             uid (:unit-id event)
             res (try
                   (budget-fn {:rule (:rule event)
                               :target (:target event)
                               :state (:state event)
                               :context (:context event)})
                   (catch #?(:clj Exception :cljs :default) e
                     {:ok? false
                      :error {:type (or (:type (ex-data e)) :solon/context-budget-exceeded)
                              :message (ex-message e)}}))
             resp-event (if (:ok? res)
                          {:type [:solon/budget-ok uid]
                           :unit-id uid}
                          {:type [:solon/budget-exceeded uid]
                           :unit-id uid
                           :error (or (:error res)
                                      {:type :solon/context-budget-exceeded
                                       :message "Input exceeds model context budget."})})]
         {:bid {:wait-on #{:solon/check-budget}
                :bthreads {[::budget-resp replies]
                           (single-bid/make-single-bid-bthread {:request #{resp-event}})}}
          :state (update state :replies inc)
          :next-step :current}))]
    {:initial-state {:budget-fn budget-fn
                     :replies 0}})))
