# Solon TODO

Remaining planned work beyond the shipped file-, symbol-, and graph-scoped engine (declarative `solon.edn` config, `:catalogs`, external `:contexts`, gitignore selectors, `:file`/`:public-fn`/`:fn`/`:docstring` scopes, `clj-kondo` + `edamame` Clojure extractor, deterministic rules (`:forbid-requires`, `:module-encapsulation`, `:forbid-var-usages`), hybrid transitive require/call-graph rules, `:noul`/`:score`/`:choice` + tiered confidence gating + compound `:verdict`, modular Pavlov engine with custom bthread `:plugins` and custom `:policy` routers, `pavlov-ai` integration, line-shift-stable SHA-256 disk cache, hunk-filtered and graph-context-aware Git commit/diff/PR/working/staged scoping, terminal/Markdown/EDN/JSON reporters with `file:line:col (symbol)` locations and dependency traces, CLI, `api.clj` (`check!` + `evaluate!`), `deps.edn`, `devenv`, and `tools.build` Clojars deploy).

## Settled Decisions

- **Root namespace:** `tech.thomascothran.solon.*`
- **Provider abstraction:** Powered by `tech.thomascothran/pavlov-ai` (`ai/make-handler` + `pavlov.io/make-subscriber!`) with Malli-validated answers and Cognitect anomalies, supporting `:openrouter-decisions`, `:typesafe-decisions`, and `:solon/mock` (plus `--dry-run`) through one uniform non-blocking event seam.
- **Reusable catalogs:** Dedicated `:catalogs` map in `solon.edn` (e.g., `:catalogs {:domains {...}}`), referenced from `:choice` questions via `:options :domains`.
- **CLI exit codes:** `0` for `:pass` and `:warn` (`--strict` promotes `:warn` to `1`), `1` for `:fail`, `2` for config, git, extractor, or runtime errors.
- **Git scoping flags:** `--commit <ref>` (reads at `<ref>`), `--diff <A..B | A...B | ref>` (reads at right-hand ref for ranges, or working tree + untracked for a single ref), `--base <ref>` (committed PR diff `<ref>...HEAD`, composable with `--working` for branch + local WIP), `--working` (uncommitted changes vs `HEAD` + untracked), and `--staged` (staged index via `git cat-file blob :<path>`).
- **Tiered confidence predicates:** `:noul` supports numeric thresholds, `:choice` supports `{:is :not :in :p :confidence}`, and `:score` supports both shorthand numeric vectors (`[:< 3.5]`) and map predicates (`{:score [:< 3.0] :confidence [:>= 0.80]}`) inline and inside compound `:verdict` expressions; `:fail` always takes precedence over `:warn`.
- **Clojure extractor & symbol scopes:** Capability-driven extraction (`:file`-only configs never invoke `clj-kondo`); uses in-process `clj-kondo.core/run!` when on classpath or shells out to `clj-kondo` on `PATH` (honoring `.clj-kondo/config.edn` `:lint-as`), paired with `edamame` for exact AST/source/docstring locations, `.cljc` deduplication, and fail-closed parse errors (`:solon/parse-error`). Volatile `:location` is omitted from decision-model `:state` and SHA-256 cache keys so shifted line numbers preserve cache hits while findings report exact `file:line:col (symbol)`.
- **Portability:** Pure `.cljc` core (no JVM-only APIs) behind thin Babashka/JVM host adapters so Squint JS remains viable later.

---

## Milestone 2 — Git Ref, Commit & Diff/PR Scoping (File-Level)

- [x] Implement `host/git.clj` — resolve affected non-deleted files (`--diff-filter=ACMR`, NUL-delimited `-z`) and read contents from the target Git object (`git cat-file blob <ref>:<path>`), Git index (`git cat-file blob :<path>`), or working tree (including untracked non-ignored files), mapping paths relative to `--root` and failing closed (`:solon/git-error`, exit `2`) on invalid repos/refs
- [x] Wire Git scoping into `api.clj` (`:commit`, `:diff`, `:base`, `:working?`, `:staged?`) and `cli.clj` (`--commit`, `--diff`, `--base`, `--working`, `--staged`), rejecting invalid flag combinations with exit `2`
- [x] Include active Git scope metadata in terminal, Markdown, EDN, and JSON reports (`core/report.cljc`)
- [x] **Verify:** Temporary-repo integration tests covering `--commit` (including root commits), `--diff` (two-dot, three-dot, and single-ref working-tree), `--base`, `--base --working`, `--working` (with untracked files), `--staged`, renames/deletes, subdirectory `--root`, `.gitignore`/`:ignore` filtering, disk cache reuse, and fail-closed invalid-ref errors

---

## Milestone 3 — `:score` Confidence Gating & Predicate Ergonomics

- [x] Extend `:score` question `:warn`/`:fail` predicates in `core/config.cljc` and `core/predicates.cljc` to accept map predicates with `:score` and `:confidence` (e.g., `{:score [:< 3.0] :confidence [:>= 0.80]}`) while keeping shorthand numeric vectors (`[:< 3.0]`) backwards-compatible
- [x] Support `:score` map predicates inside compound `:verdict` expressions (`[:score :q-id {:score [:< 3.0] :confidence [:>= 0.80]}]`), matching `:choice` ergonomics
- [x] **Verify:** Unit tests in `core/config_test.clj` and `core/predicates_test.clj` covering shorthand + map predicates, `:fail` precedence over `:warn`, compound `:verdict` confidence gating, and invalid predicate validation errors

---

## Milestone 4 — Clojure Extractor, Fact Model & Symbol-Level Scopes

- [x] Implement `core/facts.cljc` — normalized codebase fact schema and extractor capability declarations
- [x] Implement `extractor/clojure.clj` using `clj-kondo` (namespace/require graph, var defs/usages, call graph, line/column locations) + `edamame` (exact AST & source slices, docstring locations, `(def f (fn ...))` detection)
- [x] Support finer target scopes: `:public-fn`, `:fn`, and `:docstring`, surfacing exact `file:line:col` locations in findings and reports while omitting volatile line/col from cache keys
- [x] **Verify:** Unit, Pavlov model-checking, cache-stability, extractor, and end-to-end fixture tests covering docstrings (present + missing), `:choice` vertical-slice placement, private vs. public vars, multi-arity functions, macros (`defmacro`, `defmulti`, custom `:lint-as`), `.cljc` reader conditionals, Git-scoped symbol evaluation, fail-closed parse errors, and exact `file:line:col` locations

---

## Milestone 5 — Deterministic Rules, Transitive Graph Rules & Plugin Seam

- [x] Implement deterministic rules (e.g., module encapsulation: `domain/*/**` private to `domain/*`, require boundary enforcement, forbidden var usages)
- [x] Implement hybrid transitive graph rules (classify direct DB/I/O via decision model, propagate reachability deterministically through the require/call graph with concrete shortest-path traces)
- [x] Extend Git diff/PR mode (`host/git.clj` + engine) with hunk-level diff filtering for symbol scopes and surrounding graph context loading when graph rules are active
- [x] Expose custom Pavlov bthread plugins (`:plugins`) and custom policy routers (`:policy`) in `solon.edn` and `api/check!`
- [x] **Verify:** Integration tests + Pavlov model-checking tests confirming custom bthreads compose and short-circuit cleanly with declarative rules

---

## Milestone 6 — Standalone CLI Packaging, Additional Providers & Built-In Presets

- [ ] Package Solon for convenient standalone CLI installation (e.g., `bbin` / executable entrypoint) so `solon` can be invoked directly from any repository
- [ ] Extend `pavlov-ai` provider presets/config for additional local or chat/CLI decision backends as needed
- [ ] Ship out-of-the-box Clojure rule presets (purity & domain language, DB isolation, module encapsulation, vertical-slice placement, docstring discipline)
- [ ] **Verify:** Shared provider contract suite and preset smoke tests

---

## Milestone 7 (Future Phase) — Extra Context, Cross-File Rules & Squint Portability

- [ ] Design and implement extra background context separate from target `:scope` (e.g., reviewing `:public-fn` in light of its enclosing namespace, or pairing `domain/*.clj` with `domain/**/schema.clj` for schema-backed entity consistency)
- [ ] Update `docs/design.md` with settled contracts (git-scoping LSC, bthread event taxonomy, provider/cache contracts, findings/policy contracts) and Phase 2 extra-context / cross-file rule specifications
- [ ] Validate pure `.cljc` core compiles and passes tests under Squint JS with thin Node host adapters
