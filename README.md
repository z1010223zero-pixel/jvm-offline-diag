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

## Quick Start & Reproducible Verification

```bash
# Run unit and offline blind tests for both commands
mvn -B test

# Run CLI on a real deadlock fixture
CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
java -cp "$CP" io.github.zero.jvmdiag.Main jstack fixtures/jstack/bt01_deadlock/dump1.txt > target/jstack.json
java -cp "$CP" io.github.zero.jvmdiag.Main gc fixtures/gc/gc_bt02_growth_g1/gc.log > target/gc.json

# Validate CLI JSON outputs against JSON Schema (Draft 2020-12)
python3 scripts/validate_schema.py schemas/jstack-report-v1.1.json target/jstack.json
python3 scripts/validate_schema.py schemas/gc-report-v1.json target/gc.json
python3 scripts/verify_schema_compat.py --v10-schema schemas/jstack-report-v1.json --v11-schema schemas/jstack-report-v1.1.json --v11-sample target/jstack.json
```

## Reading a GC report

Use `gc <log> [more-logs...]` in chronological order from one JVM. Redaction defaults to on. Inspect `refusals` even on exit 0. Legacy formats, mixed or unsupported collectors, incomplete cycles and incomparable rotations limit analysis. Check `comparability` before comparing files.

Dispatch by `source_type` and `schema_version` together. [GC 1.0.0](schemas/gc-report-v1.json) separates Young, Mixed and Full pauses. Concurrent cycle duration is excluded from stop-the-world time. `non_gc_pause_time_ratio` measures time outside recorded pauses, with no implication for business throughput. The growth example deliberately retains arrays. Five Full GCs are facts, while rising post-GC occupancy is a signal requiring independent heap and workload evidence. GC logs alone cannot confirm a memory leak.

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
- [`skill/SKILL.md`](skill/SKILL.md) — Agent workflows for jstack 1.1.0 and gc 1.0.0.
