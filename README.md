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

You can also:
- Gate `:score` questions on both score and confidence using a map predicate (e.g. `{:score [:< 3.0] :confidence [:>= 0.80]}`) in addition to shorthand vectors (`[:< 3.0]`).
- Combine multiple questions into a single rule-level `:verdict` using `:and`, `:or`, and `:not` (for example, allowing logging while forbidding other side effects — see [examples/basic/solon.edn](examples/basic/solon.edn)).

### Target Scopes (`:scope`)

By default, rules evaluate whole files (`:scope :file`). For Clojure/ClojureScript/Babashka projects (`.clj`, `.cljs`, `.cljc`, `.bb`), rules can target individual symbols or docstrings and report exact `file:line:col (symbol)` locations:

| `:scope` | Matched targets | `:content` sent to model | Finding location |
| :--- | :--- | :--- | :--- |
| `:file` *(default)* | Any matched file | Full file source | `path` |
| `:public-fn` | Public top-level callables (`defn`, `defmacro`, `defmulti`, `(def f (fn ...))`, custom `:lint-as` `defn`/`defmacro`); excludes `defn-`, `^:private`, and plain value `def` | Exact defining form source | `path:line:col (ns/var)` |
| `:fn` | All top-level callables (public + private) | Exact defining form source | `path:line:col (ns/var)` |
| `:docstring` | Every `ns` and every public callable in matched Clojure files | Docstring text (or `""` with `:missing-docstring? true` when absent) | Docstring literal `path:line:col (symbol)`, or defining form `path:line:col` when missing |

```clojure
{:rules
 [{:id :public-docstrings
   :scope :docstring
   :files ["src/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:helpful
    {:type :score
     :ask "Does this docstring clearly explain the symbol's purpose and contract?"
     :levels ["Missing or useless" "Vague" "Adequate" "Clear" "Excellent"]
     :warn {:score [:< 3.5] :confidence [:>= 0.70]}
     :fail {:score [:< 2.5] :confidence [:>= 0.80]}
     :message "Public namespaces and functions need clear docstrings."}}}

  {:id :ledger-slice-placement
   :scope :public-fn
   :files ["src/domain/ledger/**/*.clj"]
   :questions
   {:domain
    {:type :choice
     :ask "Which vertical slice does this public function belong to?"
     :options :domains
     :fail {:not :ledger :confidence [:>= 0.80]}
     :message "Public function belongs in another vertical slice."}}}]}
```

- **`clj-kondo` integration:** Pure `:file` configs never invoke `clj-kondo`. When any rule uses `:public-fn`, `:fn`, or `:docstring`, Solon runs in-process `clj-kondo.core/run!` if already on the JVM classpath, or shells out to the `clj-kondo` CLI on `PATH` (honoring `<root>/.clj-kondo/config.edn` `:lint-as` mappings). Missing `clj-kondo` fails closed with exit `2`.
- **`.cljc`, Git scopes, and parse errors:** Shared `.cljc` forms are deduplicated into one unit while distinct reader-conditional branches stay separate. Symbol scopes work identically with Git flags (`--commit`, `--diff`, `--base`, `--working`, `--staged`). Syntax/reader errors in a matched Clojure file fail closed (exit `1`, `:solon/parse-error`) without aborting valid sibling files.
- **Line-shift cache stability:** Decision-model `:state` and SHA-256 disk cache keys include `:symbol`, `:kind`, `:arglists`, and `:missing-docstring?` while omitting volatile `:location` line/column numbers — shifting a function down 20 lines still hits the disk cache while findings report the new exact `file:line:col`.

### Call-Filtered Function Selection (`:calls`)

Semantic rules can restrict symbol evaluation to functions that directly call (or reference) one or more qualified vars using `:calls`:

```clojure
{:rules
 [{:id :check-baz-callers
   :files ["src/a/b/**"]
   ;; :scope defaults to :fn when :calls is set (also supports :public-fn and :docstring)
   :calls ["foo.bar/baz" "next.jdbc.**/*"]
   :questions
   {:handles-errors
    {:type :noul
     :ask "Does this function handle errors returned by foo.bar/baz?"
     :warn [:< 0.70]
     :fail [:< 0.40]}}}]}
```

- **Pattern syntax & OR semantics:** `:calls` accepts a non-empty vector of var patterns using the same glob semantics as `:forbid-var-usages` (exact `ns/var`, single-segment `*`, or namespace `**`). A function is selected iff it matches `:files` and `:scope` and directly references at least one matching var (including aliased calls, `:refer` calls, higher-order references, and `(def f (fn ...))`).
- **Scope rules:** `:calls` defaults `:scope` to `:fn` and also supports `:public-fn` and `:docstring` (selecting only matching public functions' docstrings, excluding namespace docstrings). Combining `:calls` with `:scope :file`, deterministic `:check`, or `:graph` fails closed at config validation.
- **No full-repo graph overhead:** `:calls` requests only `:clojure/symbols` and `:clojure/var-usages` on files matching `:files` (no `:clojure/graph` load).

### External Context Documents (`:contexts`)

Decision models receive structured `:state` (`{:target {:path ... :scope ... :content ...}}`). When rules need authoritative background docs (such as domain guides or ADRs) without pasting them into `solon.edn`, declare reusable `:contexts` and opt in per rule via `:context`:

```clojure
{:contexts
 {:domains      {:file "docs/domains.md"}
  :all-domains  {:files ["docs/domains/*.md" "!docs/domains/wip-*.md"]}
  :domain-specs {:files {:billing  "docs/domains/billing.md"
                         :stocking "docs/domains/stocking.md"}}}

 :rules
 [{:id :billing-slice-placement
   :files ["src/**/domain/billing/**/*.clj"]
   :context [:domains :all-domains]
   ;; Or map form for aliasing / inline specs:
   ;; :context {:domains :domains :local {:file "docs/billing-local.md"}}
   :questions
   {:owner {:type :choice
            :ask "Which domain owns this file?"
            :options :domains
            :fail {:not :billing :p [:>= 0.80]}}}}]}
```

- Globbed `:files [...]` contexts resolve to a map keyed by normalized repo-relative path (e.g. `"docs/domains/billing.md"`).
- Context files are loaded from the **same source** as target code (`--commit`, `--base`, `--diff`, `--staged`, or working tree), included in the SHA-256 disk cache key (editing a doc invalidates only rules that attach it), and fail closed (exit `2`) if missing, empty, or outside `--root`.

### Deterministic & Hybrid Transitive Graph Rules

Solon supports pure **deterministic rules** (zero decision-model calls, no API key required) alongside **hybrid transitive graph rules** that classify direct leaves with a decision model and propagate reachability deterministically through the Clojure require or call graph:

```clojure
{:rules
 [;; 1. Deterministic module encapsulation (domain/*/** private to domain/*)
  {:id :domain-encapsulation
   :files ["src/**/*.clj"]
   :check {:type :module-encapsulation
           :module-pattern "src/**/domain/*"
           :public ["api.clj"]          ;; optional public files inside module dir; sibling <mod>.clj facade allowed by default
           :allow-from ["test/**/*.clj"]}
   :message "Internal namespaces under domain/<module>/** are private to that module."}

  ;; 2. Deterministic require boundary enforcement (:forbid-ns / :forbid-files + :allow-* overrides)
  {:id :domain-no-infra
   :files ["src/**/domain/**/*.clj"]
   :severity :fail
   :check {:type :forbid-requires
           :forbid-ns ["**.infra.**" "next.jdbc.**"]
           :allow-ns ["app.infra.protocol"]}}

  ;; 3. Deterministic forbidden var usages
  {:id :no-eval
   :files ["src/**/*.clj"]
   :check {:type :forbid-var-usages
           :forbid ["clojure.core/eval" "clojure.core/with-redefs"]}}

  ;; 4. Hybrid transitive graph rule (require graph or symbol-level :call graph)
  {:id :domain-no-db-io
   :files ["src/**/domain/**/*.clj"]
   :graph {:edges :require} ;; or :call with :scope :public-fn / :fn
   :questions {:does-db {:type :noul
                         :ask "Does this code perform direct DB/I/O?"
                         :fail [:>= 0.80]}}
   :message "Domain namespaces may not transitively reach DB/I/O."}]}
```

- **Deterministic rules** require no provider or API key and report exact `path:line:col (symbol)` violation sites.
- **Hybrid transitive graph rules** evaluate each distinct reachable leaf at most once (reusing cache + budget checks), suppress raw leaf classifications on non-root files, and emit concrete shortest-path dependency traces (e.g. `Trace: app.domain.orders -> app.service.billing -> app.infra.db`) on affected roots.

### Custom Pavlov Plugins & Policy Routers

Register custom Pavlov bthreads under `:plugins` and a custom policy router under `:policy` in `solon.edn` (qualified symbols resolved via `requiring-resolve`, failing closed with exit code `2` if unresolvable) or programmatically via `:plugins` / `:policy-fn` in `solon/check!`:

```clojure
{:plugins [{:id :short-circuit-guard
            :bthread my.app.solon-plugins/make-guard-bthread
            :config {:max-calls 10}}
           {:id :custom-audit
            :bthread my.app.solon-plugins/make-audit-bthread
            :await? true
            :capabilities #{:clojure/symbols}}]
 :policy {:router my.app.solon-plugins/route-policy
          :config {:max-warns 3}}
 :rules [...]}
```

- Guard plugins (`:await? false`, default) run alongside declarative rules, may block `:solon/cache-lookup`/`:solon/evaluate-model` and short-circuit units cleanly via `:solon/unit-skipped`, and may emit ad-hoc `:solon/finding` / `:solon/error` events.
- Awaited contributor plugins (`:await? true`) hold `:solon/units-settled` until they emit `:solon/plugin-completed` (or fail closed via `:solon/plugin-failed`).
- Custom policy routers receive `[results opts]` (with `:default-route` and `:config`) and fail closed if they throw or return an invalid policy result.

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

**Exit codes:** `0` for `:pass` (or `:warn` without `--strict`), `1` for `:fail` (or `:warn` with `--strict`), `2` for CLI usage, config, Git, extractor, or runtime errors.

*(Tip: `--mock-responses` EDN maps can be keyed by `[rule-id path symbol]`, `[rule-id symbol]`, `symbol`, `[rule-id path]`, `path`, `rule-id`, or `:default`.)*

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
- **Hunk-level symbol filtering:** In Git-scoped mode, symbol scopes (`:public-fn`, `:fn`, `:docstring`) automatically filter to definitions overlapping changed diff hunks rather than re-evaluating untouched functions in the same file.
- **Surrounding graph context:** When deterministic graph checks (`:module-encapsulation`, file-based `:forbid-requires`) or hybrid `:graph` rules are active in Git-scoped mode, Solon loads surrounding Clojure files from the exact same Git snapshot (commit, index, or working tree) so upstream callers affected by a downstream change are still caught.
- Active Git scope metadata is included in terminal, Markdown, EDN, and JSON reports.

### Library API (Babashka / Clojure)

Add Solon via `deps.edn` or `bb.edn` and invoke `tech.thomascothran.solon.api/check!` (full rule-set runs) or `tech.thomascothran.solon.api/evaluate!` (single ad-hoc typed decision call):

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

;; Ad-hoc typed decision call with fail-closed budget & Malli validation
(solon/evaluate!
  {:state {:symbol "app.ledger/post-entry" :source "(defn post-entry [ledger entry] ...)"}
   :questions {:pure? {:type :noul :ask "Is this function free of side effects?"}}
   :provider :openrouter})
```

---
