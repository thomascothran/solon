# Solon

**Solon** lays down the law for your codebase. Declare rules like "no side effects in your business rules", and Solon will use System 1 models such as [Jev](https://typesafe.ai/blog/introducing-system-one-models-and-jev) to judge whether the code is in violation of your rules.

Examples of what you can do:

- Verify architectural boundaries. For example, enforce CQRS rules.
- Judge whether your domain data has a consistent shape. You don't need to use Solon to declare your domain schemas. However, you can use Solon to check whether your business rules *use* that schema.
- Ensure that your docstrings are consistent with the code. Or ensure that the docstring articulates the "what?" and "why?" but not the "how?".

Traditional linters excel at syntax and local static patterns, but cannot tell whether a docstring explains *what* rather than *how*, whether a `rules.clj` file speaks in domain language rather than implementation jargon, or whether a business function belongs in the `billing` or `ledger` vertical slice. Generative LLMs, meanwhile, are slow, non-deterministic, prone to prose drift, and hard to trust as CI gates.

---

## Usage

### Writing Rules (`solon.edn`)

Create a `solon.edn` file at your project root. Each rule selects files with gitignore-style globs, asks typed questions (`:noul`, `:choice`, or `:score`), and maps calibrated probabilities to `:warn` and `:fail` thresholds (`:fail` always takes precedence over `:warn`):

```clojure
{:provider {:type :openrouter
            :model "typesafe/jev-1.14"}

 :catalogs
 {:cqrs {:commands "Write operations that mutate state or emit side effects"
         :queries  "Read-only projections and lookups with no state mutation"
         :domain   "Pure business rules and data transformations"}}

 :rules
 [;; 1. Architectural boundary (CQRS): queries must be read-only
  {:id :cqrs-queries-read-only
   :files ["src/**/queries/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:mutates-state
    {:type :noul
     :ask "Does this query code mutate state, perform writes, or trigger side effects?"
     :warn [:>= 0.55]
     :fail [:>= 0.80]
     :message "Query namespaces must be read-only."}}}

  ;; 2. Docstring discipline: consistent with code, explains "what/why" not "how"
  {:id :docstring-discipline
   :files ["src/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:matches-code
    {:type :noul
     :ask "Are the docstrings in this file accurate and consistent with what the code actually does?"
     :warn [:< 0.70]
     :fail [:< 0.40]
     :message "Docstrings must accurately reflect the code."}

    :explains-what-not-how
    {:type :score
     :ask "How well do the docstrings explain what the code does and why to use it, rather than narrating implementation details?"
     :levels ["Only describes low-level implementation details"
              "Mostly implementation details"
              "Mix of purpose and implementation details"
              "Mostly explains what and why"
              "Clearly explains what and why without leaking how"]
     :warn [:< 3.5]
     :fail [:< 2.0]}}}

  ;; 3. Layer placement: verify command files actually belong in :commands
  {:id :cqrs-command-placement
   :files ["src/**/commands/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:layer
    {:type :choice
     :ask "Which CQRS layer does this file belong to?"
     :options :cqrs
     :warn {:not :commands :p [:>= 0.55]}
     :fail {:not :commands :p [:>= 0.80]}
     :message "Files under commands/ should belong to the :commands layer."}}}]}
```

You can also combine multiple questions into a single rule-level `:verdict` using `:and`, `:or`, and `:not` (for example, allowing logging while forbidding other side effects — see [examples/basic/solon.edn](examples/basic/solon.edn)).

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
