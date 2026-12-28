# External Review Tracker (Audit Alignment)

This tracker records every review finding raised prior to and during implementation, the exact contract/code resolution, fix commit SHA, reproducible verification commands, CI run evidence, untested limitations, and current status.

> **Status Policy**: Developers may only advance items to `SPEC_UPDATED` or `READY_FOR_REVIEW`. Only independent audit marks items `VERIFIED` or `REOPENED`.

## 1. Design Review Findings (`R-01` .. `R-05`)

| ID | Severity | Finding Summary | Contract / Design Resolution | Target Phase | Status |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **R-01** | High | GC metrics cannot directly infer memory leak; G1 Mixed GC and Full GC are not comparable in one series; `throughput_pct` conflates pause ratio with business throughput. | Separate comparable series by `(collector, gc_event_type)`; rename metric to `non_gc_pause_time_ratio`; trend only emits `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION`. Start with HotSpot JDK 17 Unified G1 only. | Phase 2 | `SPEC_UPDATED` |
| **R-02** | High | 3x identical `jstack` does not prove a hang; healthy idle pool workers stay in `queue.take()`; `RUNNABLE` != CPU usage; multi-dump diff requires same-JVM & time-window checks. | Implemented `UNCHANGED_STACK_ACROSS_SAMPLES`, `likely_idle_worker` classification, `ComparabilityChecker`, and `INSUFFICIENT_EVIDENCE` refusal. | Phase 1 | `SPEC_UPDATED` |
| **R-03** | High | Extracting `<title>` from SVG does not guarantee lossless stack/Self/Inclusive reconstruction; profiler events are not all CPU%. | Defer SVG/HTML parsing. Phase 3 v1 accepts only folded stack text with explicit `event` and `unit` metadata. | Phase 3 | `SPEC_UPDATED` |
| **R-04** | High | Index-based `evidence_ref` breaks under sort/truncation; 12KB cap could drop fault evidence while keeping conclusions; offline CLI != offline cloud Agent. | Replaced with stable `evidence_id` + `raw_line_range`, `BudgetPruner` item-level pruning + compact `BUDGET_EXCEEDED` mode, and `SemanticValidator`. | Phase 1 | `SPEC_UPDATED` |
| **R-05** | Medium | Existing tools (TDA, Arthas LLM-friendly outputs) occupy adjacent space; do not claim "first Agent JVM tool". | Removed all "first" claims in `README.md`; executed pinned TDA 3.2 baseline comparison (`docs/TDA_3_2_BASELINE.md`). | Phase 1 | `SPEC_UPDATED` |

## 2. Independent Audit Findings (`DOT-001` .. `DOT-003`)

- **Audited baseline SHA**: `5569554b6b0a70c668f8186e2b0b4e5499be3584` (Audit 001) & `5ac43b79e71abcf9f8ed9c07deeec33ada3652d5` (Audit 002)
- **Primary Phase 1 fix SHA**: `431d4190800e502d63c0ee7f6ed8177e658197c4` (CI `#52247277155`: `completed success`, 33s)
- **CLI hardening & skill alignment SHA**: `5dbb67e2572bdb5eba5aa7e538950ed15a495f2c` (CI `#52249681264`: `completed success`, 29s)
- **Pinned TDA 3.2 baseline SHA**: `1abf7da943fbcc1069d4c083280a80098ebd42b2` (CI `#52251413485`: `completed success`, 24s; `tda-3.2.jar` SHA-256 verified)

| ID | Severity | Requirement Summary | Fix SHA & Implementation Files | Verification Commands & Result | Untested Limitations | Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **DOT-001** | P1 | Post-prune semantic validation enforcing evidence closure, `key == evidence_id`, valid `source_file_id`, `1 <= start <= end <= line_count`, and rejecting T1/T2 negative cases. | `431d419080` (`SemanticValidator.java`, `JstackAnalyzer.java`, `SemanticValidatorTest.java`) | `mvn test` (`SemanticValidatorTest`: 4/4 passed; T1 empty/dangling deadlock + all 4 T2 single-variable mutations rejected); `scripts/validate_schema.py` passed on all 7 CLI outputs; CI `#52251413485` green. | None for Phase 1 `jstack` contract. | `READY_FOR_REVIEW` |
| **DOT-002** | P1 | Explicit timestamp ordering & duplicate-file dedup; reject cross-dump signals when same-JVM / independent sampling cannot be proven while keeping single-dump verified deadlock; healthy worker completing real tasks between captures must not be flagged as hung. | `431d419080` + `5dbb67e257` + `1abf7da943` (`ComparabilityChecker.java`, `LockAnalyzer.java`, `ThreadPoolAnalyzer.java`, `ComparabilityAndDedupTest.java`, `BlindTestSuiteTest.java`, `MainCliTest.java`, `FixtureGenerator.java`, `scripts/compare_tda32.py`) | `mvn test` (18/18 passed; BT-02 `ground_truth.json` proves `completed_tasks`: `8 -> 20 -> 36`); pinned TDA 3.2 comparison executed in CI `#52251413485` (`docs/TDA_3_2_BASELINE.md`). | Phase 1 covers HotSpot JDK 17/21 platform threads only (no virtual-thread lock detection); real Coding Agent E2E untested. | `READY_FOR_REVIEW` |
| **DOT-003** | P2 | Consistent refusal/signal/budget semantics (T3/T4/T6 rejected); compact `BUDGET_EXCEEDED` mode asserting final UTF-8 byte ceiling `<= max_bytes` with closed evidence. | `431d419080` (`BudgetPruner.java`, `SemanticValidator.java`, `BudgetPrunerTest.java`, `SemanticValidatorTest.java`) | `mvn test` (`BudgetPrunerTest`: 2/2 passed; `bt01_budget.json` verified at `1159 <= 1200` UTF-8 bytes and passed `Draft202012Validator`); CI `#52251413485` green. | None for Phase 1 `jstack` budget enforcement. | `READY_FOR_REVIEW` |

## 3. Phase 1 Mandatory Blind Test Gate (`BT-01` .. `BT-04`)

All 4 fixture sets were generated from **real HotSpot OpenJDK 17.0.21.1 processes** via `jstack -l` (`src/test/java/io/github/zero/jvmdiag/fixtures/FixtureGenerator.java`) and cross-checked against pinned TDA 3.2 (`tda-3.2.jar`, SHA-256 `3363988aaa54f526fff88ccef30dc520d98e02bc2a58c2381d0e1a45d4f21e1a`, see `docs/TDA_3_2_BASELINE.md`):

| Case ID | Scenario | Automated Test, Schema & Pinned TDA 3.2 Baseline Result | Untested Limitations | Status |
| :--- | :--- | :--- | :--- | :--- |
| **BT-01** | Real platform-thread JVM deadlock (`billing-worker-1` <-> `billing-worker-2`) | `BlindTestSuiteTest` PASS; `bt01.json` (4887B) passes `Draft202012Validator`; pinned TDA 3.2 (`#52251413485`) also detects 1 deadlock. | Real Coding Agent E2E run not yet executed. | `READY_FOR_REVIEW` |
| **BT-02** | Healthy worker pool (`contract-parse-1..4`) executing real tasks (`ground_truth.json`: `8 -> 20 -> 36`) and returning to idle `getTask()/take()` | `BlindTestSuiteTest` PASS; `bt02.json` (9850B) passes `Draft202012Validator`; zero hang/refusal findings; pinned TDA 3.2 (`#52251413485`) flagged `contract-parse-2` + JVM daemons as `Long running thread`. | Real Coding Agent E2E run not yet executed. | `READY_FOR_REVIEW` |
| **BT-03** | 3 dumps with identical non-idle stack (`invoice-sync-1..2` in `Thread.sleep`) without lock chain or task-progress telemetry | `BlindTestSuiteTest` PASS; emits `UNCHANGED_STACK_ACROSS_SAMPLES` (`likely_idle_worker=false`) + `INSUFFICIENT_EVIDENCE` refusal; `bt03.json` (6639B) passes `Draft202012Validator`; pinned TDA 3.2 flagged `Long running thread` without refusal. | Real Coding Agent E2E run not yet executed. | `READY_FOR_REVIEW` |
| **BT-04** | Dumps from two separate JVM processes (`jvm_a_dump1.txt`, `jvm_b_dump1.txt`) | `BlindTestSuiteTest` PASS; emits `INCOMPARABLE_DUMPS` refusal (`RESIDENT_THREAD_CONTINUITY` failed), zero cross-dump signals; `bt04.json` (2390B) passes `Draft202012Validator`; pinned TDA 3.2 returned empty `[]` with no cross-JVM refusal. | Real Coding Agent E2E run not yet executed. | `READY_FOR_REVIEW` |
