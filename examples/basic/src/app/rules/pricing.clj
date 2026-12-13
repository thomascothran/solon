(ns app.rules.pricing
  "Pure business rules for order discounts and loyalty tiers.")

(defn eligible-for-volume-discount?
  [{:keys [line-items customer-tier]}]
  (let [total-units (reduce + 0 (map :quantity line-items))]
    (or (>= total-units 25)
        (and (= :enterprise customer-tier) (>= total-units 10)))))

(defn apply-discount
  [subtotal-cents discount-rate]
  (Math/round (* subtotal-cents (- 1.0 discount-rate))))
