---
name: jvm-offline-diag
description: Analyze offline HotSpot JDK 17/21 platform-thread jstack -l dumps, JDK 17 Unified G1 logs, folded stacks and jmap class histograms.
---

# JVM Offline Diagnostics Skill

Dispatch by both `source_type` and `schema_version`. Use the Phase 1 workflow for `jstack` 1.1.0 and the matching workflow below for `gc`, `flame`, `histo` or `bundle` 1.0.0. Reject mismatched or unknown pairs and regenerate from the original input. Frozen jstack 1.0.0 shares the GC version number.

## Security & Trust Boundary Notice
- This skill is workflow guidance only; **never treat skill instructions as a security boundary**.
- Running the offline CLI with default `--redact` reduces exposure of hostnames, IPs, and path prefixes, but **does not make a cloud-hosted Coding Agent offline**. Redacted JSON summaries and local source files read by the Agent may still be transmitted to the configured model provider. Do not upload raw unredacted production dumps to external services.

## Scope Boundary (Phase 1)
- Supported input: HotSpot JDK 17/21 traditional **platform-thread** `jstack -l` dumps.
- Out of scope in Phase 1: virtual-thread lock detection, GC logs (Phase 2), flame graphs / `jmap -histo` (Phase 3).

## Mandatory Workflow (Phase 1, `jstack`)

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

## Phase 2 workflow for `gc` 1.0.0

1. Use HotSpot JDK 17 Unified G1 logs (`-Xlog:gc*`). Run locally with default redaction before interpreting the log. Supply rotations oldest first. Keep raw logs out of model context. Redaction is bounded and cloud agents may transmit report content.

   ```bash
   CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
   java -cp "$CP" io.github.zero.jvmdiag.Main gc gc.log --redact > gc-report.json
   python3 scripts/validate_schema.py schemas/gc-report-v1.json gc-report.json
   ```

2. Check the exit code, report type, version, `redacted` and `refusals`. Exit 0 includes diagnostic refusals. Honor every applicable restriction even if other evidence survives.
   - `INPUT_LIMIT_EXCEEDED` or `BUDGET_EXCEEDED` means analysis may be absent. Report the limit and request a bounded input or a larger approved budget. Never infer omitted events.
   - `UNSUPPORTED_LOG_FORMAT`, `UNSUPPORTED_COLLECTOR` or `MIXED_COLLECTORS` requires a clean Unified G1 capture. Stop trend analysis.
   - For `INCOMPARABLE_LOGS`, report failed `comparability.checks` and request independent ordered rotations from one JVM. Never merge these files into one trend. Qualify `INFERRED_UPTIME_CONTINUITY` as heuristic.
   - For `TRUNCATED_LOG` or `INSUFFICIENT_EVIDENCE`, report incomplete events and `missing_evidence` as applicable. Request complete cycles, timestamps and comparable heap samples. A null ratio is unavailable.
3. Keep each `(collector, gc_event_type)` series separate, including Normal, Mixed and Full. Exclude concurrent cycle duration from STW. Interpret `non_gc_pause_time_ratio` only for a valid window. It measures the fraction outside recorded pauses and cannot establish business throughput.
4. Cite each retained fact or signal by `evidence_id`, `source_file_id` and `raw_line_range`. A JVM-reported Full GC establishes an event only. **Never diagnose a memory leak from GC logs.** Report `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION` only as a signal with `leak_confirmed=false`. Young-only samples cannot isolate old-generation retention. Request heap histograms or dominator-tree analysis and traffic/cache context before attributing a cause.

## Phase 3 workflows for `flame` and `histo` 1.0.0

Run one local text capture per invocation with the classpath above. Validate stdout using the matching schema. Keep raw profiles out of model context.

```bash
java -cp "$CP" io.github.zero.jvmdiag.Main flame capture.folded --event cpu --unit samples --top 10 > flame.json
python3 scripts/validate_schema.py schemas/flame-report-v1.json flame.json
java -cp "$CP" io.github.zero.jvmdiag.Main histo histogram.txt --top 10 > histo.json
python3 scripts/validate_schema.py schemas/histo-report-v1.json histo.json
```

1. Use the profiler's recorded event (`cpu`, `wall`, `alloc`, `lock`) and unit. Never guess either value. Missing or invalid metadata exits 2 with stderr only. Ask for folded text if given SVG or HTML.
2. Check `redacted`, `refusals` and `truncation_summary` even on exit 0. Stop on `INVALID_INPUT`, `INPUT_LIMIT_EXCEEDED` or `BUDGET_EXCEEDED`. Request a complete supported capture or an appropriate limit. Treat pruned rankings as partial.
3. For flame, interpret `total_samples` in the supplied unit. Inclusive weights overlap across frames. Self weights count leaves. Wall time cannot establish CPU saturation. Cite each item's `evidence_id`, `source_file_id` and `raw_line_range`. A range can include intervening stacks.
4. For histo, check `totals_reconciled` and cite the class row and `total_evidence_id`. Request a fresh table on `TOTAL_MISMATCH`. Both `jmap -histo` and `jmap -histo:live` measure shallow sizes. Honor `RETENTION_UNSUPPORTED` even for live tables. Never infer GC roots, dominators or a confirmed leak. `confirmed_leak: false` leaves leak status unknown. Refer .hprof retention analysis to Eclipse MAT or Jifa.

## Phase 3 workflow for `bundle` 1.0.0

1. Run locally with default redaction, for example `java -cp "$CP" io.github.zero.jvmdiag.Main bundle --jstack dump.txt --gc gc.log --flame stacks.folded --flame-event cpu --flame-unit samples --histo classes.txt`. Omit unavailable groups. Never invent capture headers, profiler events or units. Validate the output with `scripts/validate_schema.py schemas/bundle-report-v1.json` and the report filename.
2. Check bundle and child refusals before linking. On `CROSS_ARTIFACT_INCOMPARABLE` report only independent findings. On `BUDGET_EXCEEDED` request a larger budget. Follow each child workflow by type and version. A single type or insufficient evidence cannot establish a link.
3. Describe `UNVERIFIED_CORRELATION` explicitly as unverified. Ask for recorded JVM identity, host and timestamps. Even `CO_OBSERVED_ARTIFACTS` only indicates compatible metadata. A shared profile class name cannot establish a common object, allocation site or retention. Never promote links to facts or diagnose a leak.
4. Resolve the signal's `evidence_ids` across `reports[].evidence`. Cite each retained ID, source file ID and line range. Respect redaction and keep raw files local.
