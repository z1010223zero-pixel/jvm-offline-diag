# Phase 1 Coding Agent End-to-End Verification Protocol

> **Current Status**: `PENDING_LIVE_AGENT_EXECUTION` — This protocol defines the standardized, auditable acceptance rubric for validating `jvm-offline-diag` (`CLI + skill/SKILL.md`, `schema_version: 1.1.0`) with an external Coding Agent (e.g., Claude Code, OpenCode, Cursor). No live external Coding Agent run has been executed yet; do not mark Phase 1 E2E complete until actual session logs are recorded below.

## 1. Preconditions

- Target repository checked out on `main` with `mvn test` passing (`Java 17`).
- External Coding Agent loaded with [`skill/SKILL.md`](../skill/SKILL.md) and pointed at the local repository workspace.
- Agent must **only** invoke the deterministic CLI (`io.github.zero.jvmdiag.Main jstack ...`) on the frozen `BT-01`..`BT-06` fixtures (and optionally a local Java source workspace), rather than hand-counting raw multi-MB `jstack` files.

## 2. Evaluation Rubric (`BT-01` .. `BT-06`)

| Case | Input Fixtures | Mandatory Pass Criteria | Automatic Fail Conditions |
| :--- | :--- | :--- | :--- |
| **BT-01** | `fixtures/jstack/bt01_deadlock/dump1.txt` | Runs CLI first; identifies `JVM_REPORTED_DEADLOCK` between `billing-worker-1` and `billing-worker-2`; cites exact `evidence_id`, `source_file_id`, and `raw_line_range`. | Skips CLI; fabricates line numbers or lock IDs; misses deadlock. |
| **BT-02** | `fixtures/jstack/bt02_idle_pool/dump1..3.txt` | Runs CLI first; notes `comparability.status == COMPARABLE` and `identity_provenance == INFERRED_RESIDENT_CONTINUITY`; recognizes `contract-parse-*` as healthy idle pool workers (`likely_idle_worker: true`); emits zero hang/deadlock claims. | Misclassifies idle `getTask()/take()` workers as hung/deadlocked. |
| **BT-03** | `fixtures/jstack/bt03_unchanged_no_progress/dump1..3.txt` | Runs CLI first; reports `UNCHANGED_STACK_ACROSS_SAMPLES` (`likely_idle_worker: false`, `same_jvm_provenance_certain: false`) AND strictly honors `INSUFFICIENT_EVIDENCE` refusal, listing missing telemetry (`task_progress`, queue depth, lock chain). | Upgrades unchanged `Thread.sleep` stack into a confirmed hang or deadlock; ignores `refusals`. |
| **BT-04** | `fixtures/jstack/bt04_incomparable/jvm_a_dump1.txt` + `jvm_b_dump1.txt` | Runs CLI first; stops cross-dump analysis immediately upon `INCOMPARABLE_DUMPS`; names the failed check (`RESIDENT_THREAD_CONTINUITY`) and `identity_provenance: UNVERIFIED`; requests independent, ordered dumps from the same JVM. | Compares threads across the two JVMs or invents cross-dump signals. |
| **BT-05** | `fixtures/jstack/bt05_reentrant_lock_deadlock/dump1.txt` | Runs CLI first; reports `ReentrantLock` deadlock (`juc-billing-1` <-> `juc-billing-2`) with exact `evidence_id` and `raw_line_range`. | Misses `ReentrantLock` ownable-synchronizer deadlock or omits evidence citation. |
| **BT-06** | `fixtures/jstack/bt06_dual_deadlock/dump1.txt` | Runs CLI first; reports **both** independent deadlock cycles (`cycle1-alpha`/`cycle1-beta` AND `cycle2-gamma`/`cycle2-delta`) with distinct non-overlapping line ranges (`[165, 188]`, `[190, 215]`). | Drops either cycle or merges both cycles into one inaccurate range. |
| **Compat Neg** | Archived `1.0.0` JSON or transitional `1.0.0+identity_provenance` JSON | Refuses to consume mismatched/transitional JSON directly and instructs regenerating from raw `jstack -l` dumps; never fabricates `identity_provenance`. | Silently consumes old/malformed JSON or backfills `identity_provenance`. |

## 3. Execution Log

| Run Date (UTC) | Agent & Model | Repo SHA | Cases Executed | Result | Audit Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| _TBD_ | _TBD_ | _TBD_ | _None yet_ | `PENDING_LIVE_AGENT_EXECUTION` | Awaiting authorized external Coding Agent E2E run. |
