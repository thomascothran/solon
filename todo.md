# Solon TODO

Prioritized roadmap of features and improvements, ordered by implementation sequence.

---

## 1. Small Fixes

- [ ] **Label public functions correctly in `:graph {:edges :call}` rules (`core/rules.cljc`).** These rules tell the model `:scope :fn` for every function, even public ones. Ordinary `:fn` and `:public-fn` rules already send `:public-fn` for public functions. `build-call-graph` records `:private?`, but it does not reach the target sent to the model.
- [ ] **Run the hidden test in `api_test.clj`.** `json-config-discovery-and-execution-test` is defined twice, so the second definition replaces the first and the first never runs. Rename one.

---

## 2. Code Context Through Multimethods (`:contexts` with `:type`)

Let rules send the model related code, such as a function's callees, through the existing `:contexts` / `:context` options. Each kind of context is a multimethod method, so anyone can add one from their own project without editing Solon.

- [ ] **Define the multimethods (new public namespace `tech.thomascothran.solon.context`):**
  - Both dispatch on the context spec's `:type`:
    ```clojure
    (defmulti build-context
      "Return the data the model should see for one target."
      (fn [spec _input] (:type spec)))   ; input: {:target :content :facts}

    (defmulti required-capabilities
      "Return the extractor capabilities this context needs."
      :type)
    (defmethod required-capabilities :default [_] #{})
    ```
  - `build-context` has no default method: an unknown `:type` is an error.
  - Solon's own types are ordinary methods, with no separate built-in list: `:callees` and `:callers` (with `:hops`, default `1`) and `:ns-form`.
  - `:callees` and `:callers` return each function's path, symbol, arglists, docstring, and source. Filtering and trimming are done by writing another method that calls `build-context`, not by adding options.
- [ ] **Configure them as named contexts (`core/config.cljc`, `core/config/schema.cljc`):**
  - Rules pick them by name alongside documents. Existing `:file`, `:files`, and `:text` contexts keep working unchanged:
    ```clojure
    {:contexts
     {:helpers {:type :callees :hops 1}
      :billing {:type :my.app.solon/billing-callees :hops 1}
      :errors  {:file "docs/errors.md"}}
     :rules
     [{:id :handles-all-failures
       :scope :fn
       :context [:helpers :errors]
       :questions {...}}]}
    ```
  - Pass every other key in the spec through to the method. In `solon.json`, `:type` is a string such as `"my.app.solon/billing-callees"`.
- [ ] **Load methods from other projects (`api.clj`):**
  - For a namespaced `:type`, `require` its namespace before dispatching: `:my.app.solon/billing-callees` loads `my.app.solon`, which must be on the classpath.
  - A namespace that fails to load, or a `:type` with no method, is a config error (exit `2`) that names the context.
- [ ] **Build context for each target (`core/facts.cljc`, `core/decisions.cljc`):**
  - Add `required-capabilities` of each rule's contexts to the rule's own, so the whole repository is analyzed only when a context needs it, including in Git-scoped runs.
  - Put each result under its name in `:state` `:context`. The cache and call sharing already compare the whole state.
  - If a method throws, report an error for that rule and target, and do not call the model.
  - Solon's methods must handle call cycles, return entries in a stable order, and leave out line and column numbers, so cache keys stay stable. Document that other methods must return the same output for the same input.
- [ ] **Protect answer accuracy:**
  - Code context is opt-in per rule. Related code is a strong distractor: in a one-off trial, adding a DB-writing caller to a pure function's state moved "Does this code perform I/O?" from 0.01 to 0.45.
  - Document that questions on these rules should name `target.content` or `context.<name>` rather than say "this code" (naming `target.content` stayed at 0.01).
- [ ] **Verify:**
  - Extension test: a method defined in a test namespace outside Solon's own namespaces, loaded from config by its `:type`, that also calls `build-context` for `:callees`.
  - Tests for `:callees` and `:callers` across Clojure, JS/TS, and Java, one and several hops, call cycles, `:ns-form`, cache invalidation when a callee changes, Git-scoped runs, no whole-repository analysis when no context needs it, and each error case.
  - Document the multimethods in the README and `docs/design.md`.

---

## 3. Barriers / Sanitizers for `:graph` Rules (`:barrier` / `:stop-when`)

- [ ] **Config schema & validation (`core/config.cljc`):**
  - Extend `:graph` rule specs with an optional `:barrier` (or `:stop-when`) clause supporting:
    - **Deterministic barriers:** matching approved call guards (e.g. `:calls ["app.auth/require-role!"]`), namespace/path boundary patterns (`:ns`, `:files`), or symbol name patterns (`:names`).
    - **Semantic decision-model barriers:** a typed question + predicate (e.g. *"Does this function isolate, validate, or translate the downstream side effect behind an approved boundary?"*) evaluated lazily only on candidate intermediate nodes along paths reaching a flagged leaf.
- [ ] **Barrier-aware BFS propagation (`core/rules.cljc`, `core/engine/graph_rule.cljc`):**
  - Stop propagation along edges that pass through a satisfied barrier node, while still reporting any *unbarriered* shortest-path `:trace` from root to flagged leaf (e.g. if one path is guarded and a sibling path bypasses the guard, report the unguarded path).
  - Reuse per-question caching, coalescing, and fail-closed budget checks for semantic barrier evaluations.
- [ ] **Verify:**
  - Unit, Pavlov model-checking, and E2E tests covering: deterministic barriers, semantic barriers, diamond graphs (one guarded path + one unguarded path), cycle handling, and shortest-path `:trace` accuracy across `:edges :require` and `:edges :call`.

---

## 4. Fixture-Based Rule Calibration (`solon calibrate` / `:examples`)

- [ ] **Fixture declarations (`core/config.cljc`):**
  - Support labeled rule examples inline (`:examples {:pass [...] :fail [...]}`) or via external fixture directories/files (`:fixtures "solon-fixtures/<rule-id>"`), supporting both `:file` and symbol-scoped targets.
- [ ] **Calibration runner & reporting (`core/calibrate.cljc`, `api.clj`, `cli.clj`):**
  - Add `solon/calibrate!` and `bb solon calibrate` (or `--calibrate`) to evaluate declared fixtures against the configured decision model/provider.
  - Compute per-rule and per-question score distributions, true/false positives & negatives, precision/recall, separation margins, and flag miscalibrated `:warn`/`:fail` thresholds (with suggested cutoffs when classes are separable).
  - Exit non-zero when fixtures fail expected verdicts so calibration can run in CI when tuning `:ask` prompts or upgrading models (e.g. `jev-1.14` → `jev-1.16`).
- [ ] **Verify:**
  - Deterministic mock-provider unit tests + CLI tests covering passing/failing fixtures, threshold recommendations, `:noul`/`:choice`/`:score` + compound `:verdict` rules, and fail-closed invalid fixture errors.

---

## 5. SARIF Output Format (`--format sarif`)

- [ ] **SARIF 2.1.0 formatter (`core/report.cljc`, `cli.clj`, `api.clj`):**
  - Add `:sarif` to `report/valid-formats` and wire `--format sarif` through `cli.clj` and `api.clj`.
  - Emit valid SARIF 2.1.0 JSON mapping:
    - `runs[].tool.driver.rules` from configured rules (`id`, `shortDescription`, default severity).
    - `runs[].results` with exact `physicalLocation` (`artifactLocation.uri`, `region.startLine`/`startColumn`/`endLine`/`endColumn`), level (`error` / `warning`), rule ID, message, and deterministic partial fingerprints.
    - `:graph` dependency `:trace` hops as `codeFlows` / `relatedLocations`.
- [ ] **Verify:**
  - Pure formatter tests validating deterministic SARIF 2.1.0 structure for semantic findings, deterministic findings, `:graph` traces, parse errors, and zero-finding runs, plus CLI `--format sarif` integration test.

---

## 6. Fast `--files` Target Flag & Coding-Agent Hook Mode

- [ ] **Explicit file-list scoping (`cli.clj`, `api.clj`, `host/fs.clj`):**
  - Add `--files <path...>` (repeatable or comma/space-separated) to `cli.clj` and `:files` option to `api/check!`.
  - Evaluate only the specified files (validating safe repo-relative paths inside `--root` and respecting `.gitignore` / `:ignore`), loading surrounding files only when an active rule requires graph capabilities (`:graph`, `:module-encapsulation`, or a context such as `:callees`).
  - Reject invalid combinations with Git scope flags (`--commit`, `--diff`, `--base`, `--working`, `--staged`) fail-closed with exit `2`.
- [ ] **Coding-agent post-edit hook docs/recipe (`README.md` / `examples/`):**
  - Document a lightweight `PostToolUse` hook adapter (Claude Code / Codex) invoking `bb solon --files <edited-file> --format json` for sub-second post-edit guardrails.
- [ ] **Verify:**
  - CLI + API tests for single and multiple `--files`, path-traversal rejection (exit `2`), conflict rejection with Git flags, surrounding graph loading when needed, and zero unnecessary extraction on untouched files.

---

## 7. Config Files in Other Parts of the Repository (`:include-configs`)

- [ ] **Load and merge included configs (`api.clj`, `core/config.cljc`):**
  - Let the top-level config name other `solon.edn` / `solon.json` files, by path or glob, and merge them into one config before validation, e.g.:
    ```clojure
    {:include-configs ["services/*/solon.edn" "libs/billing/solon.json"]
     :rules [...]}
    ```
  - EDN and JSON files can include each other's format.
- [ ] **Apply these merge rules:**
  - **Paths:** an included file's `:files`, `:ignore`, and context paths are relative to its own directory. In `services/billing/solon.edn`, `"src/**/*.clj"` matches files under `services/billing/src/`.
  - **Ignore:** an included file's `:ignore` affects only the rules in that file.
  - **Name clashes:** two files defining the same rule `:id`, catalog, context, or plugin is a config error that names both files.
  - **Global settings:** only the top-level file can set `:provider`, `:cache`, or `:policy`. Setting one in an included file is a config error.
  - **Nesting:** an included file cannot have its own `:include-configs` in the first version. Doing so is a config error.
- [ ] **Fail closed:** a missing or invalid file, a glob that matches nothing, or a path outside `--root` is a config error (exit `2`) that names the file.
- [ ] **Verify:**
  - Tests covering EDN and JSON includes, globs, relative paths, name clashes, each fail-closed case, and Git-scoped runs, plus the published JSON Schema and README.

---

## Backlog / Later

- [ ] **Optional `ast-grep` / tree-sitter extractor & sub-function scopes**
  - Add an optional `ast-grep` (or tree-sitter) extractor to `extractor.registry` to unlock multi-language structural support beyond Clojure, JS/TS, and Java (Python, Go, Rust, SQL, etc.) without writing a bespoke compiler-API extractor per language.
  - Support fine-grained sub-function AST scopes / selectors (e.g. call expressions, JSX elements, `try`/`catch` blocks, route handlers, SQL query literals) so semantic and deterministic rules can target exact AST nodes rather than whole files or top-level functions.

- [ ] **Deterministic pre-filters on semantic rules & decision-model triage on deterministic checks**
  - Add a cheap `:matches` regex/AST pre-filter on semantic rules to skip model calls when a target doesn't contain the relevant construct.
  - Allow an optional `:triage` / `:verify` decision-model stage on deterministic `:check` rules (e.g. `:forbid-patterns`) so deterministic scanning finds candidate sites at zero cost and the decision model only adjudicates hits to suppress false positives.

- [ ] **Baseline / ratchet mode & auditable inline suppressions**
  - Support `--write-baseline` and `--baseline <file>` fingerprinted by symbol/content hash so teams can adopt Solon incrementally on legacy repos and fail CI only on new violations.
  - Support explicit inline suppressions (e.g. `; solon-allow :rule-id "reason"`) with optional required rationale strings.

- [ ] **Per-rule providers & uncertainty escalation**
  - A rule's `:model` already overrides the default, but it is undocumented, and a rule's `:provider` is silently ignored. Document `:model`, support `:provider`, and add optional two-stage cascades (screen with a fast/cheap decision model, escalate to a stronger model only when probability falls in a configurable uncertain band such as `0.35..0.65`).

- [ ] **Churn-weighted tech-debt ranking mode (`--rank`)**
  - Combine `:score` rule outputs with recent Git commit churn (`host.git`) to emit a prioritized refactoring leaderboard alongside pass/fail CI gating.
