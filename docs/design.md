# Solon Design Document

This document captures the architectural and workflow design of **Solon**, a codebase policy engine combining deterministic static checks with System 1 decision models.

---

## Policy Evaluation Workflow

The chart below specifies the core runtime sequence for a policy evaluation run:

```lsc
lsc-alpha universal
  title Solon policy evaluation pipeline
  accDescr: Whenever a caller runs Solon on a target, the Pavlov engine gathers only the required code facts, runs deterministic checks, queries cached or live decision models for semantic rules when not in dry-run mode, routes structured findings through pure-code policy, and returns a report.

  actor caller as "Caller (CLI / CI / Agent / Lib)"
  participant engine as "Pavlov Engine"
  participant extractor as "Language Extractor"
  participant cache as "Eval Cache"
  participant model as "Decision Model"
  participant policy as "Policy Router"
  participant reporter as "Reporter"

  var engine.dry_run: bool
  var engine.needs_model: bool
  var engine.cache_hit: bool
  var engine.budget_ok: bool

  activation on caller ->> engine: run(target, config)

  engine ->> extractor: extract_facts(target, capabilities)
  extractor ->> engine: codebase_facts

  if engine: not dry_run and needs_model
    engine ->> cache: lookup(state_hash, question_hashes, model_id)
    cache ->> engine: cache_result

    if engine: not cache_hit
      if engine: budget_ok
        engine ->> model: evaluate(state, typed_questions)
        model ->> engine: calibrated_probabilities
        cold engine ->> cache: store(content_hash, calibrated_probabilities)
      end
    end
  end

  engine ->> policy: route(deterministic_facts, model_results, errors)
  policy ->> engine: verdicts_and_findings

  engine ->> reporter: format(verdicts_and_findings)
  reporter ->> engine: formatted_report

  engine ->> caller: report(verdicts, exit_status)
```

### Plain-Language Reading

- Whenever a caller invokes `run(target, config)`, the Pavlov engine must request only the declared fact capabilities from the language extractor and receive `codebase_facts`.
- If the run is not a `dry_run` and active rules require decision-model judgments, the engine must check the evaluation cache first.
- On a cache miss where the input fits within the model's context budget (`budget_ok`), the engine must call the decision model with typed questions, receive calibrated probabilities, and may store the result in the cache. (When `budget_ok` is false, the model is not called and a fail-closed budget error is passed to policy.)
- The engine must then pass all deterministic facts, model results, and any errors to the pure-code policy router to obtain verdicts and findings, format them via the configured reporter, and return the report and exit status to the caller.

### Sharing One Model Call Between Rules

When several rules ask about the same thing, their questions go to the decision model together:

```lsc
lsc-alpha universal
  title Rules with identical state share one model call
  accDescr: Whenever two rules that share a decision-model state both have unanswered questions within budget, the batcher sends all of their questions in one request and hands each rule its own answers; if the request or a response is rejected, each rule asks again alone.

  participant ruleA as "Rule A unit"
  participant ruleB as "Rule B unit"
  participant batcher as "Model Batcher"
  participant model as "Decision Model"

  var batcher.answered: bool
  var batcher.rejected: bool

  prechart
    ruleA ->> batcher: model_requested(state, questions_a)
    ruleB ->> batcher: model_requested(state, questions_b)
  end

  batcher ->> model: evaluate(state, questions_a_and_b)
  model ->> batcher: outcome

  if batcher: answered
    batcher ->> ruleA: answers_a
    batcher ->> ruleB: answers_b
  else
    if batcher: rejected
      batcher ->> model: evaluate(state, questions_a)
      batcher ->> model: evaluate(state, questions_b)
    else
      batcher ->> ruleA: model_failed
      batcher ->> ruleB: model_failed
    end
  end
```

- **Questions are pooled; state never is.** Decision models judge each question independently, but every question sees the whole state, and unrelated state lowers accuracy. Rules share a call only when their state (target, scope, resolved context) and model are already identical. A public function is labelled `:public-fn` whichever rule asks, so ordinary `:fn` and `:public-fn` rules can share. `:require` graph leaves stay separate from `:file` rules because they also send the namespace as `:symbol`, which shifted some answers in a trial.
- **No waiting for siblings.** The batcher is the lowest-priority bthread, so a batch closes once nothing else can progress. A plugin can hold one rule back until another settles; the held rule then makes a later call.
- **Batches stay small enough.** Rules split across calls at 256 questions, at 64,000 bytes of question text, or when the combined request fails the run's budget check. One rule's questions are never split.
- **Rules stay isolated.** If the provider rejects a shared request, or a response fails validation, each rule asks again alone. Outages, timeouts, rate limits, and credential errors fail every rule in the batch closed, with no extra calls.
- **The cache is per question.** Editing one question asks only that question again; the rule's gates then combine cached and fresh answers.

---

## Declarative Configuration (`solon.json` and `solon.edn`)

Solon accepts configuration in either **JSON** (`solon.json`) or **EDN** (`solon.edn`). Both formats resolve to the exact same canonical Clojure config map before entering the engine:

- **Discovery:** When `--config` / `:config` is omitted, `api/load-config` checks `<root>/solon.json` and `<root>/solon.edn`. If both exist (or neither exists), loading fails closed with `:solon/invalid-config` (exit code `2`). Explicit paths dispatch by extension (`.json` or `.edn`).
- **Selective Malli JSON decoding:** JSON files are parsed with `:key-fn identity` and decoded through `core.config.schema/decode-json-config` so known config maps and identifier maps decode to keywords/sets/qualified symbols, `:provider :headers` and `:provider :extra-body` preserve exact string keys, `:plugins[].config` and `:policy :config` recursively keywordize, and an optional top-level `"$schema"` string is validated and stripped. Decoding dispatches on JSON shape, never on validity, so a malformed value reaches `resolve-config` as written and is reported accurately. Content after the root JSON object is rejected.
- **Included configs:** `:include-configs` names other config files under the root. `api.clj` finds and reads them; `core.config.includes/prepare` rewrites their paths to be relative to the root and moves each file's `:ignore` onto its rules (as `:solon/ignore`, applied by `selector/select-rule-files`); `resolve-config` then validates each file against the merged catalogs and contexts, so errors name the file. Nothing after `resolve-config` knows which file a rule came from.
- **JSON Schema export:** The same Malli registry produces a deterministic Draft 2020-12 JSON Schema via `config/json-schema`, `config/json-schema-string`, `bb schema`, and `--print-schema`.

```lsc
lsc-alpha universal
  title Solon config discovery and decoding
  accDescr: Whenever a caller loads config, Solon resolves the target file path (failing closed on ambiguous solon.json and solon.edn), decodes JSON via the Malli schema when the extension is .json, and reads any included configs, and runs semantic validation before returning the canonical config map.

  actor caller as "Caller (CLI / Lib)"
  participant loader as "Config Loader"
  participant decoder as "Malli JSON Decoder"
  participant validator as "Config Resolver"

  var loader.explicit_path: bool
  var loader.ambiguous: bool
  var loader.is_json: bool
  var loader.has_includes: bool
  var loader.includes_readable: bool

  activation on caller ->> loader: load_config(root, config_opt)

  if loader: not explicit_path and ambiguous
    loader ->> caller: invalid_config(ambiguous)
  else
    if loader: is_json
      loader ->> decoder: decode_json_config(raw_json_str_keys)
      decoder ->> loader: canonical_raw_map
    end
    if loader: has_includes and not includes_readable
      loader ->> caller: invalid_config(included_file)
    else
      loader ->> validator: resolve_config(raw_map, prepared_includes)
      validator ->> loader: resolved_config
      loader ->> caller: resolved_config
    end
  end
```

### Plain-Language Reading (Config Loading)

- Whenever a caller invokes `load_config(root, config_opt)` without an explicit path and both `solon.json` and `solon.edn` exist, the loader must fail closed with `invalid_config(ambiguous)`.
- Otherwise, when the resolved config file is JSON (`.json`), the loader must parse with string keys intact and pass it through the Malli JSON decoder before handing the canonical raw map to `resolve_config`, returning the validated `resolved_config` to the caller.
- When the config has `:include-configs` and any of those files is missing or unreadable, or a glob matches nothing, the loader must answer `invalid_config(included_file)` and never call `resolve_config`. Otherwise it must pass the prepared files along with the raw map. The chart shows the case where validation succeeds.

### Selector-Driven Question Rules

For the common case—running semantic decision-model questions against selected code without writing a custom Pavlov bthread—rules pair:

1. **Selection:** Gitignore-style `:files` patterns (ordered, with `!` negation where last match wins, layered on top of repo `.gitignore` and global `:ignore`) plus a target `:scope`.
2. **Batched typed questions:** A `:questions` map of provider-agnostic System 1 questions (`:noul`, `:score`, `:choice`) evaluated together against each matched unit's state.
3. **Deterministic trip predicates:** Inline `:warn` and `:fail` predicates on each question, plus an optional rule-level compound `:verdict` (`:and`, `:or`, `:not`) when a decision depends on combining multiple questions in the same batch. `:fail` always takes precedence over `:warn`.

#### Example

```clojure
{:ignore [".git/**" "target/**" "node_modules/**"] ;; repo .gitignore respected by default

 :rules
 [;; 1. File-level check with :noul and :score questions
  {:id :pure-domain-rules
   :files ["src/**/rules/**.clj"
           "src/**/rules.clj"
           "!src/**/rules/**/*_test.clj"]
   ;; :scope defaults to :file
   :questions
   {:impl-language
    {:type :noul
     :ask "Does this file use implementation/infrastructure language (SQL, HTTP, queues, frameworks) rather than business/domain language?"
     :warn [:>= 0.50]
     :fail [:>= 0.80]
     :message "Rules files should speak in domain language, not implementation terms."}

    :domain-clarity
    {:type :score
     :ask "How clearly does this code express business rules in domain terms?"
     :levels ["Opaque implementation details"
              "Mostly implementation with some domain terms"
              "Mixed domain and implementation"
              "Clear domain language with minor leaks"
              "Pure, idiomatic business/domain language"]
     :warn [:< 3.5]
     :fail [:< 2.0]}}}

  ;; 2. Symbol-level check (:scope :public-fn) showing both polarities
  {:id :public-docstrings
   :files ["src/**/*.clj" "!src/**/impl/**"]
   :scope :public-fn
   :questions
   {:states-what
    {:type :noul
     :ask "Does the docstring state WHAT the function does?"
     :warn [:< 0.70]
     :fail [:< 0.40]}

    :states-when
    {:type :noul
     :ask "Does the docstring state WHEN to use the function?"
     :warn [:< 0.60]}

    :explains-how
    {:type :noul
     :ask "Does the docstring explain HOW the function is implemented internally?"
     :warn [:>= 0.55]
     :fail [:>= 0.80]}}}

  ;; 3. :choice check for vertical-slice placement
  {:id :ledger-slice-placement
   :files ["src/**/domain/ledger/**/*.clj" "!src/**/schema.clj"]
   :scope :public-fn
   :questions
   {:owner
    {:type :choice
     :ask "Which domain owns this business function?"
     :options {:ledger  "Double-entry accounting, journal entries, posting, balances"
               :billing "Invoices, subscriptions, payment terms, dunning"
               :auth    "Users, sessions, roles, permissions"}
     :warn {:not :ledger :p [:>= 0.55]}
     :fail {:not :ledger :p [:>= 0.80]}}}}

  ;; 4. Multi-question compound condition (e.g. "no I/O except logging")
  ;;    without writing a custom bthread
  {:id :no-io-except-logging
   :files ["src/**/service/**/*.clj"]
   :questions
   {:does-io      {:type :noul :ask "Does this code perform I/O (network, filesystem, database, env, clock)?"}
    :logging-only {:type :noul :ask "Is all I/O in this code limited strictly to logging/telemetry?"}}
   :verdict
   {:warn [:and [:>= :does-io 0.50] [:< :logging-only 0.70]]
    :fail [:and [:>= :does-io 0.80] [:< :logging-only 0.50]]}
   :message "Service modules may not perform direct I/O other than logging."}]}
```

### Predicate Semantics

- **`:noul`:** Compares probability `p` in `[0.0, 1.0]` using explicit operators (`[:>= x]`, `[:> x]`, `[:<= x]`, `[:< x]`) so polarity is unambiguous.
- **`:score`:** Compares the expected score on a 1-based scale (`1..N` across `:levels`).
- **`:choice`:** Supports map predicates over the selected option, probability, and confidence—e.g., `{:is :opt :p [...]}`, `{:not :opt :p [...]}`, `{:in #{...} :p [...]}`, and `{:confidence [:< 0.50]}`.
- **Compound `:verdict`:** Evaluates boolean combinations (`:and`, `:or`, `:not`) across question IDs in the same rule batch.
- **`:message`:** Optional static guidance attached to a question or rule so findings remain actionable for humans and coding agents without invoking generative LLMs.

### Target Scope vs. Extra Context

Solon distinguishes between **what is being reviewed** and **extra background context supplied alongside it**:

- **Target `:scope` (Phase 1):** Selects the unit under review—defaulting to `:file`, with finer granularities such as `:public-fn`, `:fn`, and `:docstring`.
- **Call-filtered selection (`:calls`):** Semantic rules may add `:calls ["foo.bar/baz" ...]` to select a function in matched `:files` iff it directly uses at least one matching qualified var pattern (OR semantics, reusing `core/selector/var-matches-pattern?`). When `:calls` is specified, `:scope` defaults to `:fn` (also allowing `:public-fn` and `:docstring`, excluding namespace docstrings), and only `:clojure/symbols` + `:clojure/var-usages` are extracted on matched files without triggering full-repo `:clojure/graph` loading.
- **Extra context:** Allows a narrower target to be evaluated in light of documents or surrounding code, without overloading `:scope`. See [Code Context](#code-context-contexts-with-type).

```lsc
lsc-alpha universal
  title Call-filtered semantic rule selection
  accDescr: Whenever a caller runs Solon with a rule declaring :calls, config validation defaults :scope to :fn and requires :clojure/symbols and :clojure/var-usages without full-repo graph loading, the fact resolver emits evaluation units only for functions in matched files that directly reference a matching var pattern, and non-matching functions never reach the decision model.

  actor caller as "Caller (CLI / API)"
  participant config as "Core Config"
  participant extractor as "Clojure Extractor"
  participant resolver as "Fact Resolver"
  participant engine as "Pavlov Engine"
  participant model as "Decision Model"

  var resolver.fn_calls_target: bool
  var engine.needs_model_call: bool

  activation on caller ->> config: resolve_config(rule_with_calls)

  config ->> engine: resolved_rule(scope_fn, cap_symbols_and_var_usages)
  engine ->> extractor: extract_clojure_facts(matched_files)
  extractor ->> engine: clojure_facts(definitions, var_usages)
  engine ->> resolver: resolve_rule_units(rule, clojure_facts)

  if resolver: fn_calls_target
    resolver ->> engine: evaluation_unit(fn_target, fn_source)
    if engine: needs_model_call
      engine ->> model: evaluate(fn_target, questions)
      model ->> engine: calibrated_answers
    end
  else
    resolver ->> engine: skip_non_matching_fn
  end

  engine ->> caller: report(verdicts, exit_status)
```

### Reusable Catalogs

Shared option maps (such as top-level domain or vertical-slice catalogs) are definable once in `solon.json` / `solon.edn` and referenced by name from `:choice` questions (e.g., referencing a shared `:domains` catalog instead of repeating option descriptions across every placement rule).

### Structured State & External Contexts (`:contexts` / Rule `:context`)

Decision models always receive a structured JSON `:state` object (`{:target {:path ... :scope ... :content ...}}`), optionally enriched with `:context` when a rule attaches background documents.

- Top-level `:contexts` declares reusable named context specs using plain EDN maps:
  - Single file: `{:file "docs/domains.md"}` → file contents string
  - Globbed files: `{:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}` → sorted map keyed by repo-relative path
  - Keyed files: `{:files {:billing "docs/domains/billing.md" :stocking "docs/domains/stocking.md"}}` → keyed map of contents
  - Inline text: `{:text "..."}` → literal string
- Rules opt in via `:context`—either a vector of `:contexts` keys (`[:domains :all-domains]`) or a map aliasing named contexts and/or inline specs (`{:domains :domains :local {:file "docs/local.md"}}`).
- Context declarations stay pure data in `core/config.cljc`; host adapters (`host/fs.clj`, `host/git.clj`) resolve referenced files lazily from the **same content source** as target code (working tree, Git commit ref, or Git staged index) and fail closed (exit `2`) on missing files, empty glob matches, or path traversal outside `--root`.

```lsc
lsc-alpha universal
  title External context resolution for decision models
  accDescr: Whenever a caller runs Solon with external context declarations, pure config resolution validates context references without I/O, the host adapter loads target and context files from the same filesystem or Git scope, missing context fails closed, and the engine attaches only each rule's resolved context into structured state before cache lookup, budget check, and model evaluation.

  actor caller as "Caller (CLI / API)"
  participant config as "Core Config (.cljc)"
  participant host as "Host Adapter (FS / Git)"
  participant engine as "Pavlov Engine"
  participant cache as "Eval Cache"
  participant model as "Decision Model"

  var host.context_ok: bool
  var engine.cache_hit: bool
  var engine.budget_ok: bool

  activation on caller ->> config: resolve_config(raw_edn)

  config ->> host: extract(root, git_scope, context_specs)

  if host: context_ok
    host ->> engine: facts_and_contexts(target_files, resolved_contexts)
    engine ->> cache: lookup(structured_state_hash, question_hashes, model_id)
    cache ->> engine: cache_result

    if engine: not cache_hit
      if engine: budget_ok
        engine ->> model: evaluate(structured_state, typed_questions)
        model ->> engine: calibrated_probabilities
        cold engine ->> cache: store(structured_state_hash, calibrated_probabilities)
      end
    end

    engine ->> caller: report(verdicts, exit_status)
  else
    host ->> caller: context_error(exit_2)
  end
```

### Code Context (`:contexts` with `:type`)

A context spec with a `:type` is built from the code, once per target. Two multimethods in `tech.thomascothran.solon.context` dispatch on `:type`: `build-context` returns what the model sees, and `required-capabilities` says what analysis that needs.

- **Open by design:** Solon's own types (`:callees`, `:callers`, `:ns-form`) are ordinary methods, and nothing in Solon lists them. Filtering or trimming a context is another method that calls `build-context`, not an option on Solon's types.
- **Loading (`api.clj`):** the core stays free of I/O, so the API loads the namespace of a namespaced `:type` before extraction and rejects types without a method.
- **Cost:** a rule's capabilities include those of its contexts, so the whole repository is analyzed only when a context needs `:clojure/graph`. All targets share one lazily computed call index.
- **Call graph (`core/graph.cljc`):** shared by code contexts and `:graph` rules.

```lsc
lsc-alpha universal
  title Code context for one target
  accDescr: Whenever a caller runs Solon with a code context, the API loads the namespace of its type and rejects the config if there is no method. Otherwise the API gives the engine the facts the context's capabilities ask for, and the engine has the method build the context for the target. A built context goes to the decision model with the target, and a context that cannot be built is reported as an error without asking the model.

  actor caller as "Caller (CLI / API)"
  participant api as "Solon API"
  participant engine as "Pavlov Engine"
  participant method as "Context Method"
  participant model as "Decision Model"

  var api.method_found: bool
  var method.built: bool

  activation on caller ->> api: check(config_with_code_context)

  if api: method_found
    api ->> engine: run(facts_for_required_capabilities)
    engine ->> method: build_context(spec, target)
    if method: built
      method ->> engine: context_data
      engine ->> model: evaluate(target_and_context, questions)
      model ->> engine: calibrated_answers
    else
      method ->> engine: context_error
    end
    engine ->> caller: report(verdicts, exit_status)
  else
    api ->> caller: config_error(exit_2)
  end
```

The chart shows an uncached target.

---

## Deterministic Rules, Hybrid Transitive Graph Rules & Plugin Seam

### Deterministic & Hybrid Transitive Graph Pipeline

Deterministic rules (`:forbid-requires`, `:module-encapsulation`, `:forbid-var-usages`, `:forbid-closed-over-locals`) run purely against normalized Clojure facts with zero decision-model calls. Hybrid transitive graph rules (`:graph {:edges :require | :call}`) combine cached/live decision-model leaf classification with deterministic BFS reachability propagation across the repository require or call graph. In Git diff/PR mode, symbol scopes filter to hunk-overlapping definitions while graph rules load the full surrounding Clojure graph from the same Git snapshot.

```lsc
lsc-alpha universal
  title Deterministic and hybrid transitive graph evaluation
  accDescr: Whenever a run starts with deterministic or hybrid graph rules, the host loads diff hunks and full surrounding graph files when graph capabilities are required, runs deterministic checks without model calls, classifies reachable leaf nodes through cache and decision models when not dry-run, and propagates taint deterministically to protected roots before policy routing.

  actor caller as "Caller (CLI / API)"
  participant engine as "Pavlov Engine"
  participant host as "Host Adapter (FS / Git)"
  participant extractor as "Clojure Extractor"
  participant cache as "Eval Cache"
  participant model as "Decision Model"
  participant graph as "Graph Propagator"
  participant policy as "Policy Router"

  var engine.needs_graph: bool
  var engine.dry_run: bool
  var engine.has_leaves: bool
  var engine.cache_hit: bool
  var engine.budget_ok: bool

  activation on caller ->> engine: run(target, config)

  if engine: needs_graph
    engine ->> host: load_diff_hunks_and_graph_context(target)
    host ->> extractor: extract_clojure_graph(all_clojure_files)
    extractor ->> engine: normalized_graph_and_hunks
  else
    engine ->> host: load_target_files_and_hunks(target)
    host ->> engine: target_files_and_hunks
  end

  if engine: not dry_run and has_leaves
    engine ->> cache: lookup(leaf_state_hash, question_hashes, model_id)
    cache ->> engine: cache_result

    if engine: not cache_hit
      if engine: budget_ok
        engine ->> model: evaluate(leaf_state, typed_questions)
        model ->> engine: leaf_probabilities
        cold engine ->> cache: store(leaf_state_hash, leaf_probabilities)
      end
    end

    engine ->> graph: propagate_reachability(tainted_leaves, edges)
    graph ->> engine: transitive_findings_with_traces
  end

  engine ->> policy: route(deterministic_and_propagated_findings, errors)
  policy ->> engine: policy_result
  engine ->> caller: report(verdicts, exit_status)
```

#### Plain-Language Reading

- Whenever a run starts with graph-capable rules active, the host must load changed hunk ranges alongside the full surrounding Clojure files from the same filesystem or Git source and extract the normalized namespace, require, definition, and call graph.
- Pure deterministic rules evaluate directly from those normalized facts without touching the cache or decision model.
- For hybrid transitive graph rules in non-dry-run mode, each distinct reachable leaf node must pass through cache lookup and (on a miss with valid budget) decision-model evaluation; once leaf units settle, the pure graph propagator deterministically traces shortest paths from protected roots to tainted leaves and emits findings carrying the concrete dependency trace.

### Barriers (`:graph` `:barrier`)

A barrier is a function or file that a path may go through without being reported. A path is allowed when any node on it is a barrier, so barriers are removed from the graph and the ordinary shortest-path search finds whatever is left.

- **Patterns only (`rules/plan-graph-rule`):** barriers are removed before leaves are chosen, so code reachable only through them costs no model calls.
- **With a `:question` (`engine/graph_rule.cljc`):** patterns only choose candidates. The question is asked in a second phase, about candidates on a path from a root to a violating leaf.
- **Failing closed:** only an evaluated answer that satisfies `:when` makes a barrier. A failed or skipped question leaves the path reported, and a failure is also an error. A symbol with several definitions matches `:calls` only if all of them call the guard.
- **Reporting answers:** a finding's `:barrier` holds the answers for the functions on its path, or no `:answer` where the question failed.
- **Adding units mid-run:** the collector learns of barrier units from `:solon/units-added`, which must come before any of them settles.
- **Sharing calls:** barrier units carry a `:batch-key`, so rules asking about the same function share a call. For this, a batch closes only after all answers from the previous shared call are handed out (see `model_batch.cljc`).

```lsc
lsc-alpha universal
  title Barrier question of a graph rule
  accDescr: Whenever every leaf of a graph rule with a barrier question has settled, the propagator finds the candidate functions between the roots and violating leaves. If there are any, it announces them to the collector before starting them, waits until each settles, and only then reports paths that avoid every barrier.

  participant leaves as "Leaf Units"
  participant graph as "Graph Propagator"
  participant collector as "Unit Collector"
  participant barriers as "Barrier Units"

  var graph.has_candidates: bool

  activation on leaves ->> graph: last_leaf_settled

  if graph: has_candidates
    graph ->> collector: units_added(barrier_unit_ids)
    graph ->> barriers: ask_barrier_question
    barriers ->> graph: all_barrier_units_settled
  end

  graph ->> collector: unit_evaluated(findings_on_unblocked_paths)
```

Whenever the last leaf of such a rule settles, the propagator must report its findings to the collector. If there are candidates, it must first announce them, start them, and wait for all of them to settle.

### Custom Pavlov Plugin & Policy Router Seam

Custom Pavlov bthread plugins registered in `solon.json` / `solon.edn` (`:plugins`) or programmatically (`:plugins`) run directly inside Solon's bprogram alongside declarative units. Plugins may observe events, contribute findings/errors (`:solon/finding`, `:solon/error`, or awaited `:solon/plugin-completed`), or short-circuit declarative units (by blocking `:solon/cache-lookup`/`:solon/evaluate-model` and requesting `:solon/unit-skipped`). Custom policy routers (`:policy` / `:policy-fn`) receive settled findings and errors on `:solon/route-policy` and fail closed on exceptions.

```lsc
lsc-alpha universal
  title Custom Pavlov plugin composition and short-circuiting
  accDescr: Whenever a run starts with custom Pavlov plugins and an optional custom policy router, plugins observe extracted facts, may short-circuit declarative units before model evaluation, and settle alongside declarative units before the policy router produces the final verdict.

  participant orch as "Orchestrator"
  participant plugin as "Custom Plugin Bthread"
  participant unit as "Declarative Unit"
  participant model as "Decision Model"
  participant policy as "Policy Router"

  var plugin.short_circuit: bool

  activation on orch ->> plugin: facts_extracted(facts)

  if plugin: short_circuit
    plugin ->> unit: unit_skipped(unit_id, reason)
  else
    unit ->> model: evaluate_model(unit_id, input)
    model ->> unit: model_evaluated(unit_id, answers)
    unit ->> orch: unit_evaluated(unit_id, findings)
  end

  orch ->> policy: route_policy(findings, errors)
  policy ->> orch: policy_routed(policy_result)
```

#### Plain-Language Reading

- Whenever facts are extracted, registered custom plugin bthreads observe them concurrently with declarative units.
- If a plugin decides to short-circuit a declarative unit, emitting `unit_skipped` terminates that unit cleanly without invoking the decision model or leaking hot states; otherwise the unit completes normal model evaluation.
- Once all units and awaited plugins settle, the orchestrator sends all collected findings and errors to the configured (default or custom) policy router to produce the final verdict.

---

## Open Design Areas (To Be Iterated)

- **Configuration schema details** — Exact syntax for reusable catalogs, deterministic rule declarations, and provider/cache configuration.
- **Rule & Pavlov bthread compilation** — Event taxonomy, bthread lifecycle, gating/short-circuiting semantics, and plugin registration.
- **Codebase fact model & extractor contract** — Normalized schemas for files, module/require graphs, call graphs, AST/source slices, and cross-file pairings.
- **Decision-model provider & cache contracts** — Typed question/response schemas, context-budget enforcement, and content-hash keying.
- **Findings & policy router contracts** — Finding data shape, 3-tier default routing, custom router seams, and exit-code mapping.
