# Plan: Java Extractor for Solon

**Status:** Implemented  
**Branch:** `java-extractor`  
**Goal:** Add full symbol, import, Javadoc, call-usage, encapsulation, and transitive-graph support for Java (`.java`) codebases as a vertical language slice built on `core/lang.cljc` and `extractor/registry.clj` — with zero external Maven/npm dependencies, zero edits to core rule evaluation or Git snapshot plumbing, and full Babashka + JVM Clojure + Git snapshot parity.

---

## 1. Context & Motivation

With Solon's vertical multi-language architecture (`core/lang.cljc`, `core/facts/*`, `extractor/registry.clj`), adding Java requires only:
1. A `:java` descriptor entry in `core/lang.cljc`.
2. A bundled, zero-dependency Java AST/import/type-table/Javadoc extractor (`resources/solon/JavaExtractor.java`) powered by the JDK's built-in `jdk.compiler` API (`JavacTask` + `TreePathScanner` + `DocTrees`).
3. A pure `.cljc` normalizer (`core/facts/java.cljc`).
4. A thin host adapter (`extractor/java.clj`) registered in `extractor/registry.clj`, plus option conveniences (`:java-runner`, `:java-bin`, and generic `:extractor-opts`) in `api.clj`.

Pure Clojure and pure JS/TS runs will never spawn a Java subprocess; pure Java runs will never spawn `clj-kondo` or `node`.

---

## 2. Extraction Workflow (Live Sequence Chart)

```lsc
lsc-alpha universal
  title Vertical Java extraction via bundled JDK Compiler Tree API
  accDescr: Whenever Solon runs a check requiring code analysis on Java targets, the host extractor registry partitions matched Java files via core/lang, invokes the Java extractor adapter over JSON stdin/stdout against the active snapshot using the JDK's built-in JavacTask and DocTrees APIs, normalizes the raw facts through core/facts/java.cljc, and fails closed with exit code 2 if a JDK or jdk.compiler is unavailable.

  actor caller as "API / CLI"
  participant reg as "Extractor Registry (extractor/registry.clj)"
  participant adapter as "Java Host Adapter (extractor/java.clj)"
  participant jdk as "JDK Extractor (resources/solon/JavaExtractor.java)"
  participant norm as "Java Normalizer (core/facts/java.cljc)"

  var reg.has_java: bool
  var jdk.runtime_ok: bool

  activation on caller ->> reg: extract_code_facts(rules, source_files, snapshot_meta, extractor_opts)

  if reg: has_java
    reg ->> adapter: extract_java_facts(java_files, all_files, snapshot_paths, java_opts)
    adapter ->> jdk: run_javac_task_stdin_json(java_files, snapshot_paths)
    if jdk: runtime_ok
      jdk ->> adapter: raw_java_facts_json(namespaces, requires, definitions, var_usages, errors)
      adapter ->> norm: normalize_java_analysis(java_files, raw_java_facts_json)
      norm ->> reg: canonical_java_code_facts
      reg ->> caller: merged_code_facts
    else
      jdk ->> adapter: extractor_error(missing_jdk_or_compiler)
      adapter ->> caller: fail_closed_exit_2
    end
  end
```

### Plain-Language Reading

- Whenever the API/CLI runs `extract_code_facts` and `core/lang.cljc` partitions at least one `.java` file (`has_java`), `extractor/registry.clj` invokes `extractor/java.clj` with the active snapshot's Java files, `snapshot-paths`, and forwarded options (`:java-runner`, `:java-bin`, `:extractor-opts`).
- The Java host adapter writes a JSON payload to the bundled `resources/solon/JavaExtractor.java` helper via stdin (using `java <script>` single-file source launch, or an injected `:java-runner`) so working-tree files, `--commit` blobs, `--diff`/`--base` snapshots, and `--staged` index files behave identically without writing target source files to disk.
- `JavaExtractor.java` parses all files in memory via `javax.tools.ToolProvider.getSystemJavaCompiler()` + `JavacTask.parse()` + `DocTrees`, resolves imports and lexical receiver types, and emits raw facts JSON on stdout.
- If `java` is missing, `ToolProvider.getSystemJavaCompiler()` returns `null` (JRE without `jdk.compiler`), the helper exits non-zero, or output JSON is malformed (`not runtime_ok`), the adapter throws `{:type :solon/extractor-error :extractor :java ...}` and Solon fails closed with exit code `2`.
- Otherwise, `core/facts/java.cljc` normalizes and slices the facts into Solon's canonical code-fact map and returns them for merging and rule evaluation.

---

## 3. Key Design Decisions

### 3.1 Engine Choice: JDK Compiler Tree API (`jdk.compiler`) via Single-File Source Launcher

We bundle a single-file `resources/solon/JavaExtractor.java` invoked via `java <path-to-JavaExtractor.java>` (JEP 330 single-file source launch, supported in every JDK >= 11):

- **Zero external dependencies:** Uses only JDK standard modules (`java.base`, `jdk.compiler`). `com.sun.source.tree.*` and `com.sun.source.util.*` are official exported APIs of `jdk.compiler` (no `--add-exports` flags needed). Includes a tiny ~100-line self-contained JSON reader/writer in `JavaExtractor.java` so zero JARs (Jackson/Gson) are required on the classpath.
- **Identical across Babashka and JVM Clojure:** Babashka cannot load `jdk.compiler` or JavaParser in-process; a JSON stdin/stdout subprocess mirrors `extractor/typescript.clj` and `clj-kondo` cleanly.
- **Snapshot-safe (no Maven/Gradle build required):** Parses in-memory `SimpleJavaFileObject` buffers via `JavacTask.parse()` (syntax + AST + Javadoc trees only — does not require third-party JARs on the classpath), so `--commit`, `--diff`, `--base`, and `--staged` work reliably even on historical commits.
- **Modern Java syntax out of the box:** Automatically supports whatever Java version the installed JDK supports (records, sealed classes, switch expressions, text blocks, pattern matching, unnamed patterns).

### 3.2 Language Descriptor (`core/lang.cljc`)

Add `:java` to `tech.thomascothran.solon.core.lang/languages`:

```clojure
:java
{:id :java
 :extensions #{".java"}
 :langs #{:java}
 :default-lang-by-ext {".java" :java}
 :symbol-sep "#"
 :barrel-filenames #{}
 :docstring-col-offset 0
 :needs-snapshot-paths? true
 :snapshot-config-files []}
```

- **Dot-separated namespaces + `#` symbol separator:** Matches standard Javadoc notation (`com.acme.orders.OrderService#placeOrder`). Because Java FQCNs are dot-separated, existing glob selectors in `core/selector.cljc` (`com.acme.infra.**`, `java.sql.**`, `java.sql.DriverManager#getConnection`, `*Service#*`, bare `placeOrder`) work immediately with **zero edits to `core/selector.cljc`**.
- **Module encapsulation compatibility:** `core/rules.cljc/parse-module-path` derives its extension regex directly from `core/lang/extension-regex-alternation`, so `.java` module paths (e.g. `:module-pattern "src/main/java/com/acme/*"`) work automatically.

### 3.3 Canonical Fact Mapping for Java

1. **`:namespaces` (compilation units / primary types):**
   - `:path` — normalized repo-relative path (e.g. `"src/main/java/com/acme/orders/OrderService.java"`).
   - `:ns` — fully-qualified primary top-level type name (e.g. `"com.acme.orders.OrderService"`), or package name for `package-info.java`, or file stem when in the default package.
   - `:doc` & `:doc-location` — Javadoc comment on the primary top-level type (or package Javadoc for `package-info.java`) with exact 1-based `{:line :col :end-line :end-col}`.
2. **`:requires` (imports & cross-file type references):**
   - Single-type imports: `import com.acme.infra.DbClient;` → `:from "com.acme.orders.OrderService"`, `:to "com.acme.infra.DbClient"`.
   - Static imports: `import static com.acme.infra.Sql.execute;` (or `import static com.acme.infra.Sql.*;`) → `:to "com.acme.infra.Sql"`.
   - Wildcard package imports: `import com.acme.infra.*;` → emits `:to "com.acme.infra"` plus resolves referenced simple type names against the in-memory snapshot package index (e.g. if `DbClient` exists in `com.acme.infra`, emits `:to "com.acme.infra.DbClient"`).
   - Same-package type references: when a type from the same package in the snapshot is referenced (field, param, local type, `new Foo()`, `Foo.bar()`, `extends`/`implements`), emits a require edge to `"com.acme.orders.OrderValidator"` so `:module-encapsulation` and `:graph {:edges :require}` catch same-package dependencies too.
   - Fully-qualified inline type references (e.g. `java.sql.DriverManager.getConnection(...)` without an `import`) also emit `:requires` edges.
3. **`:definitions` (`:public-fn`, `:fn`, `:docstring`, `:names`):**
   - Methods and constructors inside classes, interfaces, enums, and records (including compact record constructors).
   - `:name` — method name (e.g. `"placeOrder"`), constructor simple class name (e.g. `"OrderService"`), or `"Nested.build"` / `"Nested.Nested"` for nested types.
   - `:symbol` — `"<primary-fqcn>#<name>"` (e.g. `"com.acme.orders.OrderService#placeOrder"`, `"com.acme.orders.OrderService#OrderService"`, `"com.acme.orders.OrderService#Builder.build"`).
   - `:kind` — `:method` or `:constructor`.
   - `:private?` — `false` only when **both** every enclosing type and the method/constructor itself are `public` (or interface methods, which are implicitly `public` unless marked `private`). Treats `private`, `protected`, and package-private as `:private? true`.
   - `:arglists` — formatted parameter signature vector, e.g. `["(String orderId, BigDecimal amount)"]`.
   - `:doc` & `:doc-location` — Javadoc text and exact 1-based span from `DocTrees`.
   - `:location` — exact 1-based span from `SourcePositions` (covering annotations/modifiers through closing `}` or `;`), re-sliced in `core/facts/java.cljc`.
4. **`:var-usages` (`:calls`, `:forbid-var-usages`, `:graph {:edges :call}`):**
   - **Static method calls:** `DriverManager.getConnection(...)` → `{:to-ns "java.sql.DriverManager" :to-var "getConnection"}`.
   - **Static imports:** `import static com.acme.Sql.query; query(...)` → `{:to-ns "com.acme.Sql" :to-var "query"}`.
   - **Constructor calls:** `new FileInputStream(p)` → `{:to-ns "java.io.FileInputStream" :to-var "FileInputStream"}` (qualified as `"java.io.FileInputStream#FileInputStream"`).
   - **Typed receiver method calls (AST type table):** Tracks declared types of class fields, record components, method/constructor parameters, local variables, `try`-with-resources variables, `catch` parameters, and enhanced-`for` loop variables (resolving each simple type name via imports → same-package snapshot index → `java.lang.*`). Thus:
     ```java
     private final OrderRepo repo;
     public void place(Connection conn) {
       conn.prepareStatement("...");   // -> java.sql.Connection#prepareStatement
       repo.save(order);               // -> com.acme.infra.OrderRepo#save
     }
     ```
   - **Intra-class calls:** `helper()` / `this.helper()` → `<enclosing-type>#helper`; `super.handle()` → resolved superclass `<super-fqcn>#handle`.
   - **Same-repo chained calls (best-effort):** When a call's receiver is another method call whose target type/method exists in the analyzed snapshot ASTs, resolves its declared return type to trace `service.repo().save(...)`.
   - **Known AST-only boundary (documented):** `var x = externalLib.create(); x.run();` where `create()`'s return type lives only in an uncompiled external JAR cannot be resolved without bytecode/classpath jars.
5. **`:errors` (fail-closed parse errors):**
   - Any `Diagnostic.Kind.ERROR` from `JavacTask.parse()` emits `{:type :solon/parse-error :path <path> :message <msg> :location {:line <n> :col <n>}}` and excludes the broken file from partial facts.

### 3.4 API & Host Option Conveniences

As requested, add clean option conveniences on `api/check!`:
- `:java-runner` — optional custom fn `(fn [{:keys [root files snapshot-paths]}] -> raw-map)` for deterministic unit tests and custom harnesses (mirroring `:kondo-runner` and `:ts-runner`).
- `:java-bin` — optional path to the `java` executable (default `SOLON_JAVA_BIN` env var or `"java"`, mirroring `:kondo-bin` and `:node-bin`).
- `:extractor-opts` — optional generic map merged into extractor options before language-specific conveniences (so future extractors automatically receive custom options without requiring new top-level keys in `api/check!`).

---

## 4. Target File Footprint

| Action | Path | Role |
| :--- | :--- | :--- |
| **Edit** | `src/tech/thomascothran/solon/core/lang.cljc` | Add `:java` descriptor (~10 lines) |
| **New** | `resources/solon/JavaExtractor.java` | Bundled zero-dependency JDK `JavacTask` AST/import/type-table/Javadoc extractor |
| **New** | `src/tech/thomascothran/solon/core/facts/java.cljc` | Pure `.cljc` `normalize-java-analysis` |
| **New** | `src/tech/thomascothran/solon/extractor/java.clj` | Host adapter running `java JavaExtractor.java` (fail-closed) |
| **Edit** | `src/tech/thomascothran/solon/extractor/registry.clj` | Register `:java java-extractor/extract-java-facts` (1 line) |
| **Edit** | `src/tech/thomascothran/solon/api.clj` | Add `:java-runner`, `:java-bin`, and `:extractor-opts` pass-through |
| **Edit** | `src/tech/thomascothran/solon/core/facts.cljc` | Add backwards-compatible `java-file?` / `normalize-java-analysis` delegates (optional convenience) |
| **New** | `test/tech/thomascothran/solon/extractor/java_test.clj` | Unit + live JDK + E2E + Git `--commit` tests |
| **Edit** | `bb.edn`, `test/.../core/lang_test.clj`, `README.md` | Register test ns, cover `:java` in `lang_test`, document Java support |

**Unchanged files:** `core/rules.cljc`, `core/selector.cljc`, `host/git.clj`, `core/engine/*`.

---

## 5. Implementation & Verification Plan

### Phase 1 — Language Descriptor & Pure Normalizer
- Add `:java` to `core/lang.cljc` and update `test/.../core/lang_test.clj`.
- Create `src/tech/thomascothran/solon/core/facts/java.cljc` (`normalize-java-analysis`).

### Phase 2 — Bundled `resources/solon/JavaExtractor.java`
- Implement zero-dependency single-file Java extractor using `javax.tools.ToolProvider.getSystemJavaCompiler()`, `JavacTask.parse()`, `Trees`, `DocTrees`, and `TreePathScanner`:
  - Stdin/stdout minimal JSON codec.
  - Multi-file in-memory `SimpleJavaFileObject` compilation units.
  - Package/top-level-type index across `files` and `snapshotPaths`.
  - Import resolution (single-type, static, wildcard, same-package, `java.lang.*`).
  - Nested type & method/constructor extraction with visibility, arglists, Javadoc spans, and source locations.
  - Lexical type-table tracking for receiver-typed method calls, static calls, static imports, constructor calls, `this`/`super`, and same-repo return types.
  - Fail-closed syntax diagnostics.

### Phase 3 — Host Adapter, Registry & API Option Conveniences
- Create `src/tech/thomascothran/solon/extractor/java.clj` (classpath resource extraction for JAR runs, `SOLON_JAVA_BIN` / `:java-bin` / `:java-runner`, fail-closed `:solon/extractor-error`).
- Register `:java` in `extractor/registry.clj`.
- Wire `:java-runner`, `:java-bin`, and `:extractor-opts` in `api.clj`.

### Phase 4 — Tests, Docs & Verification
- Add `test/tech/thomascothran/solon/extractor/java_test.clj` covering:
  - Live JDK extraction of packages, imports, static imports, wildcard imports, same-package refs, classes/interfaces/records/enums, nested classes, public vs private/protected/package-private methods, Javadoc spans, and typed-receiver call usages.
  - Fail-closed behavior on missing `java` binary and on Java syntax errors.
  - Deterministic rules: `:forbid-requires`, `:module-encapsulation`, `:forbid-var-usages`, `:forbid-patterns` on `:docstring`/`:public-fn`.
  - Hybrid transitive `:graph {:edges :require}` and `:graph {:edges :call}`.
  - E2E pure-Java run (verifying neither `clj-kondo` nor `node` is invoked), mixed Clojure+TS+Java repo, and Git `--commit` snapshot run.
- Verify:
  - `bb test` — 0 failures, 0 errors
  - `clj -X:test` — 0 failures
  - `clj-kondo --lint src test` — 0 errors, 0 warnings

---

## 6. Settled Decisions

1. **Constructor symbol naming (Option A):** Use the simple class name for both constructor definitions and `new Type(...)` call usages (e.g. `"com.acme.orders.OrderService#OrderService"`, `"java.io.FileInputStream#FileInputStream"`, nested `"com.acme.orders.OrderService#Builder.Builder"`) — matching Java source syntax and Javadoc notation cleanly without angle-bracket noise.
2. **Execution path in v1 (Option A):** Subprocess-only via JEP 330 single-file source launch (`java <script>` over JSON stdin/stdout) so Babashka and JVM Clojure run the exact same code path with zero divergence or extra build/AOT complexity.
3. **`:barrel-filenames` for Java (Option A):** Keep `:barrel-filenames #{}` in `core/lang.cljc`. Java has no language-standard barrel file; teams using Spring Modulith / package-facade conventions can configure `:public` (e.g. `["/*.java"]` or `["api/**"]`) or `:allow-ns` directly on `:module-encapsulation`.
