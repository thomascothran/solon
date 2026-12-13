(ns app.service.checkout
  "Service module performing direct database writes and HTTP calls.")

(defn finalize-checkout!
  [db-conn http-client order]
  (db-conn :execute! "INSERT INTO orders (id, total) VALUES (?, ?)" [(:id order) (:total order)])
  (http-client :post "https://payments.example.com/charge" {:body order}))
