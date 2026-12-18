# Refactor Plan: Vertical Multi-Language Architecture (`core/lang.cljc` & `core/facts/*`)

**Status:** Implemented  
**Branch:** `typescript-extractor`  
**Goal:** Eliminate cross-cutting language coupling across `core/facts.cljc`, `core/rules.cljc`, `host/git.clj`, and `api.clj` so adding a new language (e.g. Python, Go, Rust) requires only a vertical language slice (a descriptor entry + pure `.cljc` normalizer + host extractor adapter) with zero edits to core rule evaluation, unit expansion, or Git snapshot plumbing.

---

## 1. Motivation & Coupling Diagnosis

After adding JavaScript/TypeScript support alongside Clojure, Solon works cleanly for both languages, but language-specific knowledge is spread across five files:

| File | Current Size | Language-Specific Coupling |
| :--- | ---: | :--- |
| `core/facts.cljc` | 1,102 LOC | Holds both `normalize-clojure-analysis` (~280 LOC) and `normalize-ts-analysis` (~170 LOC), extension sets, lang inference, `qualified-symbol` separator branching, and per-language target selectors. |
| `core/rules.cljc` | 837 LOC | Hardcodes `(?:clj|...|cts)` extension alternation and `js-ts-index-re` in `parse-module-path`, plus `(facts/clojure-file? ...)` for Clojure docstring opening-quote column offset. |
| `host/git.clj` | 745 LOC | Hardcodes `has-js-ts?` and `["tsconfig.json" "jsconfig.json"]` snapshot config file loading. |
| `api.clj` | 470 LOC | Hardcodes two parallel `clj-files` / `js-ts-files` dispatch blocks and extractor option keys. |
| `core/selector.cljc` | 300 LOC | **Already language-agnostic** (notation-driven: dot-globs vs path/package globs, `/` vs `#` separators). No split needed. |

### Why Vertical Rather Than Horizontal Splitting

Splitting **horizontally** (`core/selector/<lang>`, `core/rules/<lang>`, `core/facts/<lang>`) would increase required co-change when adding a language and force thin wrapper modules over namespaces (`selector`, `rules`) that are 98% language-agnostic.

Splitting **vertically** puts every language-varying fact into:
1. A pure data **language descriptor** (`core/lang.cljc`),
2. A pure `.cljc` **per-language normalizer** (`core/facts/<lang>.cljc`), and
3. A host-side **extractor adapter** (`extractor/<lang>.clj`) registered in a tiny host extractor registry (`extractor/registry.clj`).

---

## 2. Architecture & Data Flow (Live Sequence Chart)

```lsc
lsc-alpha universal
  title Data-driven multi-language extraction and rule evaluation
  accDescr: Whenever Solon runs a check requiring code analysis, the host reads language descriptors from core/lang to discover snapshot config files and partition matched files by language, invokes only the registered host extractors whose file partition is non-empty, normalizes and merges the results into unified code facts, and evaluates rules purely against language-descriptor metadata without hardcoded language branches.

  actor caller as "API / CLI"
  participant host as "Host Git / FS & Extractor Registry"
  participant lang as "Core Language Registry (core/lang.cljc)"
  participant ext as "Registered Language Extractor(s)"
  participant norm as "Per-Language Normalizer (core/facts/<lang>.cljc)"
  participant rules as "Core Facts & Rules Engine"

  var host.has_matching_files: bool
  var ext.ok: bool

  activation on caller ->> host: check_codebase(config, root, scope)

  host ->> lang: supported_extensions_and_snapshot_configs()
  lang ->> host: lang_descriptors(extensions, config_files)

  host ->> lang: partition_target_files_by_lang(rules, source_files, capabilities)
  lang ->> host: files_by_lang_id

  if host: has_matching_files
    host ->> ext: extract_for_active_langs(files_by_lang_id, snapshot_meta)
    if ext: ok
      ext ->> norm: normalize_raw_analysis(lang_id, files, raw)
      norm ->> host: normalized_lang_facts
    else
      ext ->> host: extractor_error
      host ->> caller: fail_closed_exit_2
    end
  end

  host ->> rules: evaluate_rules_and_graphs(config, merged_code_facts)
  rules ->> lang: query_metadata(barrel_facade?, symbol_sep, docstring_col_offset)
  lang ->> rules: metadata_values
  rules ->> caller: policy_result
```

### Plain-Language Reading

- Whenever the API/CLI runs a codebase check, the host queries `core/lang.cljc` for supported extensions and snapshot config filenames (e.g. `tsconfig.json`, `jsconfig.json`, or future `pyproject.toml` / `go.mod`) instead of hardcoding language checks in `host/git.clj` or `api.clj`.
- The host partitions matched files by `lang-id` using `core/lang.cljc` and invokes only the registered extractors in `extractor/registry.clj` that have at least one matched file.
- Each active extractor delegates raw output normalization to its pure `.cljc` normalizer (`core/facts/clojure.cljc`, `core/facts/typescript.cljc`, etc.), or fails closed with exit code `2` on runtime/extractor error.
- Core rule evaluation (`core/facts.cljc`, `core/rules.cljc`) queries language metadata (barrel facade detection, qualified symbol separator, docstring column offset) from `core/lang.cljc` rather than branching on specific languages.

---

## 3. Target Module Structure

```text
src/tech/thomascothran/solon/
├── core/
│   ├── lang.cljc              ; Pure .cljc language descriptor registry & lookup helpers
│   ├── facts.cljc             ; Pure .cljc capabilities, slicing, merging, unit expansion (~450 LOC)
│   ├── facts/
│   │   ├── clojure.cljc       ; normalize-clojure-analysis + clj-kondo/edamame helpers
│   │   └── typescript.cljc    ; normalize-ts-analysis
│   ├── selector.cljc          ; Unchanged (notation-driven, language-agnostic)
│   └── rules.cljc             ; Pure .cljc rules & graphs, reading lang metadata from core/lang
└── extractor/
    ├── registry.clj           ; Maps lang-id (:clojure, :js-ts, ...) -> host extractor fn & opts
    ├── clojure.clj            ; Host adapter (clj-kondo + edamame)
    └── typescript.clj         ; Host adapter (Node + resources/solon/ts_extractor.mjs)
```

---

## 4. Language Descriptor Contract (`core/lang.cljc`)

Each registered language is a plain, pure `.cljc` data map (zero host/JVM dependencies, Squint-portable):

```clojure
{:clojure
 {:id :clojure
  :extensions #{".clj" ".cljs" ".cljc" ".bb"}
  :langs #{:clj :cljs :cljc :bb}
  :default-lang-by-ext {".cljs" :cljs
                        ".bb"   :bb
                        ".cljc" :clj
                        ".clj"  :clj}
  :symbol-sep "/"
  :barrel-filenames #{}
  :docstring-col-offset 1          ;; Clojure string literal opening quote "
  :snapshot-config-files []}

 :js-ts
 {:id :js-ts
  :extensions #{".js" ".jsx" ".mjs" ".cjs" ".ts" ".tsx" ".mts" ".cts"}
  :langs #{:js :jsx :mjs :cjs :ts :tsx :mts :cts}
  :default-lang-by-ext {".tsx" :tsx ".mts" :mts ".cts" :cts ".ts" :ts
                        ".jsx" :jsx ".mjs" :mjs ".cjs" :cjs ".js" :js}
  :symbol-sep "#"
  :barrel-filenames #{"index.js" "index.jsx" "index.mjs" "index.cjs"
                      "index.ts" "index.tsx" "index.mts" "index.cts"}
  :docstring-col-offset 0          ;; JSDoc text has no leading quote char
  :snapshot-config-files ["tsconfig.json" "jsconfig.json"]}}
```

### Pure Helpers Exposed by `core/lang.cljc`

- `supported-extensions` — union of all registered `:extensions`
- `language-for-path [path]` — returns descriptor map (or `nil`) for a normalized path
- `language-for-dialect [lang-kw]` — returns descriptor map for `:clj`, `:ts`, `:py`, etc.
- `supported-code-file? [path]` — `(some? (language-for-path path))`
- `lang-file? [lang-id path]` — matches path against a specific registered language
- `default-dialect-for-path [path]` — infers dialect keyword from extension
- `symbol-separator [langs-or-path]` — returns `"/"`, `"#"`, etc. from descriptor
- `qualified-symbol [module-or-ns name-str langs-or-path]` — formats using descriptor's `:symbol-sep`
- `barrel-subpath? [subpath]` — checks whether `subpath` matches any registered `:barrel-filenames` (e.g. `"index.ts"`, future `"__init__.py"`, `"mod.rs"`)
- `docstring-col-offset [path]` — returns descriptor's `:docstring-col-offset` (default `0`)
- `snapshot-config-files-for-paths [paths]` — returns the deduplicated vector of `:snapshot-config-files` needed for the languages present in `paths`
- `extension-regex-alternation []` — builds extension alternation for `rules/parse-module-path` directly from `supported-extensions` (no manual regex editing when adding a language!)

---

## 5. Host Extractor Registry Contract (`extractor/registry.clj`)

A small host-side map pairing each `:lang-id` with its extractor function:

```clojure
(def default-extractors
  {:clojure clj-extractor/extract-clojure-facts
   :js-ts   ts-extractor/extract-typescript-facts})
```

`extract-code-facts [{:keys [rules source-files all-files capabilities plugins root git-extracted extractors extractor-opts]}]`:
1. Computes targeted files per `:lang-id` using `core/facts/select-files-by-lang` (all files of that language when `needs-graph?` or plugin requests code capabilities; otherwise only files matched by rules requiring code capabilities).
2. Iterates deterministically over `(sort (keys files-by-lang))`.
3. For each `lang-id` with `(seq lang-files)`, invokes `(get extractors lang-id)` with unified arguments (`:files`, `:all-files`, `:snapshot-paths`, `:config-files`, `:root`, plus pass-through host options like `:kondo-runner`, `:kondo-bin`, `:ts-runner`, `:node-bin`, `:ts-module-path`).
4. Merges non-empty results via `facts/merge-code-facts`.

This guarantees:
- Pure Clojure repos never invoke Node/TS or future Python/Go extractors.
- Pure JS/TS repos never invoke `clj-kondo`.
- Mixed multi-language repos automatically run all needed extractors and merge facts cleanly.
- Callers can even inject custom language extractors in tests or library usage via `:extractors`.

---

## 6. Co-Change Comparison: Adding Language #3 (e.g., Python)

| File | Before Refactor | After Refactor |
| :--- | :--- | :--- |
| `core/lang.cljc` | *(n/a)* | **Edit:** add `:python` descriptor (`.py`, `#`, `__init__.py`, `pyproject.toml`) |
| `core/facts/python.cljc` | *(n/a)* | **New:** `normalize-python-analysis` |
| `extractor/python.clj` | *(n/a)* | **New:** host adapter |
| `extractor/registry.clj` | *(n/a)* | **Edit:** 1 line registering `:python` |
| `core/facts.cljc` | **Edit** (extensions, predicates, separator, target selector, ~200-line normalizer) | **0 edits** |
| `core/rules.cljc` | **Edit** (`parse-module-path` regex + `__init__.py` barrel check) | **0 edits** |
| `core/selector.cljc` | **0 edits** (if using `#` / `/`) | **0 edits** |
| `host/git.clj` | **Edit** (`has-python?` + `pyproject.toml`) | **0 edits** |
| `api.clj` | **Edit** (new `py-files` branch + merge case) | **0 edits** |

---

## 7. Implementation Phases & Backwards Compatibility

### Phase 1 — Introduce `core/lang.cljc`
- Create `src/tech/thomascothran/solon/core/lang.cljc` with `:clojure` and `:js-ts` descriptors and lookup helpers.
- Add unit tests in `test/tech/thomascothran/solon/core/lang_test.clj`.

### Phase 2 — Split Normalizers Out of `core/facts.cljc`
- Move Clojure normalization (`normalize-clojure-analysis` + private classification/parse-error helpers) into `src/tech/thomascothran/solon/core/facts/clojure.cljc`.
- Move JS/TS normalization (`normalize-ts-analysis` + private location/lang helpers) into `src/tech/thomascothran/solon/core/facts/typescript.cljc`.
- Keep thin public delegating vars in `core/facts.cljc` (`normalize-clojure-analysis`, `normalize-ts-analysis`, `clojure-file?`, `js-ts-file?`, `supported-code-file?`, `select-clojure-files`, `select-js-ts-files`) so **zero existing callers or tests break**.
- Add `core/facts/select-files-by-lang` using `core/lang`.

### Phase 3 — Make `core/rules.cljc` & `host/git.clj` Data-Driven
- `core/rules.cljc`:
  - Derive `parse-module-path` extension regex from `lang/extension-regex-alternation` and barrel check from `lang/barrel-subpath?`.
  - Replace hardcoded `docstring-literal?` (`facts/clojure-file?`) check with `(lang/docstring-col-offset (:path target))`.
  - Rename internal parameter names `clojure-facts` → `code-facts` for clarity (purely internal).
- `host/git.clj`:
  - Replace hardcoded `has-js-ts?` and `["tsconfig.json" "jsconfig.json"]` with `lang/snapshot-config-files-for-paths` (storing snapshot config files under `:snapshot-configs` while keeping `:ts-configs` compatibility if needed).

### Phase 4 — Introduce `extractor/registry.clj` & Simplify `api.clj`
- Create `src/tech/thomascothran/solon/extractor/registry.clj` dispatching active language extractors cleanly.
- Simplify `api.clj` to call `extractor-registry/extract-code-facts`, preserving all existing `api/check!` options (`:kondo-runner`, `:kondo-bin`, `:ts-runner`, `:node-bin`, `:ts-module-path`).
- Register `core/lang-test` in `bb.edn`.

### Phase 5 — Verification
- `bb test` — all existing + new `lang_test` assertions pass.
- `clj -X:test` — Kaocha JVM suite passes.
- `clj-kondo --lint src test` — 0 errors, 0 warnings.
- Verify pure-Clojure runs never spawn `node` and pure-JS/TS runs never spawn `clj-kondo`.
- Verify `core/facts.cljc` drops from ~1,102 LOC to ~450 LOC with zero behavior regressions.
