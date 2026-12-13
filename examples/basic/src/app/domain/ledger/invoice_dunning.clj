(ns app.domain.ledger.invoice-dunning
  "Handles overdue invoice reminders and subscription suspension schedules.")

(defn next-dunning-step
  [{:keys [days-overdue subscription-status]}]
  (cond
    (and (= :active subscription-status) (>= days-overdue 30)) :suspend-subscription
    (>= days-overdue 14) :send-final-invoice-notice
    (>= days-overdue 7)  :send-payment-reminder
    :else :none))
