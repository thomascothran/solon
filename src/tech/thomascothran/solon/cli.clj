(ns tech.thomascothran.solon.cli
  "Minimal CLI entrypoint for Solon delegating execution to solon.api.
   Exit codes:
     0 - :pass or :warn (unless --strict)
     1 - :fail (or :warn under --strict)
     2 - config, argument, or runtime error"
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.api :as api]
            [tech.thomascothran.solon.core.config :as config]
            [tech.thomascothran.solon.host.git :as host-git]))

(def usage-text
  (str/join
   "\n"
   ["Solon — Codebase policy engine combining static checks and System 1 decision models."
    ""
    "Usage: bb solon [options]  (or: clj -M:solon [options])"
    ""
    "Options:"
    "  --root <dir>              Project root directory (default: .)"
    "  --config <file>           Path to solon.json or solon.edn (default: auto-discover in <root>)"
    "  --provider <name>         Provider override: openrouter | typesafe | mock"
    "  --model <model-id>        Model override (e.g. typesafe/jev-1.14)"
    "  --mock-responses <file>   EDN map of mock answers (implies --provider mock)"
    "  --format <fmt>            Output format: terminal | markdown | edn | json | sarif (default: terminal)"
    "  --cache-dir <dir>         Disk evaluation cache directory (default: <root>/.solon-cache)"
    "  --no-cache                Disable disk evaluation cache"
    "  --commit <ref>            Evaluate files touched by a single Git commit"
    "  --diff <spec>             Evaluate files in <A..B>, <A...B>, or working diff vs <ref>"
    "  --base <ref>              Evaluate PR diff (<ref>...HEAD); combine with --working for WIP"
    "  --working                 Evaluate uncommitted working-tree changes (+ untracked files)"
    "  --staged                  Evaluate staged changes in the Git index"
    "  --files <path>...         Evaluate only these files (absolute, or relative to --root)"
    "  --strict                  Treat :warn verdicts as exit code 1"
    "  --dry-run                 Match files/rules without calling decision models"
    "  --print-schema            Print JSON Schema for solon.json and exit"
    "  -h, --help                Show this help message"
    ""
    "Examples:"
    "  bb solon --root examples/basic --dry-run"
    "  bb solon --base main"
    "  bb solon --base main --working"
    "  bb solon --commit HEAD --format markdown"
    "  bb solon --diff main..HEAD --format json"
    "  bb solon --base main --format sarif > solon.sarif"
    "  bb solon --staged --strict"
    "  bb solon --files src/app/core.clj src/app/db.clj"
    ""
    "Exit codes:"
    "  0  :pass (or :warn without --strict)"
    "  1  :fail (or :warn with --strict)"
    "  2  Config, CLI usage, Git, extractor, or runtime error"]))

(defn parse-args
  "Parse CLI args into an options map. Throws {:type :solon/cli-error} on invalid args."
  [args]
  (loop [xs (seq args)
         opts {:root "."
               :format :terminal
               :strict? false
               :dry-run? false
               :print-schema? false
               :help? false}]
    (if-not xs
      (do
        (when-not (or (:help? opts) (:print-schema? opts))
          (try
            (host-git/parse-scope-opts opts)
            (catch clojure.lang.ExceptionInfo e
              (throw (ex-info (ex-message e)
                              (assoc (ex-data e) :type :solon/cli-error)
                              e)))))
        opts)
      (let [[flag & more] xs]
        (case flag
          ("-h" "--help")
          (recur more (assoc opts :help? true))

          "--strict"
          (recur more (assoc opts :strict? true))

          "--dry-run"
          (recur more (assoc opts :dry-run? true))

          "--print-schema"
          (recur more (assoc opts :print-schema? true))

          "--no-cache"
          (recur more (assoc opts :cache? false))

          "--working"
          (recur more (assoc opts :working? true))

          "--staged"
          (recur more (assoc opts :staged? true))

          "--files"
          (let [[paths remaining] (split-with #(not (str/starts-with? % "-")) more)]
            (if (and (seq paths) (not-any? str/blank? paths))
              (recur (seq remaining) (update opts :files (fnil into []) paths))
              (throw (ex-info "Option --files needs one or more file paths"
                              {:type :solon/cli-error}))))

          ("--commit" "--diff" "--base")
          (let [v (first more)]
            (if (and (string? v)
                     (not (str/blank? v))
                     (not (str/starts-with? (str/trim v) "-")))
              (let [k (case flag
                        "--commit" :commit
                        "--diff" :diff
                        "--base" :base)]
                (recur (next more) (assoc opts k v)))
              (throw (ex-info (str "Missing or invalid value for option " flag)
                              {:type :solon/cli-error}))))

          ("--root" "--config" "--provider" "--model" "--mock-responses" "--format" "--cache-dir")
          (if-let [v (first more)]
            (let [k (case flag
                      "--root" :root
                      "--config" :config
                      "--provider" :provider
                      "--model" :model
                      "--mock-responses" :mock-responses
                      "--format" :format
                      "--cache-dir" :cache-dir)
                  val (if (contains? #{:provider :format} k) (keyword v) v)]
              (recur (next more)
                     (cond-> (assoc opts k val)
                       (= k :mock-responses) (assoc :provider :mock))))
            (throw (ex-info (str "Missing value for option " flag)
                            {:type :solon/cli-error})))

          (throw (ex-info (str "Unknown CLI option: " flag)
                          {:type :solon/cli-error})))))))

(defn execute
  "Run Solon programmatically from parsed CLI options. Returns {:exit-code :policy-result :report ...}."
  [opts]
  (api/check! opts))

(defn run-cli
  "CLI entrypoint returning numeric exit code (0, 1, or 2).
   Accepts optional {:out-fn :err-fn :http-post-fn} for testability."
  ([args] (run-cli args {}))
  ([args {:keys [out-fn err-fn http-post-fn]
          :or {out-fn println
               err-fn #(binding [*out* *err*] (println %))}}]
   (try
     (let [opts (parse-args args)]
       (cond
         (:help? opts)
         (do
           (out-fn usage-text)
           0)

         (:print-schema? opts)
         (do
           (out-fn (config/json-schema-string))
           0)

         :else
         (let [{:keys [exit-code report]}
               (execute (cond-> opts
                          http-post-fn (assoc :http-post-fn http-post-fn)))]
           (out-fn report)
           exit-code)))
     (catch Exception e
       (err-fn (str "Solon error: " (ex-message e)))
       2))))

(defn -main
  [& args]
  (System/exit (run-cli args)))
