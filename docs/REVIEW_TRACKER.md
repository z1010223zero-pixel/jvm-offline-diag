# External Review Tracker (GPT Audit Alignment)

This tracker records every review finding raised prior to implementation, the exact contract/design fix applied, and the verification gate required to mark each item `VERIFIED`.

## 1. Review Findings Matrix

| ID | Severity | Finding Summary | Contract / Design Resolution | Target Phase | Status |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **R-01** | High | GC metrics cannot directly infer memory leak; G1 Mixed GC (partial old regions) and Full GC are not comparable in one series; `throughput_pct` conflates pause ratio with business throughput. | Separate comparable series by `(collector, gc_event_type)`; rename metric to `non_gc_pause_time_ratio`; trend only emits `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION`. Start with HotSpot JDK 17 Unified G1 only. | Phase 2 | `SPEC_UPDATED` |
| **R-02** | High | 3x identical `jstack` does not prove a hang; healthy idle pool workers stay in `queue.take()`; `RUNNABLE` != CPU usage; multi-dump diff requires same-JVM & time-window checks. | Rename `stuck_threads` -> `unchanged_stack_across_samples`; tag `likely_idle_worker`; restrict `confirmed_facts` to verified deadlocks/lock cycles; enforce cross-dump comparability gate (`INCOMPARABLE_DUMPS`) and explicit `INSUFFICIENT_EVIDENCE` refusal. | Phase 1 | `SPEC_UPDATED` |
| **R-03** | High | Extracting `<title>` from SVG does not guarantee lossless stack/Self/Inclusive reconstruction; profiler events (`cpu`/`wall`/`alloc`/`lock`) are not all CPU%. | Defer SVG/HTML parsing. Phase 3 v1 accepts only folded stack text with explicit `event` and `unit` metadata; never assume sample share == CPU%. | Phase 3 | `SPEC_UPDATED` |
| **R-04** | High | Index-based `evidence_ref` breaks under sort/truncation; 12KB cap could drop fault evidence while keeping conclusions; offline CLI != offline cloud Agent; Skill text is not a security control. | Replace array index refs with stable `evidence_id` + `source_file_id` + `dump_timestamp` + `raw_line_range`; prune only complete unreferenced JSON items; fail to `BUDGET_EXCEEDED` instead of dropping pinned evidence; add explicit cloud-exposure & resource-limit declarations in `ARCHITECTURE.md` and `SKILL.md`. | Phase 1 | `SPEC_UPDATED` |
| **R-05** | Medium | Existing tools (TDA multi-dump diff + JSON CLI bridge + Agent Skill/MCP; Arthas LLM-friendly outputs) already occupy adjacent space; do not claim "first Agent JVM tool". | Removed all "first" claims in `README.md`. Refocused positioning on local multi-source unified evidence contract, auditable line-range refs, and verifiable refusal on insufficient evidence. Add fixed-version TDA cross-check in Phase 1 validation. | Phase 1 | `SPEC_UPDATED` |

## 2. Phase 1 Mandatory Blind Test Gate (Positive & Negative Cases)

All 4 fixtures must be generated from **real Java 17 programs** via `jstack -l` (redacted and frozen in `fixtures/jstack/`), never hand-crafted fake dumps, and cross-checked against a pinned version of TDA:

| Case ID | Scenario | Expected CLI Output | Must NOT Happen | Status |
| :--- | :--- | :--- | :--- | :--- |
| **BT-01** | Real JVM deadlock (two threads / two monitors) | `confirmed_facts` contains verified lock cycle, exact thread names, lock IDs, and valid `raw_line_range`; matches pinned TDA. | Missing lock cycle or broken `evidence_id` reference. | `PENDING` |
| **BT-02** | Healthy idle thread pool (`ExecutorService` + light normal work) across 3 dumps | Workers classified `likely_idle_worker: true`; zero deadlock or hang findings. | Misreporting idle `getTask()/take()` workers as hung/stuck. | `PENDING` |
| **BT-03** | 3 dumps with identical non-idle stack (e.g., sleep/wait) but no lock contention chain or task-progress evidence | Emits `unchanged_stack_across_samples` signal + `refusals` containing `INSUFFICIENT_EVIDENCE`. | Claiming confirmed hang/stuck pool without corroborating evidence. | `PENDING` |
| **BT-04** | Dumps from two different JVM processes OR discontinuous timestamps exceeding window | Emits `refusals` containing `INCOMPARABLE_DUMPS` with failed check details. | Running cross-dump diff or emitting `unchanged_stack_across_samples`. | `PENDING` |
