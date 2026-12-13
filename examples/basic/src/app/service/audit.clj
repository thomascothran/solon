(ns app.service.audit
  "Service helper that only logs structured telemetry.")

(defn record-checkout-attempt!
  [logger {:keys [order-id]}]
  (logger :info {:event :checkout/attempted :order-id order-id}))
