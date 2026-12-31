(ns my.app.solon
  "Stands in for a project that adds its own context types. Nothing requires this
   namespace: Solon loads it because a config names one of these types."
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.context :as context]))

(defmethod context/required-capabilities ::billing-callees [_]
  (context/required-capabilities {:type :callees}))

(defmethod context/build-context ::billing-callees
  [spec input]
  (filterv #(str/starts-with? (:path %) "src/billing/")
           (context/build-context (assoc spec :type :callees) input)))

(defmethod context/build-context ::tables-used
  [{:keys [tables]} {:keys [content]}]
  (filterv #(str/includes? content %) tables))

(defmethod context/build-context ::throws-lazily
  [_ _]
  (map (fn [_] (throw (ex-info "table list unavailable" {}))) [1]))

(defmethod context/build-context ::not-data
  [_ _]
  {:lookup (fn [])})
