# Architecture & Evidence Contract

## 1. Boundary: Deterministic CLI vs. LLM Reasoning

| Layer | Input | Responsibilities | Explicitly Forbidden |
| :--- | :--- | :--- | :--- |
| **Deterministic Layer (CLI)** | Raw offline files (`jstack -l`, future GC logs / folded stacks) | Streaming parse, exact counts, lock cycle verification, cross-dump comparability checks, thread-pool grouping, redaction, item-level budget pruning, post-prune semantic validation | Causal leaps ("memory leak confirmed", "thread pool hung" from stack equality alone), business code speculation |
| **Reasoning Layer (`SKILL.md` + Coding Agent)** | Compact JSON report + local project source code | Interpret structured facts/signals, search local source code for implicated business frames, propose code-level hypotheses and verification steps | Reading raw multi-MB dumps directly to hand-count metrics, overriding CLI `refusals`, fabricating code or unverified root causes |

## 2. Build, Runtime & Input Matrix

- **CLI Build & Runtime**: Java 17 (`maven.compiler.release=17`).
- **Phase 1 Input Scope**: HotSpot JDK 17 and JDK 21 **traditional platform-thread** `jstack -l` dumps.
- **Explicit Limitation**: Virtual-thread lock/carrier pinning detection in JDK 21+ is **not** supported in Phase 1.

## 3. Three-Tier Diagnostic Output Model

Every CLI report separates findings into three mutually exclusive buckets:

1. **`confirmed_facts`**
   - Reserved exclusively for deterministically verifiable JVM facts.
   - Phase 1: `JVM_REPORTED_DEADLOCK` (from HotSpot's deadlock section) or `VERIFIED_LOCK_CYCLE` (closed wait-for cycle verified from `- locked` / `- waiting to lock` edges within the same dump).
   - **Independent reporting rule**: Single-dump verified deadlocks are still reported in `confirmed_facts` even when multi-dump comparability is `INCOMPARABLE`.
2. **`signals`**
   - Objective, repeatable observations requiring additional runtime/code context before concluding a fault.
   - Phase 1: `UNCHANGED_STACK_ACROSS_SAMPLES` (only emitted when `comparability.status == COMPARABLE` and `>= 2` independent samples exist).
   - **Idle-worker classification**: Workers matching known idle patterns (`ThreadPoolExecutor.getTask`, `LinkedBlockingQueue.take`, `SynchronousQueue.transfer`, `ForkJoinPool.awaitWork`, `EPoll.wait`, etc.) are tagged `likely_idle_worker: true` and must never be reported as hung threads.
   - **RUNNABLE caution**: `RUNNABLE` state in `jstack` does not prove active CPU consumption.
3. **`refusals`**
   - Explicit machine-readable refusal codes:
     - `INCOMPARABLE_DUMPS`: Cross-dump comparability gate failed (duplicate files, non-increasing/identical timestamps, header mismatch, window exceeded, or resident-thread identity mismatch).
     - `INSUFFICIENT_EVIDENCE`: Non-idle threads show unchanged stacks across samples, but no verified deadlock, lock contention chain, queue depth, or task-progress telemetry exists.
     - `INPUT_LIMIT_EXCEEDED`: Input file exceeds configured byte or line safety limits.
     - `BUDGET_EXCEEDED`: Output exceeds `max_bytes` even after pruning unreferenced optional sections; conclusions are withheld rather than dropping pinned evidence.

## 4. Stable Evidence Reference Contract & Post-Prune Semantic Validation (DOT-001)

JSON Schema structural validation alone cannot detect dangling references or contradictory states. `SemanticValidator` executes **after** sorting, redaction, and budget pruning and enforces:

1. Every `evidence_id` referenced in `confirmed_facts`, `signals`, `refusals`, and `summary.lock_contention_top` MUST exist in `evidence`.
2. Every `confirmed_facts` and `signals` item MUST carry at least one `evidence_id` (input/budget/incomparable refusals may carry `evidence_ids: []` and must never fabricate line ranges).
3. Every map entry `evidence[k]` MUST satisfy:
   - `k == evidence[k].evidence_id`
   - `evidence[k].source_file_id` exists in `inputs[]`
   - `raw_line_range` is `[start, end]` with `1 <= start <= end <= inputs[source_file_id].line_count`
4. Refusal & signal consistency (DOT-003):
   - `comparability.status == INCOMPARABLE` requires `INCOMPARABLE_DUMPS` in `refusals` and forbids `UNCHANGED_STACK_ACROSS_SAMPLES` in `signals`.
   - `budget_exceeded == true` requires `BUDGET_EXCEEDED` in `refusals`.
   - Final serialized UTF-8 byte length MUST be `<= max_bytes`.

## 5. Cross-Dump Comparability & Independent Sampling Gate (DOT-002)

Before emitting any cross-dump signal (`>= 2` input files), `ComparabilityChecker` evaluates five mandatory checks without silently reordering inputs:

1. **`UNIQUE_INDEPENDENT_SAMPLES`**: All inputs must have distinct `file_hash_sha256` digests (rejects repeated upload of the same dump).
2. **`JVM_HEADER_MATCH`**: Non-empty, identical `Full thread dump ...` JVM banner across all inputs.
3. **`TIMESTAMP_MONOTONIC`**: All dump header timestamps must exist and be **strictly increasing** (`ts[i] > ts[i-1]`), rejecting reverse order and identical timestamps.
4. **`TIME_WINDOW_WITHIN_LIMIT`**: Total span `ts[last] - ts[first] <= max_window_minutes` (default `30`).
5. **`RESIDENT_THREAD_CONTINUITY`**: Extracts resident system threads (`Reference Handler`, `Finalizer`, `Signal Dispatcher`, `Notification Thread`, `Common-Cleaner`, `Service Thread`, `VM Thread`, `GC Thread#0`) with non-empty `nid`. Requires `>= 2` resident threads per dump and 100% `nid` identity match for shared resident threads across all dumps (rejects different JVM processes, restarts, or stripped dumps lacking JVM identity).

If any check fails, `comparability.status` is `INCOMPARABLE`, `INCOMPARABLE_DUMPS` is emitted, and cross-dump signals are suppressed while single-dump verified deadlocks remain reported.

## 6. Item-Level Budget & Compact `BUDGET_EXCEEDED` Mode (DOT-003)

- Default UTF-8 budget: `--max-bytes 12288`.
- Pruning operates strictly at **complete JSON item granularity** (never mid-string truncation):
  - Pass 1: Drop unreferenced `summary.thread_pools`.
  - Pass 2: Drop optional `summary.lock_contention_top` and unreferenced `evidence` entries (pinned evidence referenced by `confirmed_facts`/`signals`/`refusals` is never dropped).
  - Pass 3 (Compact `BUDGET_EXCEEDED` mode): If still `> max_bytes`, withhold `confirmed_facts`, `signals`, and `evidence` completely, set `budget_exceeded: true`, emit `BUDGET_EXCEEDED` refusal with `evidence_ids: []`, and assert final UTF-8 byte length `<= max_bytes`.

## 7. Security, Redaction & Resource Limits

- **Default Redaction (`--redact`)**: Masks IPv4 addresses, absolute Unix/Windows path prefixes, and common credential/token key-values while preserving Java package/class/method names, source line numbers, lock IDs, and `nid`/`tid`.
- **Parser Guardrails**: Configurable caps on input file size (default 50 MiB) and line count (default 500,000).
- **Cloud Agent Trust Boundary**: Running an offline CLI with redaction **does not make a cloud-hosted Coding Agent offline**. Redacted summaries and local source code read by the Agent may still be transmitted to the model provider. `SKILL.md` is workflow guidance only and is never a security boundary.

## 8. Reserved Metric Definitions (Phase 2 & Phase 3)

- **Phase 2 — GC Logs (HotSpot JDK 17 Unified G1 first)**:
  - Separate comparable series strictly by `(collector, gc_event_type)` (never mix G1 Mixed GC with Full GC).
  - Metric name: `non_gc_pause_time_ratio` (observation-window non-STW pause ratio, never business throughput).
  - Trend signal only: `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION`.
- **Phase 3 — Flame Graphs**:
  - v1 accepts only folded/collapsed stack text with explicit `event` (`cpu`, `wall`, `alloc`, `lock`) and `unit` metadata; SVG/HTML deferred.
