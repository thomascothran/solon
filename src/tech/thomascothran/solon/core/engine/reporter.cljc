(ns tech.thomascothran.solon.core.engine.reporter
  "Pure Pavlov bthread for formatting Solon reports."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.solon.core.engine.single-bid :as single-bid]
            [tech.thomascothran.solon.core.report :as report]))

(defn make-reporter-bthread
  "Pure bthread handling :solon/format-report using an injected format-fn (default: terminal)."
  ([] (make-reporter-bthread report/format-terminal))
  ([format-fn]
   (b/scenario
    [{:wait-on #{:solon/format-report}}
     (fn [{:keys [event state]}]
       (let [{:keys [format-fn replies]} state
             formatted (format-fn (:policy-result event) {:config (:config event)})]
         {:bid {:wait-on #{:solon/format-report}
                :bthreads {[::report-resp replies]
                           (single-bid/make-single-bid-bthread
                            {:request #{{:type :solon/report-formatted
                                         :report formatted}}})}}
          :state (update state :replies inc)
          :next-step :current}))]
    {:initial-state {:format-fn format-fn
                     :replies 0}})))
