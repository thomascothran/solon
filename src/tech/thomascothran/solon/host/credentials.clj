(ns tech.thomascothran.solon.host.credentials
  "Host-side API key resolution for decision-model providers.
   Checks explicit config/CLI option, environment variables, and Pi's auth.json.
   Never logs or echoes secrets."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [tech.thomascothran.pavlov.ai.json :as json]))

(defn default-auth-file
  []
  (or (System/getenv "PI_AUTH_FILE")
      (let [agent-dir (or (System/getenv "PI_CODING_AGENT_DIR")
                          (str (System/getProperty "user.home") "/.pi/agent"))]
        (str agent-dir "/auth.json"))))

(defn- read-auth-file-key
  [auth-file provider-key]
  (let [path (or auth-file (default-auth-file))]
    (when (fs/regular-file? path)
      (try
        (let [parsed (json/read-str (slurp path))
              k (get-in parsed [provider-key :key])]
          (when (and (string? k) (not (str/blank? k)))
            k))
        (catch Exception _ nil)))))

(defn resolve-api-key
  "Resolve API key for PROVIDER (:openrouter-decisions or :typesafe-decisions)
   from explicit :api-key, environment variable, or Pi auth.json."
  [provider {:keys [api-key auth-file]}]
  (or (when (and (string? api-key) (not (str/blank? api-key)))
        api-key)
      (let [[env-var auth-key] (case provider
                                 :openrouter-decisions ["OPENROUTER_API_KEY" :openrouter]
                                 :typesafe-decisions   ["TYPESAFE_API_KEY" :typesafe]
                                 [nil nil])
            env-val (when env-var (System/getenv env-var))]
        (or (when (and (string? env-val) (not (str/blank? env-val)))
              env-val)
            (when auth-key
              (read-auth-file-key auth-file auth-key))))))
