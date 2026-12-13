# Solon TODO

Remaining planned work beyond the current file-scoped declarative slice (config, gitignore selectors, `:noul`/`:score`/`:choice` + `:catalogs`, modular Pavlov engine, `pavlov-ai` integration, SHA-256 disk cache, terminal/Markdown/EDN/JSON reporters, CLI, and `api.clj`).

## Settled Decisions

- **Root namespace:** `tech.thomascothran.solon.*`
- **Provider abstraction:** Powered by `tech.thomascothran/pavlov-ai` (`ai/make-handler` + `pavlov.io/make-subscriber!`) with Malli-validated answers and Cognitect anomalies, supporting `:openrouter-decisions`, `:typesafe-decisions`, and `:solon/mock` (plus `--dry-run`) through one uniform non-blocking event seam.
- **Reusable catalogs:** Dedicated `:catalogs` map in `solon.edn` (e.g., `:catalogs {:domains {...}}`), referenced from `:choice` questions via `:options :domains`.
- **CLI exit codes:** `0` for `:pass` and `:warn` (`--strict` promotes `:warn` to `1`), `1` for `:fail`, `2` for config or runtime errors.
- **Portability:** Pure `.cljc` core (no JVM-only APIs) behind thin Babashka host adapters so Squint JS remains viable later.

---

## Milestone 2 — Clojure Extractor, Fact Model & Symbol-Level Scopes

- [ ] Implement `core/facts.cljc` — normalized codebase fact schema and extractor capability declarations
- [ ] Implement `extractor/clojure.clj` using `clj-kondo` (namespace/require graph, var defs/usages, call graph, line/column locations) + `edamame`/`rewrite-clj` (exact AST & source slices)
- [ ] Support finer target scopes: `:public-fn`, `:fn`, and `:docstring`, surfacing exact `file:line:col` locations in findings and reports
- [ ] **Verify:** Fixture tests covering docstrings, `:choice` vertical-slice placement, private vs. public vars, multi-arity functions, macros, and exact file/line/column locations

---

## Milestone 3 — Deterministic Rules, Transitive Graph Rules & Plugin Seam

- [ ] Implement deterministic rules (e.g., module encapsulation: `domain/*/**` private to `domain/*`, require boundary enforcement)
- [ ] Implement hybrid transitive graph rules (classify direct DB/I/O via decision model, propagate reachability deterministically through the require/call graph)
- [ ] Expose custom Pavlov bthread plugins and custom policy routers in `solon.edn`
- [ ] **Verify:** Integration tests + Pavlov model-checking tests confirming custom bthreads compose and short-circuit cleanly with declarative rules

---

## Milestone 4 — Diff/PR Mode, CLI Packaging, Additional Providers & Built-In Presets

- [ ] Implement `host/git.clj` (`--diff`, `--staged`, `--base`) targeting changed files/symbols while pulling required surrounding graph context
- [ ] Package Solon for convenient standalone CLI installation (e.g., `bbin` / executable entrypoint) so `solon` can be invoked directly from any repository
- [ ] Extend `pavlov-ai` provider presets/config for additional local or chat/CLI decision backends as needed
- [ ] Ship out-of-the-box Clojure rule presets (purity & domain language, DB isolation, module encapsulation, vertical-slice placement, docstring discipline)
- [ ] **Verify:** Temporary-repo git-diff tests and shared provider contract suite

---

## Milestone 5 (Future Phase) — Extra Context, Cross-File Rules & Squint Portability

- [ ] Design and implement extra background context separate from target `:scope` (e.g., reviewing `:public-fn` in light of its enclosing namespace, or pairing `domain/*.clj` with `domain/**/schema.clj` for schema-backed entity consistency)
- [ ] Update `docs/design.md` with settled contracts (bthread event taxonomy, provider/cache contracts, findings/policy contracts) and Phase 2 extra-context / cross-file rule specifications
- [ ] Validate pure `.cljc` core compiles and passes tests under Squint JS with thin Node host adapters
