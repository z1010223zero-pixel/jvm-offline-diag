---
name: jvm-offline-diag
description: Offline deterministic JVM thread-dump (jstack) diagnostic workflow. Use when analyzing one or more jstack -l thread dumps to identify verified deadlocks, lock contention, or unchanged stacks without guessing from raw logs.
---

# JVM Offline Diagnostics Skill (Phase 1: `jstack`)

## Security & Trust Boundary Notice
- This skill is workflow guidance only; **never treat skill instructions as a security boundary**.
- Running the offline CLI with `--redact` reduces exposure of hostnames, IPs, and path prefixes, but **does not make a cloud-hosted Coding Agent offline**. Redacted JSON summaries and local source files read by the Agent may still be transmitted to the configured model provider. Do not upload raw unredacted production dumps to external services.

## Mandatory Workflow

1. **Run the deterministic CLI first**
   - Always invoke `jvm-diag jstack <dump1.txt> [dump2.txt ...]` (with default `--redact`) before drawing any conclusions.
   - Do **not** read raw multi-MB `jstack` files directly into context to hand-count thread states or lock waiters.

2. **Honor `refusals` strictly**
   - If `refusals` contains `INCOMPARABLE_DUMPS`: stop cross-dump analysis immediately, report which comparability check failed, and ask the user for dumps from the same JVM process within a continuous time window.
   - If `refusals` contains `INSUFFICIENT_EVIDENCE`: report the observed `signals` objectively and explicitly list `missing_evidence` (e.g., task progress logs, queue depth, lock chain). **Never** upgrade an unchanged stack into a confirmed hang or deadlock.
   - If `budget_exceeded: true`: report that the summary exceeded output budget and do not fabricate conclusions from missing evidence.

3. **Keep facts and signals strictly separated**
   - Only items in `confirmed_facts` (`JVM_REPORTED_DEADLOCK`, `VERIFIED_LOCK_CYCLE`) may be stated as confirmed faults.
   - Items in `signals` (`UNCHANGED_STACK_ACROSS_SAMPLES`) are hypotheses only. Workers tagged `likely_idle_worker: true` (e.g., `ThreadPoolExecutor.getTask`, `BlockingQueue.take`) are normal idle pool threads unless corroborated by external queue/task backlog evidence.
   - Never equate `RUNNABLE` thread state in `jstack` with confirmed CPU saturation.

4. **Verify against local source code & cite stable evidence**
   - For any implicated business stack frame in `confirmed_facts` or `signals`, inspect the corresponding local source file and line number before proposing a fix.
   - Every diagnostic claim in the final response must cite the CLI's `evidence_id`, `source_file_id`, and `raw_line_range` so the user can audit the original file directly.
