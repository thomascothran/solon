# Plan: JavaScript & TypeScript Extractor for Solon

**Status:** Implemented  
**Branch:** `typescript-extractor`  
**Goal:** Bring full symbol, import, call, JSDoc, and transitive-graph parity to JavaScript and TypeScript codebases (`.js`, `.jsx`, `.mjs`, `.cjs`, `.ts`, `.tsx`, `.mts`, `.cts`) while keeping pure Clojure repos free of Node dependencies and pure JS/TS repos free of `clj-kondo` dependencies.

---

## 1. Context & Motivation

Today, Solon already supports JS/TS files for `:scope :file` semantic rules and `:scope :file` `:forbid-patterns` checks. However, AST-backed features (`:public-fn`, `:fn`, `:docstring`, `:names`, `:calls`, `:forbid-requires`, `:module-encapsulation`, `:forbid-var-usages`, and `:graph`) are currently gated behind Clojure-only predicates (`facts/clojure-file?`, `:clojure/*` capabilities, and `extractor/clojure.clj`).

Because Solon's core rules and unit expansion (`core/facts.cljc`, `core/rules.cljc`) already operate on a plain normalized fact map (`:namespaces`, `:requires`, `:definitions`, `:var-usages`, `:errors`), adding JS/TS support requires:

1. Generalizing the core fact/selector seams to support multiple languages cleanly without breaking any existing Clojure APIs or plugins.
2. Adding a fast, self-contained **TypeScript Compiler API** extractor script (`ts.createSourceFile` + `ts.resolveModuleName`) invoked over JSON stdin/stdout by a thin Babashka/JVM host adapter (`extractor/typescript.clj`).

---

## 2. Extraction Workflow (Live Sequence Chart)

```lsc
lsc-alpha universal
  title Multi-language fact extraction for Clojure and JS/TS targets
  accDescr: Whenever Solon extracts code facts for a run that requires language analysis, the host dispatcher selects only the extractors matching target file extensions, runs the TypeScript Compiler API extractor over JSON stdin/stdout for JS/TS files against the active snapshot, normalizes and merges facts, and fails closed if a required runtime or parser is unavailable.

  actor caller as "API / CLI"
  participant host as "Host Extractor Dispatcher"
  participant clj as "Clojure Extractor (clj-kondo)"
  participant ts as "TS/JS Extractor (Node + typescript)"
  participant norm as "Core Facts Normalizer"

  var host.has_clj: bool
  var host.has_js_ts: bool
  var host.extract_ok: bool
  var ts.runtime_ok: bool

  activation on caller ->> host: extract_code_facts(files, all_files, capabilities, root)

  if host: has_clj
    host ->> clj: extract_clojure(clj_files, root)
    clj ->> host: clojure_facts
  end

  if host: has_js_ts
    host ->> ts: extract_ts_stdin_json(js_ts_files, snapshot_paths, tsconfig, capabilities)
    if ts: runtime_ok
      ts ->> host: raw_ts_facts_json
    else
      ts ->> host: extractor_error(missing_node_or_typescript)
    end
  end

  if host: extract_ok
    host ->> norm: merge_and_normalize(clojure_facts, raw_ts_facts_json)
    norm ->> host: unified_code_facts
    host ->> caller: extracted_facts(files, contexts, code_facts, changed_lines)
  else
    host ->> caller: fail_closed_exit_2
  end
```

### Plain-Language Reading

- Whenever the API/CLI requests code facts for a run needing language analysis, the host dispatcher must inspect matched file extensions and invoke the Clojure extractor only when Clojure files are targeted (`has_clj`) and the TS/JS extractor only when JS/TS files are targeted (`has_js_ts`).
- When JS/TS files are targeted, the host must invoke the Node + `typescript` extractor over JSON stdin/stdout with the active snapshot's file contents and paths (supporting working tree, `--commit`, `--diff`, `--base`, and `--staged`).
- If `node` or the `typescript` package is unavailable (`not runtime_ok`), the extractor must return an `extractor_error` and the host must fail closed with exit code `2`.
- Otherwise, the host must pass all extracted language facts to the core normalizer and return a unified, deterministically ordered fact map to the engine.

---

## 3. Key Design Decisions

### 3.1 Engine Choice: TypeScript Compiler API in Fast AST + Lexical Mode (v1)

We use Node + the `typescript` npm package (`ts.createSourceFile` + `ts.resolveModuleName` + lightweight lexical scope/import tracking) rather than `tree-sitter` or full `ts.createProgram`:

- **Why not `tree-sitter`?** Pure syntax only; no `tsconfig.json` path alias resolution, no barrel (`index.ts`) resolution, no import alias/scope tracking, and separate grammars per JS/TS/TSX dialect.
- **Why not full `ts.createProgram` / `TypeChecker` in v1?**
  - `createProgram` is slower (1–3s+ startup) and breaks on historical Git snapshots (`--commit`, `--base`, `--diff`) when `node_modules` differs from the working tree.
  - `createSourceFile` + `resolveModuleName` with an **in-memory `ModuleResolutionHost`** backed by Solon's snapshot file set parses strings directly in milliseconds, needs zero `node_modules/@types`, honors `tsconfig.json`/`jsconfig.json` `baseUrl` + `paths`, and gives exact AST + JSDoc spans.
  - Because it uses the official `typescript` API, an opt-in v2 `:typecheck? true` mode (for resolving method calls on dynamically typed instances like `const db = getDb(); db.query()`) can be layered on later without switching parsers.

### 3.2 Module IDs, Qualified Symbols, and Pattern Syntax

Clojure namespaces are dot-delimited and never contain `/`, so `ns/var` (e.g. `next.jdbc/execute!`) is unambiguous. In JS/TS, both repo-relative module paths (`src/infra/db.ts`) and scoped npm packages (`@prisma/client`, `lodash/fp`) contain `/`. Splitting on the first `/` would break `@prisma/client/PrismaClient`.

**Convention:**
- **Module IDs (`:ns`, `:from`, `:to`):**
  - Internal repo modules: normalized repo-relative path (e.g. `"src/infra/db.ts"`).
  - External packages & Node built-ins: specifier string (e.g. `"pg"`, `"node:fs"`, `"@prisma/client"`, `"lodash/fp"`).
- **Qualified symbol strings (`:symbol`):**
  - Use `#` as the module/member separator (matching JSDoc/TSDoc convention):
    - `"src/infra/db.ts#execute"`
    - `"src/service/orders.ts#OrderService.placeOrder"`
    - `"src/components/Button.tsx#default"`
    - `"@prisma/client#PrismaClient"`
    - `"node:fs#readFileSync"`
- **Structured usage fields stay unambiguous:** `:var-usages` already stores `:to-ns` (module ID) and `:to-var` (member/export name) separately, so matching never re-parses ambiguous slashes.
- **Pattern matching (`core/selector.cljc`):**
  - Keep existing Clojure dot-glob & `ns/var` semantics 100% unchanged.
  - Extend `var-matches-pattern?`, `symbol-matches-name-pattern?`, and `ns-matches-pattern?` to support:
    - `#` separator for `<module-pattern>#<member-pattern>` (matching `<module-pattern>` with path/glob matching and `<member-pattern>` with segment glob, e.g. `"node:fs#*"`, `"src/infra/**#execute*"`, `"@prisma/client#PrismaClient"`).
    - Bare names without `/` or `#` in `:names` (e.g. `"loadUser"`, `"*-handler"`, `"*Controller"`) match the symbol name directly across both Clojure and JS/TS.
    - Module patterns in `:forbid-requires` (`:forbid-ns` / `:allow-ns`) containing `/` or `:` (e.g. `"node:fs"`, `"node:*"`, `"@prisma/**"`, `"src/infra/**"`) match using path-glob semantics alongside existing Clojure dot-glob patterns.

### 3.3 Mapping JS/TS Constructs to Solon Scopes & Rules

| Solon Feature | JS / TS Mapping |
| :--- | :--- |
| `:scope :public-fn` | Exported top-level callables: `export function f()`, `export default function [f]()`, `export const f = (...) => ...`, `export const f = function() {}`, functions listed in `export { f }` / `module.exports`, and `public` methods on exported classes. |
| `:scope :fn` | All top-level callables (exported + non-exported) and class methods (including `private`, `#private`, and `protected`). |
| `:scope :docstring` | Leading file-level JSDoc (`/** ... */`) and JSDoc blocks attached to exported callables/methods, with exact `:doc-location` line/col spans. |
| `:names` | Matches bare function/method names (`"loadUser"`, `"*.handle"`, `"*-handler"`) or qualified `<path-glob>#<name-glob>` (`"src/handlers/**#*Handler"`). |
| `:calls` | Matches direct references/calls to imported symbols or local top-level symbols (`"src/infra/db.ts#execute"`, `"node:fs#*"`, `"@prisma/client#*"`). |
| `:forbid-requires` | Checks static ESM `import`, re-export `export ... from`, CommonJS `require("...")`, and static-literal dynamic `import("...")` against `:forbid-ns` (package/module specifiers) and `:forbid-files` (resolved repo paths). |
| `:module-encapsulation` | Extends `parse-module-path` to recognize JS/TS extensions (`.js`, `.jsx`, `.mjs`, `.cjs`, `.ts`, `.tsx`, `.mts`, `.cts`) and treat `<module>/index.<ext>` barrel files as module facades alongside sibling `<module>.<ext>` facades (configurable via `:allow-facade?` and `:public`). |
| `:forbid-var-usages` | Flags usages of forbidden imported/global symbols (e.g. `"node:child_process#exec*"`, `"global#eval"`, `"@prisma/client#*"`) with exact caller symbol and `line:col`. |
| `:graph` (`:require` / `:call`) | Builds transitive import graphs from resolved internal `:requires` and symbol call graphs from resolved internal `:var-usages`, reusing existing BFS propagation and shortest-path `:trace` rendering unchanged. |
| Git hunk filtering (`:changed-lines`) | Works automatically via exact 1-based `:location` spans on definitions and JSDoc blocks. |

### 3.4 Resolving `node` and `typescript` (Fail-Closed)

In `extractor/typescript.clj`, locate `typescript` in deterministic priority order:

1. Explicit option `:ts-module-path` / env `SOLON_TS_PATH`
2. Target repository's `<root>/node_modules/typescript` (via `createRequire` anchored at `<root>` — works out of the box in virtually all TS projects)
3. Solon-adjacent fallback `node_modules/typescript` (for non-TS / plain-JS projects that don't install `typescript` themselves)
4. Otherwise fail closed with `:solon/extractor-error` (`:extractor :typescript`, exit code `2`) and a clear remediation message.

---

## 4. Implementation Phases

### Phase 1 — Multi-Language Core Generalization (Pure `.cljc`, Zero Behavior Change for Clojure)

- **`src/tech/thomascothran/solon/core/facts.cljc`:**
  - Add `js-ts-extensions #{\".js\" \".jsx\" \".mjs\" \".cjs\" \".ts\" \".tsx\" \".mts\" \".cts\"}`, `js-ts-file?`, and `supported-code-file?` (Clojure or JS/TS).
  - Generalize internal target filtering in `resolve-single-rule-targets`, `select-code-files`, and `code-capabilities?` so rules targeting `.ts`/`.js` files are not dropped by `clojure-file?`.
  - Keep `:clojure` key in extracted facts (merging multi-language normalized facts under `:code` while preserving `:clojure` compatibility for plugins and existing tests).
  - Add `normalize-ts-analysis` (mirroring `normalize-clojure-analysis`) producing identical normalized maps with deterministic ordering and `facts/slice-source` verification.
- **`src/tech/thomascothran/solon/core/selector.cljc`:**
  - Add path/package-aware module matching and `#`-delimited qualified symbol matching in `ns-matches-pattern?`, `var-matches-pattern?`, and `symbol-matches-name-pattern?`.
- **`src/tech/thomascothran/solon/core/rules.cljc`:**
  - Update `parse-module-path` to recognize JS/TS extensions and `index.<ext>` barrel facades.
  - Replace hardcoded `facts/clojure-file?` filters in deterministic and graph rule evaluators with `facts/supported-code-file?`.
- **Tests:** All existing 81 tests continue passing unchanged + new selector/rules/facts unit tests for JS/TS module IDs, `#` patterns, and `index.ts` facades.

### Phase 2 — Bundled TypeScript Compiler API Extractor Script

- **`resources/solon/ts_extractor.mjs`** (zero build step, runs directly on Node 20+):
  - Reads JSON payload from stdin: `{ root, files: [{path, content}], snapshotPaths: [...], tsconfigPath?, capabilities }`.
  - Loads `typescript` via the resolution chain in §3.4.
  - Loads & parses `tsconfig.json` / `jsconfig.json` (when present in `root` or `files`) using `ts.parseConfigFileTextToJson` + `ts.parseJsonConfigFileContent` so `baseUrl` and `paths` aliases work accurately.
  - Constructs a virtual `ts.ModuleResolutionHost` checking `snapshotPaths` first (for Git snapshot accuracy!) before falling back to disk for `node_modules`.
  - For each file:
    - Parses with `ts.createSourceFile(path, content, ts.ScriptTarget.Latest, true, scriptKind)`.
    - Reports `parseDiagnostics` as structured parse errors (fail-closed per file).
    - Extracts imports/re-exports/`require()`/static dynamic `import()` and resolves targets.
    - Builds per-file lexical import table (named, aliased, default, namespace, CJS destructured/default) and top-level definition table.
    - Walks top-level function declarations, exported/non-exported arrow & function-expression variable declarations, and class methods, recording exact 1-based spans, visibility, formatted param signatures, and attached JSDoc text + spans.
    - Walks each callable's AST body tracking nested lexical scopes (block/function parameters & locals to avoid false positives on shadowed identifiers) and emits resolved `:var-usages` for:
      - direct calls/references to imported bindings (`runSql(...)`, `arr.map(runSql)`)
      - member accesses on namespace/default imports (`fs.readFileSync`, `db.query`)
      - intra-file calls to other top-level definitions (enabling `:graph {:edges :call}`)
      - global calls like `eval(...)` when unshadowed (`global#eval`).
  - Emits compact JSON to stdout.
- **Standalone Node test suite / fixtures** exercising ESM, CJS, TSX, JSDoc, `tsconfig` path aliases, re-exports, shadowing, and syntax errors.

### Phase 3 — Host Adapter & Engine Integration

- **`src/tech/thomascothran/solon/extractor/typescript.clj`:**
  - Mirror `extractor/clojure.clj`:
    - `extract-typescript-facts [{:keys [files all-files root capabilities ts-runner node-bin ts-module-path]}]`
    - Spawns `node` with `resources/solon/ts_extractor.mjs` (loaded via `clojure.java.io/resource` / temp copy when running from JAR/bbin).
    - Fails closed with `:solon/extractor-error` (exit `2`) on missing `node`, missing `typescript`, non-zero exit, or malformed JSON.
- **`src/tech/thomascothran/solon/api.clj`:**
  - Dispatch Clojure extractor only when targeted files include Clojure files; dispatch TS/JS extractor only when targeted files include JS/TS files.
  - Merge facts cleanly before passing to the Pavlov engine.
  - Expose `:ts-runner`, `:node-bin`, and `:ts-module-path` options in `api/check!` (parallel to `:kondo-runner` / `:kondo-bin`).

### Phase 4 — End-to-End Verification & Documentation

- **Unit & E2E Tests:**
  - `test/tech/thomascothran/solon/extractor/typescript_test.clj` — real Node + `typescript` extraction tests (skipped or asserted cleanly with mock runner if `typescript` unavailable, plus real live extraction test).
  - `test/tech/thomascothran/solon/api_test.clj` — E2E tests covering:
    - `:public-fn`, `:fn`, `:docstring` (JSDoc), `:names`, and `:calls` on `.ts`/`.tsx`/`.js`
    - `:forbid-requires` (with `tsconfig` alias + npm package), `:module-encapsulation` (with `index.ts` barrel), `:forbid-var-usages`, and scoped `:forbid-patterns`
    - `:graph {:edges :require}` and `:graph {:edges :call}` transitive taint tracing across TS modules
    - Git-scoped `--diff` hunk filtering on TS functions and snapshot import resolution
    - Polyglot repo with both `.clj` and `.ts` files in one `solon.edn`
    - Fail-closed parse error and missing-extractor error tests
- **Dev environment:** Add `typescript` to Solon's `devenv.nix` so local development and real Node + TypeScript tests run out of the box.
- **Docs:** Update `README.md` and `docs/design.md` with JS/TS rule examples, `#` symbol notation, and runtime prerequisites.

---

## 5. Verification Checklist

- [x] `npx -y mermaid-lsc@latest --check docs/plans/typescript-extractor.md` passes with 0 errors/warnings
- [ ] `clj-kondo --lint src test` passes with 0 errors/warnings
- [ ] `bb test` and `clojure -X:test` pass 100% (existing Clojure suite + new JS/TS unit & E2E tests)
- [ ] Live `bb solon` CLI run against a real TypeScript fixture repo (with `tsconfig.json`, aliases, JSDoc, barrel exports, and Git diff) produces exact `file:line:col (symbol)` findings and dependency traces
- [ ] Pure Clojure repo runs never spawn `node`; pure JS/TS repo runs never spawn `clj-kondo`

---

## 6. Settled Decisions

1. **`typescript` package resolution:** Check `SOLON_TS_PATH` / `:ts-module-path` → `<root>/node_modules/typescript` → Solon/global `node_modules/typescript`, failing closed with exit `2` (`:solon/extractor-error`) and an actionable install hint if absent. Never auto-download from npm at runtime. Add `typescript` to Solon's `devenv.nix` for local dev and tests.
2. **Qualified symbol separator:** Use `#` for JS/TS (`"src/infra/db.ts#execute"`, `"@prisma/client#PrismaClient"`, `"node:fs#readFileSync"`), keeping Clojure's `ns/var` unchanged and supporting bare names (`"loadUser"`, `"*-handler"`) uniformly across both languages.
3. **Class method naming & visibility:** Name methods `"<module>#<ClassName>.<methodName>"` (e.g. `"src/service/orders.ts#OrderService.placeOrder"`), with `:private? false` only when both the enclosing class is exported and the method is public (treating `private`, `#private`, and `protected` as `:private? true`).
