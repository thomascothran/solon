# Solon TODO

Remaining planned work beyond the current file-scoped declarative slice (config, gitignore selectors, `:noul`/`:score`/`:choice` + `:catalogs`, modular Pavlov engine, `pavlov-ai` integration, SHA-256 disk cache, terminal/Markdown/EDN/JSON reporters, CLI, `api.clj`, `deps.edn`, `devenv`, and `tools.build` Clojars deploy).

## Settled Decisions

- **Root namespace:** `tech.thomascothran.solon.*`
- **Provider abstraction:** Powered by `tech.thomascothran/pavlov-ai` (`ai/make-handler` + `pavlov.io/make-subscriber!`) with Malli-validated answers and Cognitect anomalies, supporting `:openrouter-decisions`, `:typesafe-decisions`, and `:solon/mock` (plus `--dry-run`) through one uniform non-blocking event seam.
- **Reusable catalogs:** Dedicated `:catalogs` map in `solon.edn` (e.g., `:catalogs {:domains {...}}`), referenced from `:choice` questions via `:options :domains`.
- **CLI exit codes:** `0` for `:pass` and `:warn` (`--strict` promotes `:warn` to `1`), `1` for `:fail`, `2` for config, git, or runtime errors.
- **Git scoping flags:** `--commit <ref>` (reads at `<ref>`), `--diff <A..B | A...B | ref>` (reads at right-hand ref for ranges, or working tree + untracked for a single ref), `--base <ref>` (committed PR diff `<ref>...HEAD`, composable with `--working` for branch + local WIP), `--working` (uncommitted changes vs `HEAD` + untracked), and `--staged` (staged index via `git show :<path>`).
- **Portability:** Pure `.cljc` core (no JVM-only APIs) behind thin Babashka/JVM host adapters so Squint JS remains viable later.

---

## Milestone 2 — Git Ref, Commit & Diff/PR Scoping (File-Level)

- [x] Implement `host/git.clj` — resolve affected non-deleted files (`--diff-filter=ACMR`, NUL-delimited `-z`) and read contents from the target Git object (`git cat-file blob <ref>:<path>`), Git index (`git cat-file blob :<path>`), or working tree (including untracked non-ignored files), mapping paths relative to `--root` and failing closed (`:solon/git-error`, exit `2`) on invalid repos/refs
- [x] Wire Git scoping into `api.clj` (`:commit`, `:diff`, `:base`, `:working?`, `:staged?`) and `cli.clj` (`--commit`, `--diff`, `--base`, `--working`, `--staged`), rejecting invalid flag combinations with exit `2`
- [x] Include active Git scope metadata in terminal, Markdown, EDN, and JSON reports (`core/report.cljc`)
- [x] **Verify:** Temporary-repo integration tests covering `--commit` (including root commits), `--diff` (two-dot, three-dot, and single-ref working-tree), `--base`, `--base --working`, `--working` (with untracked files), `--staged`, renames/deletes, subdirectory `--root`, `.gitignore`/`:ignore` filtering, disk cache reuse, and fail-closed invalid-ref errors

---

## Milestone 3 — Clojure Extractor, Fact Model & Symbol-Level Scopes

- [ ] Implement `core/facts.cljc` — normalized codebase fact schema and extractor capability declarations
- [ ] Implement `extractor/clojure.clj` using `clj-kondo` (namespace/require graph, var defs/usages, call graph, line/column locations) + `edamame`/`rewrite-clj` (exact AST & source slices)
- [ ] Support finer target scopes: `:public-fn`, `:fn`, and `:docstring`, surfacing exact `file:line:col` locations in findings and reports
- [ ] **Verify:** Fixture tests covering docstrings, `:choice` vertical-slice placement, private vs. public vars, multi-arity functions, macros, and exact file/line/column locations

---

## Milestone 4 — Deterministic Rules, Transitive Graph Rules & Plugin Seam

- [ ] Implement deterministic rules (e.g., module encapsulation: `domain/*/**` private to `domain/*`, require boundary enforcement)
- [ ] Implement hybrid transitive graph rules (classify direct DB/I/O via decision model, propagate reachability deterministically through the require/call graph)
- [ ] Extend Git diff/PR mode (`host/git.clj` + engine) to pull required surrounding graph context for changed files/symbols when graph rules are active
- [ ] Expose custom Pavlov bthread plugins and custom policy routers in `solon.edn`
- [ ] **Verify:** Integration tests + Pavlov model-checking tests confirming custom bthreads compose and short-circuit cleanly with declarative rules

---

## Milestone 5 — Standalone CLI Packaging, Additional Providers & Built-In Presets

- [ ] Package Solon for convenient standalone CLI installation (e.g., `bbin` / executable entrypoint) so `solon` can be invoked directly from any repository
- [ ] Extend `pavlov-ai` provider presets/config for additional local or chat/CLI decision backends as needed
- [ ] Ship out-of-the-box Clojure rule presets (purity & domain language, DB isolation, module encapsulation, vertical-slice placement, docstring discipline)
- [ ] **Verify:** Shared provider contract suite and preset smoke tests

---

## Milestone 6 (Future Phase) — Extra Context, Cross-File Rules & Squint Portability

- [ ] Design and implement extra background context separate from target `:scope` (e.g., reviewing `:public-fn` in light of its enclosing namespace, or pairing `domain/*.clj` with `domain/**/schema.clj` for schema-backed entity consistency)
- [ ] Update `docs/design.md` with settled contracts (git-scoping LSC, bthread event taxonomy, provider/cache contracts, findings/policy contracts) and Phase 2 extra-context / cross-file rule specifications
- [ ] Validate pure `.cljc` core compiles and passes tests under Squint JS with thin Node host adapters
