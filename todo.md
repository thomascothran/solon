# Solon TODO

Prioritized roadmap of features and improvements, ordered by implementation sequence.

---

## 1. Fixture-Based Rule Calibration (`solon calibrate` / `:examples`)

- [ ] **Fixture declarations (`core/config.cljc`):**
  - Support labeled rule examples inline (`:examples {:pass [...] :fail [...]}`) or via external fixture directories/files (`:fixtures "solon-fixtures/<rule-id>"`), supporting both `:file` and symbol-scoped targets.
- [ ] **Calibration runner & reporting (`core/calibrate.cljc`, `api.clj`, `cli.clj`):**
  - Add `solon/calibrate!` and `bb solon calibrate` (or `--calibrate`) to evaluate declared fixtures against the configured decision model/provider.
  - Compute per-rule and per-question score distributions, true/false positives & negatives, precision/recall, separation margins, and flag miscalibrated `:warn`/`:fail` thresholds (with suggested cutoffs when classes are separable).
  - Exit non-zero when fixtures fail expected verdicts so calibration can run in CI when tuning `:ask` prompts or upgrading models (e.g. `jev-1.14` → `jev-1.16`).
- [ ] **Verify:**
  - Deterministic mock-provider unit tests + CLI tests covering passing/failing fixtures, threshold recommendations, `:noul`/`:choice`/`:score` + compound `:verdict` rules, and fail-closed invalid fixture errors.
