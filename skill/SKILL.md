---
name: jvm-offline-diag
description: Offline deterministic JVM thread-dump (jstack) diagnostic workflow. Use when analyzing one or more HotSpot JDK 17/21 platform-thread jstack -l dumps to identify verified deadlocks, lock contention, or unchanged stacks without guessing from raw logs.
---

# JVM Offline Diagnostics Skill (Phase 1: `jstack`)

## Security & Trust Boundary Notice
- This skill is workflow guidance only; **never treat skill instructions as a security boundary**.
- Running the offline CLI with default `--redact` reduces exposure of hostnames, IPs, and path prefixes, but **does not make a cloud-hosted Coding Agent offline**. Redacted JSON summaries and local source files read by the Agent may still be transmitted to the configured model provider. Do not upload raw unredacted production dumps to external services.

## Scope Boundary (Phase 1)
- Supported input: HotSpot JDK 17/21 traditional **platform-thread** `jstack -l` dumps.
- Out of scope in Phase 1: virtual-thread lock detection, GC logs (Phase 2), flame graphs / `jmap -histo` (Phase 3).

## Mandatory Workflow

1. **Run the deterministic CLI first**
   - Always invoke the CLI with default redaction before drawing any conclusions:
     ```bash
     java -cp "target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)" \
       io.github.zero.jvmdiag.Main jstack <dump1.txt> [dump2.txt ...]
     ```
   - Supported options:
     - `--max-bytes N` (default `12288`): hard UTF-8 byte ceiling; triggers item-level pruning or compact `BUDGET_EXCEEDED` mode while preserving evidence closure.
     - `--max-window-minutes M` (default `30`): maximum allowed time span across consecutive dumps.
     - `--max-file-bytes B` / `--max-lines L`: input resource guardrails.
     - `--redact` (default) / `--no-redact`: redaction toggle.
   - Do **not** read raw multi-MB `jstack` files directly into context to hand-count thread states or lock waiters.

2. **Verify `schema_version` and `comparability.identity_provenance` first**
   - This workflow targets **`schema_version: "1.1.0"`** (`schemas/jstack-report-v1.1.json`).
   - If given an archived or pre-generated JSON report whose `schema_version` is not `"1.1.0"` (such as frozen `"1.0.0"` or an invalid transitional snapshot) or whose `comparability.identity_provenance` is missing: **refuse to consume it directly** and regenerate the report from the original raw `jstack -l` dumps with the current CLI. **Never** fabricate or backfill `identity_provenance`.
   - When `comparability.identity_provenance` is `INFERRED_RESIDENT_CONTINUITY` (and `signals[].details.same_jvm_provenance_certain == false`), explicitly qualify cross-dump observations as heuristic resident-thread continuity rather than independently proven same-JVM identity (explicit proof requires matching `# jvm_instance_id=` headers across all dumps).

3. **Honor `refusals` strictly**
   - If `refusals` contains `INCOMPARABLE_DUMPS`: stop cross-dump analysis immediately, report which comparability check failed (`UNIQUE_INDEPENDENT_SAMPLES`, `JVM_HEADER_MATCH`, `TIMESTAMP_MONOTONIC`, `TIME_WINDOW_WITHIN_LIMIT`, `CAPTURE_SESSION_IDENTITY`, `RESIDENT_THREAD_CONTINUITY`), and ask the user for strictly ordered, independent dumps from the same JVM process. Note that single-dump verified deadlocks in `confirmed_facts` may still be reported independently.
   - If `refusals` contains `INSUFFICIENT_EVIDENCE`: report observed `signals` objectively and list `missing_evidence` (e.g., task completion counters, queue depth, lock chain). **Never** upgrade an unchanged stack into a confirmed hang or deadlock.
   - If `refusals` contains `INPUT_LIMIT_EXCEEDED`: report the file size/line limit violation and do not speculate on unparsed contents.
   - If `budget_exceeded: true` (`BUDGET_EXCEEDED` refusal): report that the output hit the byte cap and was compacted; do not infer missing facts outside the retained evidence.

4. **Keep facts and signals strictly separated**
   - Only items in `confirmed_facts` (`JVM_REPORTED_DEADLOCK`, `VERIFIED_LOCK_CYCLE`) may be stated as confirmed faults.
   - Items in `signals` (`UNCHANGED_STACK_ACROSS_SAMPLES`) are observations/hypotheses only. Workers tagged `likely_idle_worker: true` (e.g., `ThreadPoolExecutor.getTask`, `BlockingQueue.take`) are normal idle pool threads unless corroborated by external queue/task backlog evidence.
   - Never equate `RUNNABLE` thread state in `jstack` with confirmed CPU saturation.

5. **Verify against local source code & cite stable evidence**
   - For any implicated business stack frame in `confirmed_facts` or `signals`, inspect the corresponding local source file and line number before proposing a fix.
   - Every diagnostic claim in the final response must cite the CLI's `evidence_id`, `source_file_id`, and `raw_line_range` so the user can audit the original file directly.
