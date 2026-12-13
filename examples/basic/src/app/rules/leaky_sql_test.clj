(ns app.rules.leaky-sql-test
  "Excluded from :pure-domain-rules by !src/**/rules/**/*_test.clj.")

(defn mock-jdbc-pool [] {:http-status 503 :sql "SELECT 1"})
