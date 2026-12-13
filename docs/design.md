# Solon Design Document

This document captures Solon's evolving architectural and workflow design.

---

## Order-Bringing Workflow

The chart below specifies the core runtime sequence for an order-bringing run:

```lsc
lsc-alpha universal
  title Solon order-bringing pipeline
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
    engine ->> cache: lookup(content_hash, rule_id, model_id)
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

---

## Declarative Configuration (`solon.edn`)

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
- **Extra context (future phase):** Allows a narrower target to be evaluated in light of additional surrounding code (for example, reviewing a `:public-fn` in light of its enclosing namespace, its `ns` requires, or a paired `schema.clj`). Extra context is intentionally kept separate from target `:scope` in the design so it can be layered on cleanly after the initial implementation phase without overloading `:scope`.

### Reusable Catalogs

Shared option maps (such as top-level domain or vertical-slice catalogs) should be definable once in `solon.edn` and referenced by name from `:choice` questions (e.g., referencing a shared `:domains` catalog instead of repeating option descriptions across every placement rule).

---

## Open Design Areas (To Be Iterated)

- **Configuration schema details** — Exact syntax for reusable catalogs, deterministic rule declarations, provider/cache configuration, and Phase 2 extra-context declarations.
- **Rule & Pavlov bthread compilation** — Event taxonomy, bthread lifecycle, gating/short-circuiting semantics, and plugin registration.
- **Codebase fact model & extractor contract** — Normalized schemas for files, module/require graphs, call graphs, AST/source slices, and cross-file pairings.
- **Decision-model provider & cache contracts** — Typed question/response schemas, context-budget enforcement, and content-hash keying.
- **Findings & policy router contracts** — Finding data shape, 3-tier default routing, custom router seams, and exit-code mapping.
