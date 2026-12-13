(ns tech.thomascothran.solon.core.engine.extractor
  "Host-adapter Pavlov bthread bridging :solon/extract-facts to codebase
   fact extraction.

   What it does:
     Listens for :solon/extract-facts, invokes an injected extract-fn against
     the target root/ignore settings, and emits :solon/facts-extracted with the
     normalized codebase facts (file paths and contents today; AST slices,
     symbol locations, require graphs, and call graphs in Milestone 2+).

   Why it matters:
     Keeps the core .cljc engine completely free of filesystem, JVM/Babashka,
     and language-parser dependencies. Because fact gathering is just an event
     exchange, the engine can be model-checked with synthetic facts, extended
     to new language extractors (Clojure via clj-kondo/edamame, Tree-sitter,
     etc.), and ported to other hosts (e.g., Squint/Node) without changing core
     orchestration or rules.

   What happens without it:
     The engine would directly read disk and parse source code inside core
     orchestration—breaking .cljc portability, coupling rules to one host and
     language toolchain, and making deterministic Pavlov model checking of the
     full workflow impossible without hitting a real filesystem."
  (:require [tech.thomascothran.pavlov.bthread :as b]))

(defn make-extractor-bthread
  "Host-adapter bthread handling :solon/extract-facts using an injected extract-fn."
  [extract-fn]
  (b/scenario
   [{:wait-on #{:solon/extract-facts}}
    (fn [{:keys [event state]}]
      (let [files (extract-fn {:root (:root event)
                               :ignore (:ignore event)})]
        {:bid {:wait-on #{:solon/extract-facts}
               :bthreads {[::facts-resp state]
                          (b/scenario [{:request #{{:type :solon/facts-extracted
                                                    :files files}}}])}}
         :state (inc state)
         :next-step :current}))]
   {:initial-state 0}))
