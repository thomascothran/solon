# Solon TODO

Prioritized roadmap of features and improvements, ordered by implementation sequence.

---

## 1. Cross-Rule Request Coalescing & Per-Question Caching

- [x] **Per-question cache granularity (`core/engine/cache.cljc`, `cache/fs.clj`):**
  - Partition cache entries by `(provider, model, state-hash, question-spec-hash)` rather than per whole rule so adding or editing one question does not invalidate cached answers for unchanged sibling questions.
  - Keep volatile `:location` (line/col) excluded from `:state` hashing so line-shift cache stability is preserved.
- [x] **Cross-rule request coalescing (`core/engine/orchestrator.cljc`, `core/decisions.cljc`):**
  - Group all cache-missed semantic questions across rules (and `:graph` leaves) that share the same normalized `:state` hash (same target + same resolved `:context` + same `:include-context` payload) into a single Decisions API call (chunking cleanly at the 256-question wire limit).
  - Namespace wire question keys internally (e.g. by `[rule-id q-id]`), validate all responses fail-closed via Malli, fan answers back out to each rule's verdict/predicate evaluation, and write individual per-question cache entries.
  - Enforce pre-flight fail-closed byte/char budgets on the coalesced payload (falling back or failing closed deterministically if a coalesced request would exceed transport limits).
- [x] **Verify:**
  - Unit, Pavlov model-checking, and disk-cache tests confirming: multiple rules targeting the same file/symbol + context emit 1 provider call; editing one question hits cache for unchanged sibling questions; mock responses, budgets, guard plugins (`:solon/unit-skipped`), and error isolation continue to work cleanly.
- [x] **Never widen state to form a batch:** only rules whose `:state` and model are already identical share a call. Unrelated state lowers accuracy; unrelated questions do not.

### Follow-ups

- [ ] **Enforce the model's token limits before calling.** Jev allows 32k tokens for state plus any one question and 64k per request, but `check-budget` only stops at 512,000 bytes. Batches are already capped so they cannot push a request that fits past 64k; a single oversized file still gets through to the provider. Must allow for the opt-in long-context header (262k).
- [ ] **Decide whether to normalize state that differs only in labels.** `:fn` and `:public-fn` rules on the same function do not share a call because `:scope` is in the state, and `:graph {:edges :require}` leaves do not share with `:file` rules because they add the namespace as `:symbol`. Normalizing would save calls but changes what the model sees, so compare answers first.

---

## 2. Configurable N-Hop Graph Context Injection (`:include-context`)

- [ ] **Config schema & validation (`core/config.cljc`, `core/facts.cljc`):**
  - Add opt-in `:include-context` on symbol-scoped rules (`:public-fn`, `:fn`, `:docstring`), e.g.:
    ```clojure
    :include-context {:ns-form? true
                      :callees {:hops 1 :signatures-only? true}
                      :callers {:hops 0}}
    ```
  - Make hop depth configurable via `:hops` (defaulting to `1` when `:callees`/`:callers` is enabled, supporting `0..N`), with format controls (`:signatures-only?`, `:docstrings-only?`, or full body) to keep payload size tight on deeper hops.
  - Derive required extractor graph capabilities automatically (`core/facts.cljc`) so rules using `:include-context` request surrounding graph facts in Git-scoped runs too.
- [ ] **Protect answer accuracy:**
  - Keep `:include-context` opt-in per rule. Related code is a strong distractor: in a one-off trial, adding a DB-writing caller to a pure function's state moved "Does this code perform I/O?" from 0.01 to 0.45.
  - Document that questions on these rules should name `target.content` rather than say "this code" (that wording stayed at 0.01), and consider a config warning.
- [ ] **Deterministic graph context builder (`core/rules.cljc`, `core/decisions.cljc`):**
  - Traverse normalized `:definitions` and `:var-usages` across Clojure, JS/TS, and Java with cycle protection (`visited` set), hop-distance metadata, and canonical deterministic sorting (so SHA-256 cache keys stay stable).
  - Attach the extracted structural context cleanly inside the structured `:state` sent to the decision model (omitting volatile line/column numbers from cached state) and enforce fail-closed budget checks without silent truncation.
- [ ] **Verify:**
  - Unit + integration tests across Clojure, JS/TS, and Java covering: `:ns-form?`, 1-hop vs multi-hop `:callees`/`:callers`, cyclic call graphs, `:signatures-only?` vs full source, cache invalidation when a callee changes, Git-scoped surrounding graph loading, and budget overflow fail-closed behavior.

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
  - Exit non-zero when fixtures fail expected verdicts so calibration can run in CI when tuning `:ask` prompts or upgrading models (e.g. `jev-1.14` → `jev-1.15` / `pplx-decider`).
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
  - Evaluate only the specified files (validating safe repo-relative paths inside `--root` and respecting `.gitignore` / `:ignore`), loading surrounding files only when an active rule requires graph capabilities (`:graph`, `:module-encapsulation`, `:include-context`).
  - Reject invalid combinations with Git scope flags (`--commit`, `--diff`, `--base`, `--working`, `--staged`) fail-closed with exit `2`.
- [ ] **Coding-agent post-edit hook docs/recipe (`README.md` / `examples/`):**
  - Document a lightweight `PostToolUse` hook adapter (Claude Code / Codex) invoking `bb solon --files <edited-file> --format json` for sub-second post-edit guardrails.
- [ ] **Verify:**
  - CLI + API tests for single and multiple `--files`, path-traversal rejection (exit `2`), conflict rejection with Git flags, surrounding graph loading when needed, and zero unnecessary extraction on untouched files.

---

## Backlog / Later

- [ ] **Optional `ast-grep` / tree-sitter extractor & sub-function scopes**
  - Add an optional `ast-grep` (or tree-sitter) extractor to `extractor.registry` to unlock multi-language structural support beyond Clojure and JS/TS (Python, Go, Rust, Java, SQL, etc.) without writing a bespoke compiler-API extractor per language.
  - Support fine-grained sub-function AST scopes / selectors (e.g. call expressions, JSX elements, `try`/`catch` blocks, route handlers, SQL query literals) so semantic and deterministic rules can target exact AST nodes rather than whole files or top-level functions.

- [ ] **Deterministic pre-filters on semantic rules & decision-model triage on deterministic checks**
  - Add a cheap `:matches` regex/AST pre-filter on semantic rules to skip model calls when a target doesn't contain the relevant construct.
  - Allow an optional `:triage` / `:verify` decision-model stage on deterministic `:check` rules (e.g. `:forbid-patterns`) so deterministic scanning finds candidate sites at zero cost and the decision model only adjudicates hits to suppress false positives.

- [ ] **Baseline / ratchet mode & auditable inline suppressions**
  - Support `--write-baseline` and `--baseline <file>` fingerprinted by symbol/content hash so teams can adopt Solon incrementally on legacy repos and fail CI only on new violations.
  - Support explicit inline suppressions (e.g. `; solon-allow :rule-id "reason"`) with optional required rationale strings.

- [ ] **Per-rule model routing & uncertainty escalation**
  - Allow per-rule `:provider` / `:model` overrides in `solon.edn` and optional two-stage cascades (screen with a fast/cheap decision model, escalate to a stronger model only when probability falls in a configurable uncertain band such as `0.35..0.65`).

- [ ] **Churn-weighted tech-debt ranking mode (`--rank`)**
  - Combine `:score` rule outputs with recent Git commit churn (`host.git`) to emit a prioritized refactoring leaderboard alongside pass/fail CI gating.
