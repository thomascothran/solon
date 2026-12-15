(ns tech.thomascothran.solon.host.credentials
  "Host-side API key resolution for decision-model providers.
   Checks explicit config/CLI option and standard environment variables.
   Never logs or echoes secrets."
  (:require [clojure.string :as str]))

(defn- non-blank-string
  [v]
  (when (and (string? v) (not (str/blank? v)))
    v))

(defn resolve-api-key
  "Resolve API key for PROVIDER (:openrouter-decisions or :typesafe-decisions)
   from explicit :api-key or standard environment variable
   (OPENROUTER_API_KEY / TYPESAFE_API_KEY)."
  ([provider]
   (resolve-api-key provider nil))
  ([provider {:keys [api-key getenv]}]
   (let [getenv-fn (or getenv #(System/getenv %))]
     (or (non-blank-string api-key)
         (when-let [env-var (case provider
                              :openrouter-decisions "OPENROUTER_API_KEY"
                              :typesafe-decisions   "TYPESAFE_API_KEY"
                              nil)]
           (non-blank-string (getenv-fn env-var)))))))
