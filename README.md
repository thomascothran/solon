# Solon

**Solon** is a codebase policy engine that lays down the law for your codebase. Declare rules like "no side effects in your business rules", and Solon combines deterministic static analysis with System 1 decision models such as [Jev](https://typesafe.ai/blog/introducing-system-one-models-and-jev) to judge whether your code violates your rules.

Examples of what you can do:

- Verify architectural boundaries. For example, enforce CQRS rules.
- Judge whether your domain data has a consistent shape. You don't need to use Solon to declare your domain schemas. However, you can use Solon to check whether your business rules *use* that schema.
- Ensure that your docstrings are consistent with the code. Or ensure that the docstring articulates the "what?" and "why?" but not the "how?".

Traditional linters excel at syntax and local static patterns, but cannot tell whether a docstring explains *what* rather than *how*, whether a `rules.clj` file speaks in domain language rather than implementation jargon, or whether a business function belongs in the `billing` or `ledger` vertical slice. Generative LLMs, meanwhile, are slow, non-deterministic, prone to prose drift, and hard to trust as CI gates.

---

## Usage

### Writing Rules (`solon.edn`)

Create a `solon.edn` file at your project root. A single configuration can combine semantic rules (`:noul`, `:choice`, and `:score` questions with calibrated `:warn`/`:fail` thresholds where `:fail` always takes precedence over `:warn`), scoped symbol/call selection, external context documents, hybrid transitive graph rules, and pure deterministic checks:

```clojure
{:provider {:type :openrouter
            :model "typesafe/jev-1.16"}

 ;; Reusable option catalogs for :choice questions
 :catalogs
 {:cqrs {:commands "Write operations that mutate state or emit side effects"
         :queries  "Read-only projections and lookups with no state mutation"
         :domain   "Pure business rules and data transformations"}}

 ;; Reusable external docs attached to rules via :context.
 ;; Loaded from the same Git snapshot as target code and included in the disk cache key.
 :contexts
 {:architecture {:file "docs/architecture.md"}
  :adrs         {:files ["docs/adr/*.md" "!docs/adr/draft-*.md"]}
  ;; Also supports keyed file maps {:files {:billing "docs/domains/billing.md"}}
  ;; or inline {:text "..."}.
  }

 :rules
 [;; 1. Architectural boundary (CQRS): queries must be read-only
  ;;    Default :scope is :file (evaluates whole matched files).
  {:id :cqrs-queries-read-only
   :files ["src/**/queries/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:mutates-state
    {:type :noul
     :ask "Does this query code mutate state, perform writes, or trigger side effects?"
     :warn [:>= 0.55]
     :fail [:>= 0.80]
     :message "Query namespaces must be read-only."}}}

  ;; 2. Docstring discipline scoped to public functions (:scope :public-fn)
  ;;    Other scopes: :file (default), :fn (public + private), :docstring (docstring text only, incl. ns).
  ;;    :public-fn sends the defining form so the model can judge docstring + body together.
  {:id :docstring-discipline
   :scope :public-fn
   :files ["src/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:matches-code
    {:type :noul
     :ask "Is this function's docstring accurate and consistent with what the code actually does?"
     :warn [:< 0.70]
     :fail [:< 0.40]
     :message "Docstrings must accurately reflect the code."}

    ;; :score thresholds accept a shorthand vector ([:< 2.0]) or a {:score ... :confidence ...} map.
    :explains-what-not-how
    {:type :score
     :ask "How well does this docstring explain what the function does and why to use it, rather than narrating implementation details?"
     :levels ["Only describes low-level implementation details"
              "Mostly implementation details"
              "Mix of purpose and implementation details"
              "Mostly explains what and why"
              "Clearly explains what and why without leaking how"]
     :warn {:score [:< 3.5] :confidence [:>= 0.70]}
     :fail [:< 2.0]}}}

  ;; 3. Layer placement (:choice with :catalogs + external :context documents)
  {:id :cqrs-command-placement
   :files ["src/**/commands/**/*.clj" "!src/**/*_test.clj"]
   :context [:architecture :adrs]
   ;; Or map form for aliasing / inline specs:
   ;; :context {:arch :architecture :local {:file "docs/commands.md"}}
   :questions
   {:layer
    {:type :choice
     :ask "Which CQRS layer does this file belong to?"
     :options :cqrs
     :warn {:not :commands :p [:>= 0.55]}
     :fail {:not :commands :p [:>= 0.80]}
     :message "Files under commands/ should belong to the :commands layer."}}}

  ;; 4. Call-filtered function selection (:calls)
  ;;    Evaluates only functions directly referencing any matching var pattern (OR semantics).
  ;;    :scope defaults to :fn when :calls is set (also supports :public-fn and :docstring).
  {:id :db-call-error-handling
   :files ["src/**/*.clj" "!src/**/*_test.clj"]
   :calls ["next.jdbc.**/*" "app.db/execute!"]
   :questions
   {:handles-errors
    {:type :noul
     :ask "Does this function handle database errors or failures appropriately?"
     :warn [:< 0.70]
     :fail [:< 0.40]
     :message "Functions calling DB operations must handle failures explicitly."}}}

  ;; 5. Compound rule-level :verdict (:and, :or, :not across multiple questions)
  {:id :no-io-except-logging
   :files ["src/**/service/**/*.clj" "!src/**/*_test.clj"]
   :questions
   {:does-io      {:type :noul :ask "Does this code perform I/O (network, filesystem, database, clock)?"}
    :logging-only {:type :noul :ask "Is all I/O in this code limited strictly to logging or telemetry?"}
    :feature-flag {:type :noul :ask "Is this I/O strictly a read-only feature-flag check?"}}
   :verdict
   {:warn [:and [:>= :does-io 0.50] [:not [:or [:>= :logging-only 0.70] [:>= :feature-flag 0.70]]]]
    :fail [:and [:>= :does-io 0.80] [:not [:or [:>= :logging-only 0.60] [:>= :feature-flag 0.60]]]]}
   :message "Service modules may not perform direct I/O other than logging or feature-flag reads."}

  ;; 6. Hybrid transitive graph rule (:graph)
  ;;    Classifies reachable leaves with the decision model, then propagates findings
  ;;    deterministically through the :require graph (or :call graph with :scope :public-fn / :fn).
  {:id :domain-no-db-io
   :files ["src/**/domain/**/*.clj"]
   :graph {:edges :require}
   :questions
   {:does-db
    {:type :noul
     :ask "Does this code perform direct DB or network I/O?"
     :fail [:>= 0.80]}}
   :message "Domain namespaces may not transitively reach DB or network I/O."}

  ;; 7-10. Pure deterministic rules (:check — zero decision-model calls, no API key required)

  ;; Module encapsulation: domain/<module>/** internals are private to <module>
  {:id :domain-encapsulation
   :files ["src/**/*.clj"]
   :check {:type :module-encapsulation
           :module-pattern "src/**/domain/*"
           :public ["api.clj"]          ;; optional; sibling <mod>.clj facade allowed by default
           :allow-from ["test/**/*.clj"]}
   :message "Internal namespaces under domain/<module>/** are private to that module."}

  ;; Require boundary enforcement (:forbid-ns / :forbid-files + :allow-* overrides)
  {:id :domain-no-infra
   :files ["src/**/domain/**/*.clj"]
   :severity :fail
   :check {:type :forbid-requires
           :forbid-ns ["**.infra.**" "next.jdbc.**"]
           :allow-ns ["app.infra.protocol"]}}

  ;; Forbidden var usages (exact ns/var, single-segment *, or namespace **)
  {:id :no-eval
   :files ["src/**/*.clj"]
   :check {:type :forbid-var-usages
           :forbid ["clojure.core/eval" "clojure.core/with-redefs"]}}

  ;; Closed-over locals: each step of a scenario uses only its own locals
  {:id :scenario-steps-use-state
   :files ["src/**/*.clj"]
   :check {:type :forbid-closed-over-locals
           :calls ["tech.thomascothran.pavlov.bthread/scenario"]
           :arg 0}                      ;; optional; the first argument by default
   :message "A scenario step reads what it uses from :state or :event."}

  ;; Forbidden regex patterns across :file (any extension), :fn, :public-fn, or :docstring
  ;; (also supports :names / :calls selectors when symbol-scoped)
  {:id :no-throw-in-handlers
   :files ["src/**/*.clj"]
   :names ["**/*-handler*"]
   :check {:type :forbid-patterns
           :forbid ["\\(throw\\b"]}
   :message "Handlers must return anomaly events instead of throwing."}]}
```

See [examples/basic/solon.edn](examples/basic/solon.edn) for a minimal runnable example with mock responses.

#### Target Scopes (`:scope`)

By default, rules evaluate whole files (`:scope :file`). For Clojure/ClojureScript/Babashka projects (`.clj`, `.cljs`, `.cljc`, `.bb`), rules can target individual symbols or docstrings and report exact `file:line:col (symbol)` locations:

| `:scope` | Matched targets | `:content` sent to model | Finding location |
| :--- | :--- | :--- | :--- |
| `:file` *(default)* | Any matched file | Full file source | `path` |
| `:public-fn` | Public top-level callables (`defn`, `defmacro`, `defmulti`, `(def f (fn ...))`, custom `:lint-as` `defn`/`defmacro`); excludes `defn-`, `^:private`, and plain value `def` | Exact defining form source | `path:line:col (ns/var)` |
| `:fn` | All top-level callables (public + private) | Exact defining form source | `path:line:col (ns/var)` |
| `:docstring` | Every `ns` and every public callable in matched Clojure files | Docstring text (or `""` with `:missing-docstring? true` when absent) | Docstring literal `path:line:col (symbol)`, or defining form `path:line:col` when missing |

- **`clj-kondo` integration:** Pure `:file` configs never invoke `clj-kondo`. When any rule uses `:public-fn`, `:fn`, `:docstring`, or a `:check` other than `:forbid-patterns`, Solon runs in-process `clj-kondo.core/run!` if already on the JVM classpath, or shells out to the `clj-kondo` CLI on `PATH` (honoring `<root>/.clj-kondo/config.edn` `:lint-as` mappings). Missing `clj-kondo` fails closed with exit `2`.
- **`.cljc`, Git scopes, and parse errors:** Shared `.cljc` forms are deduplicated into one unit while distinct reader-conditional branches stay separate. Symbol scopes work identically with Git flags (`--commit`, `--diff`, `--base`, `--working`, `--staged`). Syntax/reader errors in a matched Clojure file fail closed (exit `1`, `:solon/parse-error`) without aborting valid sibling files.
- **Line-shift cache stability:** Decision-model `:state` and SHA-256 disk cache keys include `:symbol`, `:kind`, `:arglists`, and `:missing-docstring?` while omitting volatile `:location` line/column numbers — shifting a function down 20 lines still hits the disk cache while findings report the new exact `file:line:col`.
- **Shared model calls:** Rules whose decision-model `:state` is identical (same target, scope, `:context`, and model) send their questions in one call, and each question is cached separately, so editing one question re-asks only that one. Solon never merges *different* states: unrelated context makes decision models less accurate. See [`docs/design.md`](docs/design.md#sharing-one-model-call-between-rules).

#### Closed-Over Locals (`:forbid-closed-over-locals`)

For calls to the vars matching `:calls`, argument `:arg` must be a vector written in the call, and each item of that vector may only use locals bound inside the item itself. An item may be the name of a top-level function. Namespaced keywords, top-level vars, and the call's other arguments are not restricted.

It is decided from clj-kondo's analysis of where locals are bound and used, not from linter findings, so it needs no linter turned on and no hook installed. An argument that is not a vector written in the call, as in `(b/scenario steps)`, is reported, since what its items use cannot be checked. So is any mention of the var that is not a direct call, as in `(apply b/scenario args)` or `(map b/scenario xs)`. A var looked up at runtime, as with `resolve`, is not seen.

The check applies to Clojure files only. Files in other languages that match `:files` are skipped, not reported as passing.

#### JavaScript & TypeScript Support

Solon supports full symbol, import, call, JSDoc, module-encapsulation, and transitive-graph analysis for `.js`, `.jsx`, `.mjs`, `.cjs`, `.ts`, `.tsx`, `.mts`, and `.cts` files via a bundled Node + TypeScript Compiler API extractor (`resources/solon/ts_extractor.mjs`):

- **On-demand dispatch:** Pure Clojure runs never spawn `node`, and pure JS/TS runs never spawn `clj-kondo`. Mixed Clojure + JS/TS repositories run both extractors and merge normalized facts seamlessly.
- **`typescript` lookup:** Resolves `:ts-module-path` / `SOLON_TS_PATH` → `<root>/node_modules/typescript` → global/`PATH` `typescript`, failing closed with exit `2` if unavailable (never auto-downloads from npm).
- **Module & symbol syntax:** Internal modules use normalized repo-relative paths (`"src/infra/db.ts"`); external packages keep specifiers (`"node:fs"`, `"@prisma/client"`). Qualified JS/TS symbols use `#` (`"src/infra/db.ts#execute"`, `"src/service/orders.ts#OrderService.placeOrder"`, `"node:fs#readFileSync"`, `"global#eval"`), while bare `:names` patterns (`"loadOrder"`, `"*.placeOrder"`, `"*Handler"`) work identically across Clojure and JS/TS.
- **`tsconfig.json` & barrel facades:** Honors `tsconfig.json`/`jsconfig.json` `baseUrl` and `paths` aliases against the active Git snapshot (supporting `--commit`, `--diff`, `--base`, and `--staged` without requiring `node_modules`), and treats `<module>/index.<ext>` barrel files as module facades for `:module-encapsulation`.
- **Visibility & JSDoc:** `:public-fn` selects exported functions/arrow functions and `public` methods on exported classes (`private`, `#private`, and `protected` methods are treated as private and included under `:fn`). `:docstring` extracts file-level and callable JSDoc blocks with exact spans.

#### Java Support

Solon supports full symbol, import, Javadoc, typed-receiver call-usage, module-encapsulation, and transitive-graph analysis for `.java` files via a bundled, zero-dependency JDK Compiler Tree API extractor (`resources/solon/JavaExtractor.java`):

- **Zero external dependencies & on-demand dispatch:** Powered by the JDK's built-in `jdk.compiler` API (`JavacTask` + `TreePathScanner` + `DocTrees`) invoked via `java <script>` (JEP 330, JDK >= 11). Pure Clojure and pure JS/TS runs never spawn `java`, and pure Java runs never spawn `clj-kondo` or `node`. Override the executable via `:java-bin` or `SOLON_JAVA_BIN` (or inject `:java-runner` / `:extractor-opts` in `api/check!`); missing JDK/compiler fails closed with exit `2`.
- **Module & symbol syntax:** Primary top-level types use dot-separated FQCNs (`"com.acme.orders.OrderService"`), and qualified methods/constructors use Javadoc `#` notation (`"com.acme.orders.OrderService#placeOrder"`, `"com.acme.orders.OrderService#OrderService"`, nested `"com.acme.orders.OrderService#Builder.build"`), working directly with globs such as `"java.sql.**"`, `"java.sql.Connection#prepareStatement"`, and bare `:names` patterns.
- **Imports, typed call resolution, & Git snapshots:** Resolves explicit imports, static imports, wildcard imports, same-package references (via active snapshot paths), inline FQCNs, and lexical field/param/local/`var` receiver types in memory — so `--commit`, `--diff`, `--base`, and `--staged` work without Maven/Gradle builds.
- **Visibility, Javadoc, & encapsulation:** `:public-fn` selects `public` methods/constructors on `public` enclosing types (including implicitly public interface methods and compact record constructors); `private`, `protected`, and package-private members are included under `:fn`. `:docstring` extracts class/package and method Javadoc blocks with exact spans. For Spring Modulith-style package facades in `:module-encapsulation`, pair `:module-pattern "src/main/java/com/acme/*"` with `:public ["/*.java"]` (or `:public ["api/**"]` / `:allow-ns [...]`).

#### Call- and Name-Filtered Function Selection (`:calls`, `:names`)

- **Call filter (`:calls`):** Accepts a non-empty vector of var patterns using the same glob semantics as `:forbid-var-usages` (exact `ns/var`, single-segment `*`, or namespace `**`). A function is selected iff it matches `:files` and `:scope` and directly references at least one matching var (including aliased calls, `:refer` calls, higher-order references, and `(def f (fn ...))`).
- **Name filter (`:names`):** Accepts a non-empty vector of symbol name patterns: qualified `ns/name` globs (e.g. `"**/make-bthreads"`, `"app.io/*-handler*"`) or bare function-name globs (e.g. `"make-bthreads"`, `"*-handler*"`). Can be used alone (requesting only `:clojure/symbols`, zero `:var-usages` extraction) or combined with `:calls` (AND between `:names` and `:calls`, OR within each vector).
- **Scope rules:** Both `:calls` and `:names` default `:scope` to `:fn` and also support `:public-fn` and `:docstring` (selecting only matching public functions' docstrings, excluding namespace docstrings). Both work on semantic rules and scoped `:forbid-patterns` deterministic rules; combining either with `:scope :file`, `:graph`, or file-only deterministic checks fails closed at config validation.
- **No full-repo graph overhead:** Neither `:names` nor `:calls` triggers a `:clojure/graph` load.

#### External Context Documents (`:contexts`)

- Decision models receive structured `:state` (`{:target {:path ... :scope ... :content ...}}`), with attached `:context` entries included alongside `:target`.
- Globbed `:files [...]` contexts resolve to a map keyed by normalized repo-relative path (e.g. `"docs/adr/0001-cqrs.md"`).
- Context files are loaded from the **same source** as target code (`--commit`, `--base`, `--diff`, `--staged`, or working tree), included in the SHA-256 disk cache key (editing a doc invalidates only rules that attach it), and fail closed (exit `2`) if missing, empty, or outside `--root`.

#### Code Context (`:contexts` with `:type`)

A rule can also show the model code related to the function it checks:

```clojure
{:contexts {:helpers {:type :callees :hops 1}
            :errors  {:file "docs/errors.md"}}
 :rules [{:id :handles-all-failures
          :files ["src/**/*.clj"]
          :scope :fn
          :context [:helpers :errors]
          :questions {:unhandled {:type :noul
                                  :ask "Can a function in context.helpers fail in a way target.content does not handle?"
                                  :fail [:>= 0.80]}}}]}
```

| `:type` | What the model sees | Needs |
| :--- | :--- | :--- |
| `:callees` | Functions the target calls, up to `:hops` calls away (default `1`): each one's `:path`, `:symbol`, `:arglists`, `:doc`, and `:source` | A function target; analyzes the whole repository |
| `:callers` | Functions that call the target, in the same form | A function target; analyzes the whole repository |
| `:ns-form` | The source of the target's `ns` form | A Clojure file |

`:callees` and `:callers` work in Clojure, JS/TS, and Java. They cover functions defined in the repository, not libraries. A file that cannot be parsed contributes no functions.

Like `:graph` rules, they analyze every supported language in the repository, so one stray `.js` file in a Clojure project needs `node` and `typescript`. List such files under `:ignore` if they don't matter.

**Ask about `target.content` or `context.<name>`, not "this code".** Related code distracts decision models: in one trial, showing a caller that writes to a database moved "Does this code perform I/O?" from 0.01 to 0.45 for a pure function. The same question about `target.content` stayed at 0.01.

**Adding your own type.** Each type is a method of `build-context` in `tech.thomascothran.solon.context`, so you can add one from your own project:

```clojure
(ns my.app.solon
  (:require [clojure.string :as str]
            [tech.thomascothran.solon.context :as context]))

;; Only the callees in src/billing/
(defmethod context/required-capabilities ::billing-callees [_]
  (context/required-capabilities {:type :callees}))

(defmethod context/build-context ::billing-callees
  [spec input]
  (filterv #(str/starts-with? (:path %) "src/billing/")
           (context/build-context (assoc spec :type :callees) input)))
```

- Use it as `{:type :my.app.solon/billing-callees}`, or `"my.app.solon/billing-callees"` in `solon.json`. Solon loads `my.app.solon`, which must be on the classpath. If it does not load, or has no such method, that is a config error (exit `2`).
- `build-context` receives the context's own map, with any other keys you put in it, and `{:target :content :facts}`. See its docstring for what `:facts` holds.
- `required-capabilities` says what code analysis the method needs. Leave it out if the method only reads `:target` and `:content`.
- Return plain data, the same for the same input, without line numbers: it is part of the cache key. If a method throws, that check fails with `:solon/context-error` and the model is not asked.

#### Config Files in Other Directories (`:include-configs`)

The top-level config can merge in other `solon.edn` / `solon.json` files, so each part of a repository keeps its own rules:

```clojure
;; solon.edn
{:include-configs ["services/*/solon.edn" "libs/db/solon.json"]
 :catalogs {...}
 :rules [...]}

;; services/billing/solon.edn
{:ignore ["src/gen/**"]
 :rules [{:id :billing-no-todo
          :files ["src/**/*.clj"]   ;; services/billing/src/**/*.clj
          :check {:type :forbid-patterns :forbid ["TODO"]}}]}
```

- **Finding files:** entries are paths or globs relative to `--root`. A glob searches the project on every run, and skips ignored files and the top-level config itself. Plain paths avoid the search.
- **Paths inside an included file** are relative to its own directory: `:files`, `:ignore`, context files, `:graph` `:leaves`, the `:files` of a `:graph` `:barrier`, and the file patterns of a `:check`. They cannot use `..`, so a rule about several directories belongs in the top-level config. Namespace and symbol patterns (`:forbid-ns`, `:calls`, `:names`) are not changed. Neither are the keys of a code context (`:type`) or a plugin's `:config`.
- **`:ignore`** in an included file limits only which files that file's rules start from. A `:graph` rule can still follow code into an ignored file.
- **Shared definitions:** rules in any of the files can use the catalogs and contexts of all of them. Defining the same rule, catalog, context, or plugin id in two files is an error.
- **Top level only:** `:provider`, `:cache`, `:policy`, and `:include-configs` cannot be set in an included file.
- **Errors:** a missing or invalid file, or a glob that matches nothing, exits with `2` and names the file or glob.
- **Git flags:** config files are always read from disk, even with `--commit` or `--staged`.

#### Choosing a Model per Rule (`:model`)

A rule with `:questions` can use a different model from the rest:

```clojure
{:provider {:type :openrouter :model "typesafe/jev-1.16"}
 :rules [{:id :tenant-isolation
          :files ["src/**/*.clj"]
          :model "<another-model-id>"
          :questions {...}}]}
```

The provider is shared by all rules. `:provider` on a rule is a config error.

#### Deterministic & Hybrid Transitive Graph Rules (`:check`, `:graph`)

- **Deterministic rules (`:check`):** Require no provider or API key and report exact `path:line:col (symbol)` violation sites. `:forbid-patterns` runs regex checks (`:forbid` with optional line-level `:allow` overrides, validated at config load) across `:file` (any file extension, zero `clj-kondo` invocation), `:fn`, `:public-fn`, or `:docstring` scopes.
- **Hybrid transitive graph rules (`:graph`):** Evaluate each distinct reachable leaf at most once (reusing cache + budget checks), suppress raw leaf classifications on non-root files, and emit concrete shortest-path dependency traces (e.g. `Trace: app.domain.orders -> app.service.billing -> app.infra.db`) on affected roots.

##### Allowing Approved Paths (`:barrier`)

A `:graph` rule can allow paths that go through approved code. Here, web handlers may reach the database only if something on the way calls `require-role!`:

```clojure
{:id :web-needs-role-check
 :files ["src/app/web/**/*.clj"]
 :scope :public-fn
 :graph {:edges :call
         :barrier {:calls ["app.auth/require-role!"]}}
 :questions {:db {:type :noul :ask "Does this function query or write a database?" :fail [:>= 0.80]}}}
```

```
delete-user  -> db/delete!               allowed: delete-user calls require-role!
export-users -> svc/export -> db/query   reported
```

A path is allowed if any function on it is a barrier, including the first and last. If another path to the same code avoids every barrier, Solon reports the shortest such path.

| Key | A function (or file, with `:edges :require`) matches if |
| :--- | :--- |
| `:calls` | It calls one of these functions. `:edges :call` only |
| `:names` | It has one of these names. `:edges :call` only |
| `:ns` | It is in one of these namespaces or modules |
| `:files` | It is in one of these files |
| `:question` | The model's answer satisfies `:when` |

- **Several keys** narrow each other: a barrier must match all of them.
- **`:calls` does not check order or branches.** A function that calls the guard after the write, or in only one branch of an `if`, still counts. Use `:question` if that matters.
- **Without a `:question`**, code reachable only through a barrier is not sent to the model at all.

Use a `:question` when a pattern can't identify approved code:

```clojure
:barrier {:ns ["app.service.**"]
          :question {:type :noul
                     :ask "Does this function check the caller's permission before every database access?"
                     :when [:>= 0.80]}}
```

Solon asks it only after finding a violation, and only about matching functions between the checked code and the violation. If the question fails, the function is not a barrier, and the run reports the error.

Each finding shows the answers for the functions on its path, so you can see how close they came:

```
Trace: app.web/remove -> app.service/remove -> app.db/delete! | Leaf answers: :db -> noul=0.99
Barrier question: app.service/remove -> noul=0.07 | Gate: [:>= 0.8]
```

### Custom Pavlov Plugins & Policy Routers

Register custom Pavlov bthreads under `:plugins` and a custom policy router under `:policy` in `solon.edn` (qualified symbols resolved via `requiring-resolve`, failing closed with exit code `2` if unresolvable) or programmatically via `:plugins` / `:policy-fn` in `solon/check!`:

```clojure
{:plugins [{:id :short-circuit-guard
            :bthread my.app.solon-plugins/make-guard-bthread
            :config {:max-calls 10}}
           {:id :custom-audit
            :bthread my.app.solon-plugins/make-audit-bthread
            :await true
            :capabilities #{:clojure/symbols}}]
 :policy {:router my.app.solon-plugins/route-policy
          :config {:max-warns 3}}
 :rules [...]}
```

- Guard plugins (`:await false`, default) run alongside declarative rules, may block `:solon/cache-lookup`/`:solon/evaluate-model` and short-circuit units cleanly via `:solon/unit-skipped`, and may emit ad-hoc `:solon/finding` / `:solon/error` events. To hold back a single unit, block its `:solon/cache-lookup`: one `:solon/evaluate-model` event may ask for several rules, listed under `:unit-ids`.
- Awaited contributor plugins (`:await true`) hold `:solon/units-settled` until they emit `:solon/plugin-completed` (or fail closed via `:solon/plugin-failed`).
- Custom policy routers receive `[results opts]` (with `:default-route` and `:config`) and fail closed if they throw or return an invalid policy result.

### CLI

Run Solon with Babashka (`bb solon`) or JVM Clojure (`clj -M:solon`):

```bash
# Preview matched rules/files without calling decision models
bb solon --root examples/basic --dry-run

# Run against a project using OpenRouter or TypeSafe Decisions (uses OPENROUTER_API_KEY / TYPESAFE_API_KEY)
bb solon --root . --provider openrouter
bb solon --root . --provider typesafe

# Run with deterministic mock responses (useful for local verification and tests)
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn

# Emit Markdown (for PR comments), EDN or JSON (for agents/tooling), or SARIF (for GitHub code scanning)
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn --format markdown
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn --format json
bb solon --root examples/basic --mock-responses examples/basic/mock-responses.edn --format sarif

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
- **Surrounding graph context:** When deterministic graph checks (`:module-encapsulation`, file-based `:forbid-requires`) or hybrid `:graph` rules are active in Git-scoped mode, Solon loads surrounding Clojure and JS/TS files (plus `tsconfig.json`/`jsconfig.json`) from the exact same Git snapshot (commit, index, or working tree) so upstream callers affected by a downstream change are still caught.
- Active Git scope metadata is included in every report format.

### Checking Named Files (`--files`)

`--files` checks only the files you name, as they are on disk:

```bash
bb solon --files src/app/orders.clj src/app/db.clj
```

- It takes every path up to the next flag, and can be repeated. Paths are absolute, or relative to `--root`.
- A missing file, a directory, a path outside `--root`, no paths at all, or a Git scope flag alongside it exits with `2`.
- Ignored files, and files no rule covers, are skipped.
- Whole files are checked. Solon does not know which lines changed, so it can report older problems too.
- Other source files are read only when a rule needs them (`:graph`, `:module-encapsulation`, or a context such as `:callees`). A `:graph` rule can then report a file you did not name, if that file reaches one you did.

#### Coding-Agent Hooks

These run Solon after each edit by a coding agent, and show the agent any violations:

- **Claude Code and Codex:** [examples/hooks/solon-post-edit.bb](examples/hooks/solon-post-edit.bb)
- **Pi:** [examples/hooks/solon-pi.ts](examples/hooks/solon-pi.ts)

They need the `solon` task in your project's `bb.edn`. They check only the files the agent just edited, in whichever worktree of the session's repository those files are in, and skip files outside that repository. Warnings and Solon's own errors are not sent to the agent.

For Pi, copy `solon-pi.ts` to `.pi/extensions/` in a project you have trusted, then run `/reload`. It covers Pi's `edit` and `write` tools, including calls from codemode scripts, but not files changed through `bash`.

For Claude Code, copy `solon-post-edit.bb` to `.claude/hooks/` and add this to `.claude/settings.json`:

```json
{"hooks":
 {"PostToolUse":
  [{"matcher": "Edit|Write",
    "hooks": [{"type": "command",
               "command": "bb \"$CLAUDE_PROJECT_DIR/.claude/hooks/solon-post-edit.bb\""}]}]}}
```

For Codex, copy `solon-post-edit.bb` to `.codex/hooks/`, add this to `.codex/hooks.json`, then approve it with `/hooks`:

```json
{"hooks":
 {"PostToolUse":
  [{"matcher": "^apply_patch$",
    "hooks": [{"type": "command",
               "command": "bb \"$(git rev-parse --show-toplevel)/.codex/hooks/solon-post-edit.bb\""}]}]}}
```

Every edit can cost model calls for questions that are not cached yet. To limit that, change the script to pass `--config` with a smaller config.

### GitHub Code Scanning (SARIF)

`--format sarif` prints a SARIF 2.1.0 log that GitHub can show as code scanning alerts:

```yaml
permissions:
  contents: read
  security-events: write
steps:
  # ... check out with fetch-depth: 0, install Babashka and clj-kondo ...
  - run: bb solon --base origin/main --format sarif > solon.sarif
  - uses: github/codeql-action/upload-sarif@v4
    if: always()
    with:
      sarif_file: solon.sarif
      category: solon
```

- **Inline comments:** GitHub only shows an alert inline on a pull request when every line it covers is in the diff. A finding about a whole function covers the whole function, and a finding about a whole file points at line 1, so these often appear only in the code scanning alert list. Findings at an exact call, import, or pattern match are the ones most likely to show inline.
- **`:graph` rules:** the path from the checked code to the violation appears as a SARIF code flow.
- **Errors:** checks that could not run are reported as tool notifications, not alerts. Keep the exit code as the gate.
- **Paths** are relative to the Git repository root, even when `--root` is a subdirectory.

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
;; Or name the files yourself:
;;   :files ["src/app/orders.clj"]

;; Ad-hoc typed decision call with fail-closed budget & Malli validation
(solon/evaluate!
  {:state {:symbol "app.ledger/post-entry" :source "(defn post-entry [ledger entry] ...)"}
   :questions {:pure? {:type :noul :ask "Is this function free of side effects?"}}
   :provider :openrouter})
```

---
