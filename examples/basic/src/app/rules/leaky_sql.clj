(ns app.rules.leaky-sql
  "Rule file that leaks SQL, JDBC connection pools, and HTTP status codes.")

(defn check-customer-status
  [jdbc-datasource req-headers]
  {:sql "SELECT status FROM accounts WHERE id = ? FOR UPDATE"
   :datasource jdbc-datasource
   :http-status 200
   :headers req-headers})
