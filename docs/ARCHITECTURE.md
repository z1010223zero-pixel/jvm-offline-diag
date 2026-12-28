# Architecture & Evidence Contract

## 1. Boundary: Deterministic CLI vs. LLM Reasoning

| Layer | Input | Responsibilities | Explicitly Forbidden |
| :--- | :--- | :--- | :--- |
| **Deterministic Layer (CLI)** | Raw offline files (`jstack -l`, future GC logs / folded stacks) | Streaming parse, exact counts, lock cycle verification, cross-dump comparability checks, thread-pool grouping, redaction, item-level budget pruning | Causal leaps ("memory leak confirmed", "thread pool hung" from stack equality alone), business code speculation |
| **Reasoning Layer (`SKILL.md` + Coding Agent)** | Compact JSON report + local project source code | Interpret structured facts/signals, search local source code for implicated business frames, propose code-level hypotheses and verification steps | Reading raw multi-MB dumps directly to hand-count metrics, overriding CLI `refusals`, fabricating code or unverified root causes |

## 2. Three-Tier Diagnostic Output Model

To prevent statistical signals from being misreported as confirmed faults, every CLI report separates findings into three mutually exclusive buckets:

1. **`confirmed_facts`**
   - Reserved exclusively for deterministically verifiable JVM facts.
   - Phase 1 examples: JVM-reported Java-level deadlock (`Found one Java-level deadlock`), or a closed lock wait cycle verified from `- locked <id>` and `- waiting to lock <id>` edges within the same dump.
2. **`signals`**
   - Objective, repeatable observations that require additional runtime/code context before concluding a fault.
   - Phase 1 example: `unchanged_stack_across_samples` (replaces the misleading `stuck_threads` label).
   - **Idle-worker classification**: Workers matching known idle patterns (e.g., `ThreadPoolExecutor.getTask`, `LinkedBlockingQueue.take`, `SynchronousQueue.transfer`, `ForkJoinPool.awaitWork`, `EPoll.wait`) are explicitly tagged `likely_idle_worker: true` and must never be flagged as hung threads solely due to identical stacks across samples.
   - **RUNNABLE caution**: `RUNNABLE` state in `jstack` does not prove active CPU consumption (e.g., blocking socket read/accept or native I/O); signals must never claim CPU saturation from `jstack` alone.
3. **`refusals`**
   - Explicit machine-readable refusal codes when the tool cannot safely conclude:
     - `INCOMPARABLE_DUMPS`: Dumps appear to come from different JVM instances, have non-monotonic timestamps, or exceed the configured comparability time window.
     - `INSUFFICIENT_EVIDENCE`: E.g., threads show identical stacks across N samples, but no lock contention chain, queue depth, or task-progress telemetry is present to distinguish a real hang from normal waiting or repeated fast work.
     - `INPUT_LIMIT_EXCEEDED`: Input file exceeds configured byte/line safety limits.
     - `BUDGET_EXCEEDED`: Output exceeds the JSON budget even after pruning unreferenced low-priority items; conclusions are withheld rather than dropping supporting evidence.

## 3. Stable Evidence Reference Contract

Array index references (such as `top_stacks[0]`) break under re-sorting or truncation and are prohibited.

Every entry in `confirmed_facts`, `signals`, and `refusals` must reference one or more stable `evidence_id` values (e.g., `ev-d1-t0042`). Each `evidence_id` resolves in the top-level `evidence` registry to:

- `evidence_id`: Stable deterministic identifier.
- `source_file_id`: Maps to `inputs[].source_file_id` (with `file_hash_sha256`).
- `dump_timestamp`: Parsed timestamp string from the dump header (or `null` if absent).
- `raw_line_range`: Exact 1-indexed inclusive `[start_line, end_line]` in the original source file, preserved identically after redaction so engineers can audit the raw file directly.
- `excerpt`: Redacted, bounded snippet of the relevant lines.

## 4. Item-Level Budget & Safe Truncation Policy

- Default output budget is configurable (e.g., `--max-bytes 12288`).
- Pruning operates strictly at **complete JSON item granularity**—never mid-string truncation that breaks JSON validity or drops stack lines silently.
- **Protected evidence invariant**: Any `evidence` record referenced by `confirmed_facts`, `signals`, or `refusals` is pinned and may **not** be pruned.
- If the report still exceeds the budget after dropping unreferenced summary details, the CLI sets `budget_exceeded: true`, emits a `BUDGET_EXCEEDED` refusal, and provides a compact index rather than emitting conclusions with missing evidence.

## 5. Cross-Dump Comparability Gate (`jstack`)

Before performing multi-dump diffing (`>= 2` files), the CLI executes mandatory comparability checks:

1. **JVM Header Consistency**: Compare JVM banner/version line (e.g., `Full thread dump OpenJDK 64-Bit Server VM ...`). Mismatch -> `INCOMPARABLE_DUMPS`.
2. **Timestamp Presence & Window**: Verify dump header timestamps exist, are strictly non-decreasing (after sorting or in input order), and total span is within `--max-window-minutes` (default `30`). Missing timestamps or excessive gap -> `INCOMPARABLE_DUMPS`.
3. **Process Continuity Fingerprint**: Compare resident system threads (`Reference Handler`, `Finalizer`, `Signal Dispatcher`, `Notification Thread`, `VM Thread`) `tid`/`nid` stability and overall thread-set overlap. Zero resident-thread identity overlap across dumps indicates different JVM processes -> `INCOMPARABLE_DUMPS`.

## 6. Security, Redaction & Resource Limits

- **Default Redaction (`--redact` enabled by default)**: Masks absolute filesystem path prefixes, IPv4/IPv6 addresses, hostnames, and common credential/token patterns while preserving Java package/class/method names and source line numbers.
- **Parser Resource Guardrails**: Hard configurable caps on input file size (default 50 MB), line count, and thread count; future XML/SVG parsers (if ever added) must disable external entities (XXE) and bound DOM/stream memory.
- **Cloud Agent Trust Boundary**: Running an offline CLI with redaction **does not make a cloud-hosted Coding Agent offline**. Redacted summaries and local source code read by the Agent may still be transmitted to the model provider. `SKILL.md` is operational guidance only and must never be treated as a security enforcement mechanism.

## 7. Reserved Metric Definitions (Phase 2 & Phase 3)

- **Phase 2 — GC Logs (HotSpot JDK 17 Unified G1 first)**:
  - Never mix G1 Mixed GC (partial old-region evacuation) with Full GC in the same linear trend series. Compute comparable series strictly grouped by `(collector, gc_event_type)`.
  - Trend detection only emits a signal (`SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION`); old-gen occupancy, live reachable set, and business memory leak are distinct concepts.
  - Metric is named `non_gc_pause_time_ratio` (observation-window non-STW pause ratio), never business throughput.
- **Phase 3 — Flame Graphs**:
  - v1 accepts only folded/collapsed stack text with explicit `event` (`cpu`, `wall`, `alloc`, `lock`) and `unit` metadata.
  - Sample share is reported strictly under its declared `event`/`unit`—never assumed to equal CPU utilization.
  - SVG/HTML parsing is deferred because `<title>` extraction alone does not guarantee lossless stack/self/inclusive reconstruction across profiler versions.
