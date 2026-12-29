(ns tech.thomascothran.solon.core.engine.single-bid
  "Shared one-shot Pavlov bthread used to emit a request or an addressed reply."
  (:require [tech.thomascothran.pavlov.bthread :as b]))

(defn- state->bid
  [{:keys [state]}]
  {:bid state})

(defn make-single-bid-bthread
  "Offer BID once, then finish. BID is held as the bthread's state, so it stays
   visible to debugging and model checking. BID must be plain data: do not pass
   a bid that spawns :bthreads, since bthreads are stateful."
  [bid]
  (b/scenario [state->bid] {:initial-state bid}))
