# Solon

**Solon** is a codebase order-bringing tool and library that combines **deterministic static analysis** with **System 1 decision models** (such as TypeSafe [Jev](https://openrouter.ai/) and [Perplexity Decider](https://docs.perplexity.ai/)) to verify architectural boundaries, domain structure, and semantic conventions across a repository.

Traditional linters excel at syntax and local static patterns, but cannot tell whether a docstring explains *what* rather than *how*, whether a `rules.clj` file speaks in domain language rather than implementation jargon, or whether a business function belongs in the `billing` or `ledger` vertical slice. Generative LLMs, meanwhile, are slow, non-deterministic, prone to prose drift, and hard to trust as CI gates.

Solon bridges that gap using a strict division of labor:

> **Classifications and semantic judgments happen in decision models; actual decisions happen in deterministic code.**

---

## Usage

### CLI

Run Solon with Babashka (`bb solon`) or JVM Clojure (`clj -M:solon`):

```bash
# Preview matched rules/files without calling decision models
bb solon --root examples/basic --dry-run

# Run against a project using OpenRouter or TypeSafe Decisions (uses OPENROUTER_API_KEY / TYPESAFE_API_KEY)
bb solon --root . --provider openrouter

# Run with deterministic mock responses (useful for local verification and tests)
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn

# Emit Markdown (for PR comments), EDN, or JSON (for agents/tooling)
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn --format markdown
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn --format json

# Treat :warn verdicts as exit code 1; configure or bypass the SHA-256 disk cache
bb solon --strict --cache-dir .solon-cache
bb solon --no-cache
```

See [examples/basic/solon.edn](examples/basic/solon.edn) for a complete declarative rule configuration, and run `bb solon --help` for all flags.

**Exit codes:** `0` for `:pass` (or `:warn` without `--strict`), `1` for `:fail` (or `:warn` with `--strict`), `2` for CLI usage, config, Git, or runtime errors.

### Git-Scoped Checking (Commits, Diffs, PRs & Hooks)

To evaluate only files affected by a Git reference, diff, branch, or staged index instead of scanning the whole repository, pass one of the Git scoping flags:

| Flag | Use case | Affected files (non-deleted `ACMR`) | Content source |
| :--- | :--- | :--- | :--- |
| `--commit <ref>` | Audit a single commit (`HEAD`, SHA, root/merge commit) | Files touched by `<ref>` | Git object at `<ref>` |
| `--diff <A..B>` / `<A...B>` | Compare two refs (`main..abc1234`, `main...HEAD`, `main..`) | `git diff` across the range | Right-hand Git object (`B`, or `HEAD` if omitted) |
| `--diff <ref>` *(single ref)* | Everything changed vs `<ref>` in your working tree | `git diff <ref>` + untracked non-ignored files | Working tree on disk |
| `--base <ref>` | Committed PR diff (exact GitHub PR semantics) | `<ref>...HEAD` merge-base diff | Git object at `HEAD` |
| `--base <ref> --working` | Branch diff + local uncommitted edits before committing | Merge-base diff vs working tree + untracked files | Working tree on disk |
| `--working` | Local uncommitted changes vs `HEAD` | `git diff HEAD` + untracked non-ignored files | Working tree on disk |
| `--staged` | Pre-commit hook (staged index only) | `git diff --cached` | Git index (`:<path>`) |

```bash
# CI / PR gate: evaluate only committed branch changes since diverging from main
bb solon --base main --format markdown

# Local dev: branch changes plus uncommitted edits and new untracked files
bb solon --base main --working

# Audit a specific historical commit (unaffected by dirty working-tree edits)
bb solon --commit abc1234

# Pre-commit hook: evaluate exact staged contents from the Git index
bb solon --staged --strict
```

- Deleted files are excluded, renames are evaluated at their new paths, and `.gitignore`, `solon.edn :ignore`, and `--root` subdirectory scoping still apply.
- Only `--base <ref>` composes with `--working`; other flag combinations and invalid repositories/refs fail closed with exit code `2`.
- Active Git scope metadata is included in terminal, Markdown, EDN, and JSON reports.

### Library API (Babashka / Clojure)

Add Solon via `deps.edn` or `bb.edn` and invoke `tech.thomascothran.solon.api/check!`:

```clojure
(require '[tech.thomascothran.solon.api :as solon])

;; Committed PR diff against main, rendered as EDN
(solon/check! {:root "."
               :base "main"
               :format :edn})

;; Equivalent Git scope options:
;;   :commit "HEAD"
;;   :diff "main...HEAD"
;;   :base "main"            ; combine with :working? true for branch + local WIP
;;   :working? true
;;   :staged? true
```

---

## What Solon Can Check

Solon supports both purely deterministic rules and hybrid rules that combine structural facts with calibrated probabilities from decision models:

- **Pure business rules & domain language** *(hybrid)* — Files matching `**/rules/**.clj` or `**/rules.clj` must use *business/domain language* rather than implementation language, and must contain only pure code (deterministic transitive I/O reachability + decision-model language classification).
- **I/O and database boundaries** *(hybrid)* — Restrict a module to *"no I/O except logging"*, or require all database operations to live under `**/db/**.clj` (decision model classifies direct I/O or DB operations per namespace/function; deterministic require-graph tracing verifies both direct placement and transitive reachability).
- **Module encapsulation** *(deterministic)* — Anything under `domain/*/**` is private to `domain/*` (for example, `domain/ledger/**` may only be required from `domain/ledger.clj`).
- **Domain and vertical-slice placement** *(hybrid)* — Declare your domains and vertical slices, then use a decision model's `choice` primitive to ask where each business function belongs and flag functions that appear misplaced.
- **Docstring discipline** *(hybrid)* — Public function docstrings must state *what* a function does and *when* to use it, not *how* it works (deterministic public-var extraction + decision-model `noul`/`score` checks).
- **Schema-backed entities & consistent representation** *(hybrid)* — Code in `**/domain/*.clj` must operate on consistently defined business entities backed by schemas in `**/domain/**/schema.clj`, and functions pertaining to an entity within a domain file must share a consistent representation of that entity (cross-file context pairing + semantic consistency checks).

---

## Core Principles & Non-Goals

### Principles

1. **Judgments in decision models; decisions in code.**
   System 1 decision models take structured state and typed questions (`noul`, `choice`, `score`, `locate`/`box`) and return calibrated probabilities—not prose. Deterministic code combines structural facts and raw probabilities using explicit thresholds, transitive graph checks, hard vetoes, and routing rules to make every pass/warn/fail decision.
2. **Deterministic first, decision models where semantics matter.**
   Anything answerable structurally (file paths, namespace require graphs, visibility rules, transitive I/O propagation, symbol extraction) is computed deterministically. Decision models are reserved for semantic judgments static analysis cannot make, and can be gated behind deterministic checks or skipped via `--dry-run`.
3. **Fail closed; never silently truncate.**
   Decision models have hard context limits and can fail over the network. If an input exceeds the context budget or a provider errors, Solon fails closed with an explicit status rather than truncating code or silently passing.
4. **Good defaults, maximum pluggability.**
   Teams should be able to adopt Solon quickly with built-in presets while replacing or extending any seam—language extractors, decision-model providers, rules, policy routers, and reporters.

### Non-Goals

- **Strictly no generative (prose) LLMs.** Solon never invokes generative text LLMs and never auto-fixes source code. Reports surface exact file/symbol locations, rule criteria, deterministic evidence (such as require chains or paired schema files), and calibrated probabilities/choices/scores; humans or external coding agents decide how to remediate.
- **Not a code formatter or compiler.** Formatting and syntax/type errors belong to dedicated tools.
- **Not a runtime test runner.** Solon operates on source code, ASTs, and static dependency/call graphs rather than executing application code.

---

## Objectives & Target Workflows

Solon starts with first-class **Clojure** support while keeping its core fact model, rule engine, and policy routing **language-agnostic** so additional languages can plug in cleanly.

It is structured as a **library-first core with a thin CLI** to serve four first-class workflows:

1. **Whole-repo / path-scoped CLI auditing** — Audit an entire repository or selected directories/files on demand.
2. **Diff / PR / CI gating** — Check changed files (along with required surrounding context such as schemas, callers, or require graphs) in git diffs, pre-commit hooks, or CI pipelines.
3. **Coding-agent guardrail / feedback loop** — Fast, machine-readable output (EDN/JSON) so AI coding agents can verify architectural and domain order as they edit.
4. **Embeddable Clojure / Babashka library** — Invoke Solon programmatically from project tasks, test suites, or custom tooling.

---

## Constraints

- **Behavioral programming with Pavlov:** Orchestration and composable rule execution are built on [Pavlov](https://github.com/thomascothran/pavlov) bthreads, enabling declarative scenario composition, gating/short-circuiting, and model checking of rule interactions.
- **Babashka first, Squint JS portable:** Core logic lives in pure `.cljc` namespaces without JVM-only dependencies. Host-specific I/O (filesystem access, subprocess execution, HTTP calls, caching) sits behind thin adapter seams so **Babashka** is the primary runtime today while **Squint JS** (compiling to lightweight ESM/Node for non-Clojure teams) remains a viable secondary target.
- **Fast startup & bounded cost:** No heavy JVM startup penalty. Incremental/diff scoping, deterministic short-circuiting, and content-hash caching (keyed on normalized input + rule + model version) keep latency and token cost predictable.
- **Reproducible, inspectable verdicts:** Every finding carries the raw deterministic evidence and calibrated model outputs that produced it, making threshold tuning and auditing transparent.

---

## Architecture & Main Design Decisions

### 1. Multi-Granularity Codebase Fact Model (Extractor Seam)

Different rules inspect a codebase at different levels of granularity:

- **Repository layout & paths** (file globs, module conventions)
- **Dependency & require graphs** (namespace encapsulation, transitive I/O reachability)
- **Call & reference graphs** (reachability from entrypoints or tests)
- **Partial or full ASTs** (structural forms, public definitions, metadata)
- **Symbol & file source slices** (individual function bodies, docstrings, namespace source)
- **Cross-file context pairings** (e.g., a `domain/ledger.clj` namespace paired with `domain/ledger/schema.clj`)

Rather than parsing everything into one rigid representation, rules declare the **fact capabilities** they need. Language adapters extract only what active rules request and emit a normalized codebase fact model.

- **Clojure default adapter:** Uses `clj-kondo` for fast static analysis (namespace/require graph, var definitions and usages, call graph, locations) paired with `edamame` / `rewrite-clj` for exact AST and source-slice extraction.
- **Generalizability:** Additional languages (e.g., TypeScript, Python, Go) plug in via the same extractor contract using Tree-sitter or native static analyzers without changing Solon's core rules or policy router.

### 2. Layered Rule Authoring on Pavlov

Solon separates common configuration from deep extensibility while unifying both on a single runtime model:

- **Declarative config (`solon.edn`):** Common rules, path globs, domain and vertical-slice catalogs, decision-model questions, and thresholds are authored as plain data. Solon compiles these declarations into Pavlov bthreads.
- **Pavlov bthread plugins:** Custom rules, specialized cross-file context assemblers, gating/short-circuiting behaviors, and custom policy hooks plug in directly as Pavlov bthreads participating in the same event stream.

Using Pavlov as the execution backbone lets independent rules react to extracted facts, request decision-model evaluations, block or gate downstream checks (for example, skipping semantic checks when a deterministic visibility veto already failed), and be verified with Pavlov's model checker.

### 3. Typed Decision-Model Provider Seam

All semantic checks communicate through a uniform typed question interface matching System 1 decision models:

| Primitive | Purpose | Returned Signal |
| :--- | :--- | :--- |
| `noul` | Binary predicate ("Does this docstring describe *how* it works?") | Probability in `[0.0, 1.0]` |
| `choice` | Unordered classification ("Which vertical slice owns this function?") | Selected option, full probability map, confidence |
| `score` | Ordered rubric scale ("How strongly does this file use domain vs. implementation language?") | Weighted score, level distribution, confidence |
| `locate` / `box` | Span extraction where supported by the provider | Offsets/spans + confidence |

Built-in provider targets include:

- **Jev 1.14** (OpenRouter / TypeSafe Decisions API)
- **Perplexity Decider** (`pplx-decider` / `pplx-decider-flash`, cloud or local open-weight)
- **Deterministic / Mock provider** for unit tests, model checking, and `--dry-run`

A content-hash cache sits transparently in front of providers so unchanged functions, namespaces, and rule definitions are not re-queried.

### 4. Findings + Pluggable Policy Router (3-Tier Defaults)

Rules never hardcode CLI exit codes or final verdicts. Instead, each rule emits structured **findings** containing:

- Rule ID and target location (file, namespace, symbol, line/column)
- Deterministic evidence (e.g., require chain `domain.ledger -> infra.http -> db.pool`, or missing schema file)
- Raw calibrated decision-model outputs (probabilities, choice distributions, scores)
- Explicit error status on context-budget overflow or provider failure

A pure-code **policy router** evaluates all findings against per-rule thresholds, confidence floors, and hard vetoes. Out of the box, Solon defaults to a **3-tier verdict model**:

- **`pass`** — Within deterministic invariants and probability thresholds.
- **`warn` / `review`** — Borderline probability/confidence band or advisory rule requiring human or agent attention.
- **`fail`** — Deterministic violation, high-confidence threshold breach, or fail-closed budget/provider error.

Teams can swap or customize the policy router to implement stricter CI gates, escalation tiers, or domain-specific overrides.

For the detailed runtime workflow (Live Sequence Chart) and evolving design specifications, see [docs/design.md](docs/design.md).

---

## Pluggability Seams & Out-of-the-Box Defaults

| Seam | Responsibility | Default Implementation |
| :--- | :--- | :--- |
| **Language Extractor** | Produce normalized facts (graphs, AST, source slices, cross-file pairs) | Clojure (`clj-kondo` + `edamame`/`rewrite-clj`) |
| **Rule Catalog & Plugins** | Declarative rule specs + custom Pavlov bthreads | Built-in architectural, purity, visibility, docstring, schema, and placement presets |
| **Decision-Model Provider** | Execute typed `noul` / `choice` / `score` / `locate` queries | Jev 1.14 (OpenRouter/TypeSafe), Perplexity Decider, Mock/`--dry-run` |
| **Evaluation Cache** | Memoize model judgments by content + rule + model hash | Local file-backed content-hash cache (pluggable for CI/remote stores) |
| **Policy Router** | Map structured findings & probabilities to verdicts/exit codes | Pure-code 3-tier router (`pass` / `warn-or-review` / `fail`), fail-closed on errors |
| **Reporter** | Render findings for humans, CI, or coding agents | Terminal/Markdown, EDN, JSON (extensible to SARIF, etc.) |
