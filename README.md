# jvm-offline-diag

Local, offline, deterministic JVM diagnostic parser CLI + Agent Skill.

Built for restricted/intranet environments where online JVM attach (`jcmd`/Arthas) is prohibited or risky and heavy heap dump tooling (Eclipse MAT) is unnecessary for first-pass triage. The CLI parses offline diagnostic artifacts into a compact, strongly typed JSON evidence contract that Coding Agents (Claude Code, OpenCode, Cursor, GitHub Copilot, etc.) consume alongside local source code.

## Core Positioning

`jvm-offline-diag` does **not** claim to be the first Agent-oriented JVM diagnostic tool (existing tools such as TDA and Arthas's Agent-friendly outputs already explore parts of this space). Its focus is narrower and stricter:

1. **Zero daemon / zero online attach**: Pure local CLI + standard `SKILL.md`, no persistent MCP server or background service.
2. **Unified, traceable evidence contract**: Every fact or signal points to a stable `evidence_id` with source file ID, timestamp, and raw line range (`[start, end]`) that remains auditable after redaction, enforced by a post-prune `SemanticValidator`.
3. **Strict separation of facts, signals, and refusals**: Deterministic rules separate verified facts (`confirmed_facts`) from non-conclusive signals (`signals`) and explicitly refuse to diagnose when evidence is missing or dumps are incomparable (`refusals`).

## Build, Runtime & Input Matrix

- **CLI Build & Runtime**: Java 17 (`maven.compiler.release=17`, Maven 3.8+).
- **Phase 1 Supported Inputs**: HotSpot JDK 17 / JDK 21 **traditional platform-thread** `jstack -l` dumps.
- **Explicit Phase 1 Limitation**: Does **not** support Java 21 virtual thread lock/pinning detection.
- **Phase 2 review target**: HotSpot JDK 17 Unified G1 logs (`-Xlog:gc*`). The [fixture pack](fixtures/gc/README.md) includes two HotSpot 21.0.2 captures and synthetic cases. JDK 17 GC capture verification remains open. These examples do not extend GC support to JDK 21.
- **Phase 3 inputs** include folded stacks with explicit metadata and offline HotSpot class histograms. Both fixture sets are synthetic.

## Quick Start & Reproducible Verification

```bash
# Run unit and offline blind tests for all five commands
mvn -B test

# Run CLI on a real deadlock fixture
CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
java -cp "$CP" io.github.zero.jvmdiag.Main jstack fixtures/jstack/bt01_deadlock/dump1.txt > target/jstack.json
java -cp "$CP" io.github.zero.jvmdiag.Main gc fixtures/gc/gc_bt02_growth_g1/gc.log > target/gc.json
java -cp "$CP" io.github.zero.jvmdiag.Main flame fixtures/flame/recursive.folded --event cpu --unit samples > target/flame.json
java -cp "$CP" io.github.zero.jvmdiag.Main histo fixtures/histo/arrays.txt > target/histo.json

# Validate CLI JSON outputs against JSON Schema (Draft 2020-12)
python3 scripts/validate_schema.py schemas/jstack-report-v1.1.json target/jstack.json
python3 scripts/validate_schema.py schemas/gc-report-v1.json target/gc.json
python3 scripts/validate_schema.py schemas/flame-report-v1.json target/flame.json
python3 scripts/validate_schema.py schemas/histo-report-v1.json target/histo.json
python3 scripts/verify_schema_compat.py --v10-schema schemas/jstack-report-v1.json --v11-schema schemas/jstack-report-v1.1.json --v11-sample target/jstack.json
```

## Reading a GC report

Use `gc <log> [more-logs...]` in chronological order from one JVM. Redaction defaults to on. Inspect `refusals` even on exit 0. Legacy formats, mixed or unsupported collectors, incomplete cycles and incomparable rotations limit analysis. Check `comparability` before comparing files.

Dispatch by `source_type` and `schema_version` together. [GC 1.0.0](schemas/gc-report-v1.json) separates Young, Mixed and Full pauses. Concurrent cycle duration is excluded from stop-the-world time. `non_gc_pause_time_ratio` measures time outside recorded pauses, with no implication for business throughput. The growth example deliberately retains arrays. Five Full GCs are facts, while rising post-GC occupancy is a signal requiring independent heap and workload evidence. GC logs alone cannot confirm a memory leak.

## Reading a folded stack or class histogram

Both commands read one UTF-8 text file. Blank lines are ignored but count toward line numbers. Use `--top N` (default 10) to set each ranking's length. Default redaction applies to exported names. Use `--no-redact` only for trusted local inspection.

- [flame 1.0.0](schemas/flame-report-v1.json) takes root-to-leaf lines such as `app.Main;app.Work 7`. Supply `--event cpu|wall|alloc|lock` and `--unit` exactly once each. Units such as `samples`, `ns` and `bytes` start with a letter and can contain letters, digits, underscores, periods, slashes and hyphens (32 characters maximum). The CLI sums positive integer weights in that unit without conversion. Each stack contributes once per distinct frame to `top_inclusive` and once to its leaf in `top_self`. Ties use the original frame name. Each evidence range spans the first through last contributing line and may include unrelated stacks. No SVG or HTML processing.
- [histo 1.0.0](schemas/histo-report-v1.json) takes a complete HotSpot `jmap -histo` or `jmap -histo:live` table with a header, consecutive ranks starting at 1 and a final `Total`. It preserves raw array descriptors and omits module suffixes. Totals sum all rows before ranking limits. A disagreement in either column yields `TOTAL_MISMATCH` and `totals_reconciled: false`. Verify the capture before using those sums. Every report includes `RETENTION_UNSUPPORTED` and `confirmed_leak: false`. Shallow bytes cannot establish GC roots, dominators or a leak. Use Eclipse MAT or Jifa for .hprof retention analysis.

Exit 0 includes JSON refusals. Malformed, empty or overflowing input yields `INVALID_INPUT` with no partial ranking. Exceeding `--max-file-bytes` (50 MiB) or `--max-lines` (500,000) yields `INPUT_LIMIT_EXCEEDED`. The UTF-8 budget (`--max-bytes`, default 12,288) removes whole trailing entries and unused evidence. If no ranked prefix fits, `BUDGET_EXCEEDED` withholds the analysis. Exit 2 writes only to stderr for usage errors, including missing or invalid metadata and budgets too small for the refusal itself. File I/O errors exit 1.

## Correlating offline artifacts

Run this [synthetic incident](fixtures/bundle/README.md) with the Quick Start classpath.

```bash
java -cp "$CP" io.github.zero.jvmdiag.Main bundle --jstack fixtures/bundle/threads.txt \
  --gc fixtures/bundle/incident.log --flame fixtures/bundle/profile.folded \
  --flame-event cpu --flame-unit samples --histo fixtures/bundle/classes.txt > target/bundle.json
python3 scripts/validate_schema.py schemas/bundle-report-v1.json target/bundle.json
```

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
- [`skill/SKILL.md`](skill/SKILL.md) — Agent workflows for jstack 1.1.0, gc 1.0.0, flame 1.0.0 and histo 1.0.0.
