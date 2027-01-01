# jvm-offline-diag

[![GitHub Release target v0.2.0](https://img.shields.io/badge/GitHub_Release-target_v0.2.0-blue)](https://github.com/z1010223zero-pixel/jvm-offline-diag/releases)
[![CI](https://img.shields.io/github/actions/workflow/status/z1010223zero-pixel/jvm-offline-diag/ci.yml?branch=main&label=CI)](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/workflows/ci.yml)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)
[![174+ Tests](https://img.shields.io/badge/Tests-174%2B-brightgreen)](src/test)
![Zero-Attach Offline](https://img.shields.io/badge/Zero--Attach-Offline-teal)
![License unspecified](https://img.shields.io/badge/License-unspecified-lightgrey)

**Turn saved JVM diagnostics into JSON you can trace back to the original lines.**
Check a deadlock, inspect G1 pauses, rank hot frames or compare a profile with a class histogram.
The CLI runs locally without attaching to a JVM, starting a daemon or uploading captures.

## 30-second Quickstart

Run the shaded JAR with **Java 17+**. To try the bundled fixtures, build once from the repository root with Maven 3.8+ and a JDK, then run these commands from `target/`. The first build may need to download dependencies.

```bash
mvn -B clean package
cd target
java -jar jvm-offline-diag-0.2.0.jar jstack ../fixtures/jstack/bt01_deadlock/dump1.txt > jstack.json
java -jar jvm-offline-diag-0.2.0.jar gc ../fixtures/gc/gc_bt02_growth_g1/gc.log > gc.json
java -jar jvm-offline-diag-0.2.0.jar flame ../fixtures/flame/recursive.folded --event cpu --unit samples > flame.json
java -jar jvm-offline-diag-0.2.0.jar histo ../fixtures/histo/arrays.txt > histo.json
java -jar jvm-offline-diag-0.2.0.jar bundle --jstack ../fixtures/bundle/threads.txt --gc ../fixtures/bundle/incident.log --flame ../fixtures/bundle/profile.folded --flame-event cpu --flame-unit samples --histo ../fixtures/bundle/classes.txt --max-bytes 32768 > bundle.json
cd ..
```

For an offline machine, copy only **`target/jvm-offline-diag-0.2.0.jar`** and supply your own local paths. Maven Shade keeps the unbundled build as `original-*.jar`.

### What did the JVM actually report?

In the first example the JVM explicitly reports a deadlock. Follow `ev-d1-dl1` to lines 162–187 of the dump. Here are selected fields from the redacted `jstack.json` (one evidence entry shown).

```json
{
  "redacted": true,
  "confirmed_facts": [{
    "code": "JVM_REPORTED_DEADLOCK",
    "evidence_ids": ["ev-d1-dl1", "ev-d1-t11", "ev-d1-t12"]
  }],
  "signals": [],
  "refusals": [],
  "evidence": {
    "ev-d1-dl1": {
      "evidence_id": "ev-d1-dl1",
      "source_file_id": "d1",
      "raw_line_range": [162, 187]
    }
  }
}
```

**Check `refusals` even on exit 0.** Treat `signals` as leads to investigate. Repeated stacks alone cannot confirm a deadlock. See the [incident recipes](docs/CLI_RECIPES.md) for exit codes, input limits and a sharing checklist.

## Coding Agent Skill

See the [agent integration guide](docs/AGENT_INTEGRATION.md) for Claude Code, Cursor, OpenCode and optional MCP Context Shield pairing.

Give **Claude Code, Cursor or OpenCode** the [workflow in `skill/SKILL.md`](skill/SKILL.md) as project context. For the fixture above, try this prompt from the repository root:

> Follow skill/SKILL.md. Run the shaded JAR in target/ on fixtures/jstack/bt01_deadlock/dump1.txt with default redaction. Check source_type and schema_version. Cite evidence IDs, file IDs and line ranges for the lock cycle. Separate confirmed facts from signals and explain any refusals before suggesting source files to inspect.

The CLI runs offline. A hosted agent may send reports and source code to its provider. Keep raw production captures private and review redacted output before sharing. **Phase 1 live Coding Agent E2E remains AUTHOR-RUN / PARTIAL.**

## Supported inputs and limits

- **Threads** — HotSpot JDK 17 and 21 platform-thread `jstack -l` dumps. JDK 21 virtual-thread markers trigger an `INSUFFICIENT_EVIDENCE` refusal for virtual-thread lock ownership, deadlocks and pinning.
- **GC** — The review target is HotSpot JDK 17 Unified G1 (`-Xlog:gc*`). JDK 17 capture verification remains open. The two HotSpot 21.0.2 captures in the [fixture pack](fixtures/gc/README.md) do not establish JDK 21 GC support.
- **Profiles and heap** — Folded stacks with explicit metadata and HotSpot class histograms. Both fixture sets are synthetic. For retained size, dominators or paths to GC roots, open an authorized `.hprof` locally in **Eclipse MAT**.

<details>
<summary>Validate the five Quickstart reports locally</summary>

From the repository root with Python 3 and `jsonschema` installed:

```bash
python3 scripts/validate_schema.py schemas/jstack-report-v1.1.json target/jstack.json
for kind in gc flame histo bundle; do
  python3 scripts/validate_schema.py "schemas/$kind-report-v1.json" "target/$kind.json"
done
python3 scripts/verify_schema_compat.py --v10-schema schemas/jstack-report-v1.json --v11-schema schemas/jstack-report-v1.1.json --v11-sample target/jstack.json
```

</details>

## Reading a GC report

Use `gc <log> [more-logs...]` in chronological order from one JVM. Redaction defaults to on. Inspect `refusals` even on exit 0. Legacy formats, mixed or unsupported collectors, incomplete cycles and incomparable rotations limit analysis. Check `comparability` before comparing files.

Dispatch by `source_type` and `schema_version` together. [GC 1.0.0](schemas/gc-report-v1.json) separates Young, Mixed and Full pauses. Concurrent cycle duration is excluded from stop-the-world time. `non_gc_pause_time_ratio` measures time outside recorded pauses, with no implication for business throughput. The growth example deliberately retains arrays. Five Full GCs are facts, while rising post-GC occupancy is a signal requiring independent heap and workload evidence. GC logs alone cannot confirm a memory leak.

## Reading a folded stack or class histogram

Both commands read one UTF-8 text file. Blank lines are ignored but count toward line numbers. Use `--top N` (default 10) to set each ranking's length. Default redaction applies to exported names. Use `--no-redact` only for trusted local inspection.

- [flame 1.0.0](schemas/flame-report-v1.json) takes root-to-leaf lines such as `app.Main;app.Work 7`. Supply `--event cpu|wall|alloc|lock` and `--unit` exactly once each. Units such as `samples`, `ns` and `bytes` start with a letter and can contain letters, digits, underscores, periods, slashes and hyphens (32 characters maximum). The CLI sums positive integer weights in that unit without conversion. Each stack contributes once per distinct frame to `top_inclusive` and once to its leaf in `top_self`. Ties use the original frame name. Each evidence range spans the first through last contributing line and may include unrelated stacks. No SVG or HTML processing.
- [histo 1.0.0](schemas/histo-report-v1.json) takes a complete HotSpot `jmap -histo` or `jmap -histo:live` table with a header, consecutive ranks starting at 1 and a final `Total`. It preserves raw array descriptors and omits module suffixes. Totals sum all rows before ranking limits. A disagreement in either column yields `TOTAL_MISMATCH` and `totals_reconciled: false`. Verify the capture before using those sums. Every report includes `RETENTION_UNSUPPORTED` and `confirmed_leak: false`. Shallow bytes cannot establish GC roots, dominators or a leak. Use Eclipse MAT or Jifa for .hprof retention analysis.

Exit 0 includes JSON refusals. Malformed, empty or overflowing input yields `INVALID_INPUT` with no partial ranking. Exceeding `--max-file-bytes` (50 MiB) or `--max-lines` (500,000) yields `INPUT_LIMIT_EXCEEDED`. The UTF-8 budget (`--max-bytes`, default 12,288) removes whole trailing entries and unused evidence. If no ranked prefix fits, `BUDGET_EXCEEDED` withholds the analysis. Exit 2 writes only to stderr for usage errors, including missing or invalid metadata and budgets too small for the refusal itself. File I/O errors exit 1.

## Correlating offline artifacts

The Quickstart combines four captures from a [synthetic incident](fixtures/bundle/README.md).

Supply one or more files per selected flag. Preserve dump and GC rotation order. Each folded file and histogram gets its own report. Folded inputs must share one recorded event and unit. Missing input or invalid options exit 2. The standard `--redact` (default), `--no-redact`, `--max-file-bytes`, `--max-lines` and `--max-bytes` options apply. The 12,288-byte default covers the entire bundle. If it cannot fit, a compact refusal withholds reports and dependent links together. Increase the budget for large incidents.

[Bundle 1.0.0](schemas/bundle-report-v1.json) embeds the original schemas in `reports[]`. Resolve each signal ID in the corresponding child evidence map. Leading metadata comments may supply `# jvm_instance_id=...`, `# host=...`, `# pid=...`, `# capture_session=...` and `# capture_timestamp=2026-01-01T10:00:00Z`, one per line. Use only recorded values. Bundle accepts these headers before profile data and counts them in hashes and line numbers. It also checks native dump clocks, GC wall times and GC PIDs. Uptime alone cannot establish capture time. Zone-less dumps use the shared offset for wall-clock comparison. Multiple offsets alongside a zone-less time block correlation.

- Conflicting identities, incomparable child series or a span over 30 minutes suppress links with `CROSS_ARTIFACT_INCOMPARABLE`.
- A missing JVM ID, host or time on any file limits links to `UNVERIFIED_CORRELATION`. Otherwise `CO_OBSERVED_ARTIFACTS` means the declarations agree. Neither establishes causality.
- `SHARED_PROFILE_CLASS` identifies a matching Java leaf class and histogram row. `ARTIFACT_SET` links representative observations only. A single input type has no cross-artifact signal. Check all child refusals. Bundle facts stay empty and `leak_confirmed` stays false.

## Explicit Non-Goals

- **No `.hprof` Dominator Tree / GC Roots engine**: Full heap dump retention analysis belongs to Eclipse MAT / Jifa.
- **No online JVM attach**: Does not attach to live JVMs or run `jcmd`/Arthas commands against production processes.
- **No Spring Bean static dependency parser**: Coding Agents already excel at reading local source code once implicated classes and frames are identified.

## Documentation Map

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Deterministic vs. LLM boundary, 3-tier output model, post-prune semantic validation, comparability gate, truncation rules, and security boundaries.
- [`docs/REVIEW_TRACKER.md`](docs/REVIEW_TRACKER.md) — Audit tracker mapping review items (`R-01`..`R-05`, `DOT-001`..`DOT-008`) and blind tests (`BT-01`..`BT-06`).
- [`docs/ROADMAP.md`](docs/ROADMAP.md) — Phased delivery plan (Phase 1 `jstack` -> Phase 2 JDK 17 Unified G1 -> Phase 3 Folded Flame Graph / `histo` / `bundle`).
- [`schemas/jstack-report-v1.1.json`](schemas/jstack-report-v1.1.json) — Active strict JSON Schema (Draft 2020-12, `schema_version: 1.1.0`) for Phase 1 `jstack` output (adds required `comparability.identity_provenance`).
- [`schemas/jstack-report-v1.json`](schemas/jstack-report-v1.json) — Frozen `1.0.0` JSON Schema kept immutable for backwards-compatibility verification.
- [`skill/SKILL.md`](skill/SKILL.md) — Agent workflows for jstack 1.1.0, gc 1.0.0, flame 1.0.0, histo 1.0.0 and bundle 1.0.0.
