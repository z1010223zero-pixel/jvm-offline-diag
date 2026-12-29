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
   - Phase 1:
     - `JVM_REPORTED_DEADLOCK` (from HotSpot's deadlock footer). Preserves **every** independent `Found one Java-level deadlock:` cycle emitted before `Found N deadlocks.` with its own exact non-overlapping `raw_line_range` and cycle attribution (`DOT-007`). When multiple threads in the same dump share a display name, footer participants are bound to a specific thread instance **only** when the footer's lock object/synchronizer IDs uniquely prove a single candidate; unrelated same-name bystanders are never attached, and unresolvable duplicate names are recorded explicitly in `ambiguous_thread_bindings` while retaining the trusted footer evidence without guessing.
     - `VERIFIED_LOCK_CYCLE` (closed wait-for cycle within the same dump, keyed strictly by unique per-dump thread instance key rather than display name). Supports:
       - Traditional monitor wait-for edges (`- waiting to lock <0x...>` -> `- locked <0x...>`), and
       - Ownable synchronizer wait-for edges (`- parking to wait for <0x...>` -> `Locked ownable synchronizers: - <0x...>` from `jstack -l`), **only** when (a) another thread in the same dump explicitly proves exclusive ownership of the exact same synchronizer instance, AND (b) the waiting thread is in untimed `WAITING` state inside an exclusive lock-acquire frame (`AbstractQueuedSynchronizer.acquire` / `ReentrantLock` / `ReentrantReadWriteLock$WriteLock`).
     - **Explicit Non-Deadlock / Refusal Boundary (Issue #2 & DOT-012 / Issue #7)**: Unowned `parking to wait for` frames (such as `ConditionObject`, `BlockingQueue`, `Semaphore`, `CountDownLatch`, or plain `jstack` captured without `-l`), timed waits (`TIMED_WAITING` / `tryLock(timeout)` / `parkNanos` / `parkUntil`), diagnostic-only `LockSupport.park(blocker)` without lock-acquire frames, healthy waiting, and acyclic wait chains are **never** inferred as deadlocks. In malformed dumps where two or more distinct thread blocks share an identical non-empty `tid` or `nid`, `LockAnalyzer` keys internal thread records by unique per-dump block index, conservatively excludes conflicting thread blocks (and any lock ambiguously held by multiple threads) from wait-for cycle inference and footer binding, and emits an `INSUFFICIENT_EVIDENCE` refusal referencing the conflicting thread evidence IDs.
     - **Contention Summary Scope**: `summary.lock_contention_top` aggregates traditional object monitor contention (`- waiting to lock` / `- locked`) only; JUC ownable synchronizers (`java.util.concurrent.locks.*`) are covered under `confirmed_facts` (`JVM_REPORTED_DEADLOCK` / `VERIFIED_LOCK_CYCLE`) when explicit ownership proof is present.
   - **Independent reporting rule**: Single-dump verified deadlocks are still reported in `confirmed_facts` even when multi-dump comparability is `INCOMPARABLE`.
2. **`signals`**
   - Objective, repeatable observations requiring additional runtime/code context before concluding a fault.
   - Phase 1: `UNCHANGED_STACK_ACROSS_SAMPLES` (only emitted when `comparability.status == COMPARABLE` and `>= 2` independent samples exist). Cross-sample thread tracking requires unique, non-empty `(name, tid, nid)` matching across dumps, never falls back to display-name-only matching when `tid` or `nid` is missing, and skips ambiguous duplicate `(name, tid, nid)` threads within a dump (`DOT-002` / `Issue #5`).
   - **Cross-sample state, provenance & idle evidence scope (DOT-002 / Issue #5)**:
     - Every `UNCHANGED_STACK_ACROSS_SAMPLES` signal carries `identity_provenance` (`EXPLICIT_CAPTURE_IDENTITY` vs. `INFERRED_RESIDENT_CONTINUITY`) and `same_jvm_provenance_certain` (`true` only when explicit capture identity matched across all dumps), preventing downstream agents from treating heuristic resident-thread continuity as independently verified same-JVM provenance.
     - Top-5 stack equality across samples is preserved even when thread states vary across samples; `details` reports `observed_states`, `state_sequences`, `state_consistent_across_samples`, `evidence_scope`, and sets `thread_state` to `"MIXED"` when multiple states are observed (never summarizing a multi-sample group with only sample 0's state).
     - `likely_idle_worker: true` is set **only** when **every** matched sample in the series matches a known idle marker (`ThreadPoolExecutor.getTask`, `LinkedBlockingQueue.take`, `SynchronousQueue.transfer`, `ForkJoinPool.awaitWork`, `EPoll.wait`, etc.) and is not `BLOCKED`; an idle marker that disappears in a later sample never triggers a cross-sample idle classification.
     - **Intermediate Change Evidence Closure (`>= 3` samples, DOT-011 / Issue #6)**: Whenever 3 or more samples are compared and an intermediate sample (`0 < d < N - 1`) exhibits a deciding thread-state transition or idle-marker change relative to the first/previous sample, `ThreadPoolAnalyzer` registers and pins that intermediate sample's evidence entry in `signal.evidence_ids` (and records `intermediate_change_samples` / `intermediate_change_evidence_ids` in `details`), ensuring `BudgetPruner` either preserves the deciding middle evidence or switches explicitly to `BUDGET_EXCEEDED`.
   - **RUNNABLE caution**: `RUNNABLE` state in `jstack` does not prove active CPU consumption.
3. **`refusals`**
   - Explicit machine-readable refusal codes (all emitted as schema-compliant, `SemanticValidator`-verified JSON on stdout with exit code `0`, within `--max-bytes`):
     - `INCOMPARABLE_DUMPS`: Cross-dump comparability gate failed (duplicate files, non-increasing/identical timestamps, header mismatch, window exceeded, resident-thread `(tid, nid)` identity mismatch or duplicate `tid`/`nid`, or capture session header mismatch).
     - `INSUFFICIENT_EVIDENCE`: Non-idle threads show unchanged stacks across samples, but no verified deadlock, lock contention chain, queue depth, or task-progress telemetry exists.
     - `INPUT_LIMIT_EXCEEDED`: Input file exceeds configured byte or line safety limits (`--max-file-bytes` / `--max-lines`). Stops reading before full parse, records `file_hash_sha256: null` when rejected before hashing, emits `confirmed_facts: []`, `signals: []`, `evidence: {}`, and `refusals: [INPUT_LIMIT_EXCEEDED]` with `evidence_ids: []`.
     - `BUDGET_EXCEEDED`: Output exceeds `max_bytes` even after pruning unreferenced optional sections; conclusions are withheld rather than dropping pinned evidence.

## 4. Stable Evidence Reference Contract & Post-Prune Semantic Validation (DOT-001)

JSON Schema structural validation alone cannot detect dangling references or contradictory states. `SemanticValidator` executes **after** sorting, redaction, and budget pruning and enforces:

1. Every `evidence_id` referenced in `confirmed_facts`, `signals`, `refusals`, and `summary.lock_contention_top` MUST exist in `evidence`.
2. Every `confirmed_facts` and `signals` item MUST carry at least one `evidence_id` (input/budget/incomparable refusals may carry `evidence_ids: []` and must never fabricate line ranges).
3. Every map entry `evidence[k]` MUST satisfy:
   - `k == evidence[k].evidence_id`
   - `evidence[k].source_file_id` exists in `inputs[]`
   - `raw_line_range` is `[start, end]` with `1 <= start <= end <= inputs[source_file_id].line_count`
4. Comparability provenance, refusal, signal & budget consistency (DOT-002 / DOT-003 / Issue #4):
   - `comparability.status == SINGLE_DUMP` requires `identity_provenance == SINGLE_DUMP`.
   - `comparability.status == INCOMPARABLE` requires `identity_provenance == UNVERIFIED`, `INCOMPARABLE_DUMPS` in `refusals`, and forbids `UNCHANGED_STACK_ACROSS_SAMPLES` in `signals`.
   - `comparability.status == COMPARABLE` requires `identity_provenance` in `{EXPLICIT_CAPTURE_IDENTITY, INFERRED_RESIDENT_CONTINUITY}`.
   - `budget_exceeded == true` requires `BUDGET_EXCEEDED` in `refusals`.
   - Final serialized UTF-8 byte length written to `stdout` MUST be `<= max_bytes`.
   - Whenever `truncation_summary` is present, `truncation_summary.actual_bytes` MUST exactly equal the final serialized UTF-8 byte length (guaranteed via bounded fixed-point convergence across decimal digit boundaries).

## 5. Cross-Dump Comparability & Independent Sampling Gate (DOT-002)

Before emitting any cross-dump signal (`>= 2` input files), `ComparabilityChecker` evaluates mandatory checks without silently reordering inputs and emits an explicit `comparability.identity_provenance`:

1. **`UNIQUE_INDEPENDENT_SAMPLES`**: All inputs must have distinct `file_hash_sha256` digests (rejects repeated upload of the same dump).
2. **`JVM_HEADER_MATCH`**: Non-empty, identical `Full thread dump ...` JVM banner across all inputs.
3. **`TIMESTAMP_MONOTONIC`**: All dump header timestamps must exist and be **strictly increasing** (`ts[i] > ts[i-1]`), rejecting reverse order and identical timestamps.
4. **`TIME_WINDOW_WITHIN_LIMIT`**: Total span `ts[last] - ts[first] <= max_window_minutes` (default `30`).
5. **`CAPTURE_SESSION_IDENTITY`** (when optional `# jvm_instance_id=` and/or `# capture_session=` header comments appear before the thread body): The parser collects **all** `# jvm_instance_id=` and `# capture_session=` declarations separately. Intra-dump duplicate conflicting declarations, partial presence, or cross-dump mismatches on either header fail comparability (`INCOMPARABLE` / `UNVERIFIED`).
6. **`RESIDENT_THREAD_CONTINUITY`**: Extracts resident system threads (`Reference Handler`, `Finalizer`, `Signal Dispatcher`, `Notification Thread`, `Common-Cleaner`, `Service Thread`, `Monitor Deflation Thread`, `C1 CompilerThread0`, `C2 CompilerThread0`) with both non-empty native `tid` (ASLR `JavaThread*` pointer) and OS `nid`. Requires `>= 3` resident threads per dump including all 3 core HotSpot daemons (`Reference Handler`, `Finalizer`, `Signal Dispatcher`), zero missing `tid`/`nid`, zero duplicate resident thread names, zero duplicate/shared `tid` or `nid` across resident threads, and 100% `(tid, nid)` identity match for shared resident threads across all dumps.
7. **Explicit Provenance Distinction**:
   - `EXPLICIT_CAPTURE_IDENTITY`: All dumps carry non-conflicting, matching `# jvm_instance_id=` headers (with no conflicting `# capture_session=`) corroborated by `RESIDENT_THREAD_CONTINUITY`.
   - `INFERRED_RESIDENT_CONTINUITY`: Standard raw `jstack -l` dumps without `# jvm_instance_id=` (including dumps carrying `# capture_session=` batch metadata alone, which does not prove same JVM instance); continuity is explicitly marked as heuristic/inferred (not independently proven) in both `comparability.identity_provenance` and cross-dump signal `details`.
   - `UNVERIFIED`: Any check failed (`status == INCOMPARABLE`), `INCOMPARABLE_DUMPS` is emitted, and cross-dump signals are suppressed while single-dump verified deadlocks remain reported.

## 6. Item-Level Budget & Compact `BUDGET_EXCEEDED` Mode (DOT-003 & Issue #4)

- Default UTF-8 budget: `--max-bytes 12288`.
- `Main.java` writes the exact serialized UTF-8 `byte[]` directly to `stdout` (`out.write(utf8); out.flush();`) without appending an extra `println` line separator, so actual `stdout` byte length strictly satisfies `<= max_bytes` even at exact-boundary budgets.
- `BudgetPruner.updateActualBytes` uses bounded fixed-point convergence (max 8 iterations) so `truncation_summary.actual_bytes` always equals the exact final serialized UTF-8 byte length even across decimal digit-count jumps (`9 -> 10`, `99 -> 100`, `999 -> 1000`, `9999 -> 10000`).
- Pruning operates strictly at **complete JSON item granularity** (never mid-string truncation):
  - Pass 1: Drop unreferenced `summary.thread_pools`.
  - Pass 2: Drop optional `summary.lock_contention_top` and unreferenced `evidence` entries (pinned evidence referenced by `confirmed_facts`/`signals`/`refusals` is never dropped).
  - Pass 3 (Compact `BUDGET_EXCEEDED` mode): If still `> max_bytes`, withhold `confirmed_facts`, `signals`, and `evidence` completely, set `budget_exceeded: true`, emit `BUDGET_EXCEEDED` refusal with `evidence_ids: []`, and assert final UTF-8 byte length `<= max_bytes`.

## 7. Security, Redaction & Resource Limits (DOT-005, DOT-006 & Issue #1)

- **Default Redaction (`--redact`)**: Applied consistently across **all** exported report text fields (JVM banner, thread/pool names, lock contention details, confirmed fact/signal/refusal summaries, comparability check details, warnings, and evidence frames/lines). Masks URLs, userinfo URIs, email addresses, IPv4 and full/compressed IPv6 addresses, absolute Unix/Windows path prefixes, full or truncated PEM private key blocks, composite authentication headers (`Bearer`, `Basic`, `Digest`, `OAuth`, `AWS4-HMAC-SHA256`, `ApiKey`, `Token`, multi-value `Cookie`/`Set-Cookie`, `X-Api-Key`/`X-Auth-Token`), quoted (`key="val"` / `key='val'`), escaped-JSON (`\"key\":\"val\"`), quoted-key unquoted-value, and unquoted compound secret key-values (including structured `cookie`/`set-cookie` keys without leaving half-replaced fragments), and common token prefixes while preserving Java package/class/method names, timestamps, source line numbers, lock IDs, and `nid`/`tid`. Verified with explicit positive arrival controls (`redact=false` proving every synthetic marker reaches both full and compact `BUDGET_EXCEEDED` serialized CLI JSON surfaces before asserting zero leakage under `redact=true`).
- **Parser Guardrails**: Configurable caps on input file size (`--max-file-bytes`, default 50 MiB) and line count (`--max-lines`, default 500,000), returning machine-readable `INPUT_LIMIT_EXCEEDED` JSON on violation.
- **Cloud Agent Trust Boundary**: Running an offline CLI with redaction **does not make a cloud-hosted Coding Agent offline**. Redacted summaries and local source code read by the Agent may still be transmitted to the model provider. `SKILL.md` is workflow guidance only and is never a security boundary.

## 8. Reserved Metric Definitions (Phase 2 & Phase 3)

- **Phase 2 — GC Logs (HotSpot JDK 17 Unified G1 first)**:
  - Separate comparable series strictly by `(collector, gc_event_type)` (never mix G1 Mixed GC with Full GC).
  - Metric name: `non_gc_pause_time_ratio` (observation-window non-STW pause ratio, never business throughput).
  - Trend signal only: `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION`.
- **Phase 3 — Flame Graphs**:
  - v1 accepts only folded/collapsed stack text with explicit `event` (`cpu`, `wall`, `alloc`, `lock`) and `unit` metadata; SVG/HTML deferred.

## 9. Schema Versioning & Compatibility Policy (DOT-008)

- **Immutability of published schemas**: Once a schema version is published with `additionalProperties: false`, its contract is frozen and never mutated in place.
- **`1.0.0` (`schemas/jstack-report-v1.json`)**: Frozen baseline contract (`schema_version: "1.0.0"`, `comparability` without `identity_provenance`).
- **`1.1.0` (`schemas/jstack-report-v1.1.json`)**: Active Phase 1 contract (`schema_version: "1.1.0"`), explicitly adding required `comparability.identity_provenance` (`SINGLE_DUMP | EXPLICIT_CAPTURE_IDENTITY | INFERRED_RESIDENT_CONTINUITY | UNVERIFIED`).
- **Consumer Migration & Rejection Policy**: Downstream consumers and `skill/SKILL.md` must dispatch strictly on `schema_version`. Archived `1.0.0` reports and invalid transitional snapshots (such as an unpublished `1.0.0` payload carrying `identity_provenance`) are explicitly rejected by `v1.1.0` consumers and must be regenerated from the original raw `jstack -l` dumps — never silently backfilling `identity_provenance`. CI enforces this matrix (frozen multi-dump `1.0.0`, live `1.1.0`, transitional rejection, and strict consumer dispatch) via `scripts/verify_schema_compat.py`.
