# jvm-offline-diag

Local, offline, deterministic JVM diagnostic parser CLI + Agent Skill.

Built for restricted/intranet environments where online JVM attach (`jcmd`/Arthas) is prohibited or risky and heavy heap dump tooling (Eclipse MAT) is unnecessary for first-pass triage. The CLI parses offline diagnostic artifacts into a compact, strongly typed JSON evidence contract that Coding Agents (Claude Code, OpenCode, Cursor, GitHub Copilot, etc.) consume alongside local source code.

## Core Positioning

`jvm-offline-diag` does **not** claim to be the first Agent-oriented JVM diagnostic tool (existing tools such as TDA and Arthas's Agent-friendly outputs already explore parts of this space). Its focus is narrower and stricter:

1. **Zero daemon / zero online attach**: Pure local CLI + standard `SKILL.md`, no persistent MCP server or background service.
2. **Unified, traceable evidence contract**: Every fact or signal points to a stable `evidence_id` with source file ID, timestamp, and raw line range (`[start, end]`) that remains auditable after redaction.
3. **Strict separation of facts, signals, and refusals**: Deterministic rules separate verified facts (`confirmed_facts`) from non-conclusive signals (`signals`) and explicitly refuse to diagnose when evidence is missing or dumps are incomparable (`refusals`).

## Explicit Non-Goals

- **No `.hprof` Dominator Tree / GC Roots engine**: Full heap dump retention analysis belongs to Eclipse MAT / Jifa. When evidence indicates heap retention analysis is required, this tool explicitly recommends MAT rather than guessing from shallow counts.
- **No online JVM attach**: Does not attach to live JVMs or run `jcmd`/Arthas commands against production processes.
- **No Spring Bean static dependency parser**: Coding Agents already excel at reading local source code once implicated classes and frames are identified.

## Tech Stack & Status

- **Language / Runtime**: Java 17 (build & runtime). Future GC parsers will support older JVM log formats (e.g., JDK 8) as input artifacts without compromising the CLI runtime.
- **Current Stage**: **Phase 0 (Design & Contract Frozen for Review)** — Repository skeleton, architecture specification, GPT review tracker, Phase 1 `jstack` JSON Schema, and minimal `SKILL.md`. Implementation begins with the Phase 1 vertical MVP (`jstack` multi-dump comparison + 4 positive/negative blind tests).

## Documentation Map

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Deterministic vs. LLM boundary, 3-tier output model, stable evidence contract, truncation rules, comparability gate, and security boundaries.
- [`docs/REVIEW_TRACKER.md`](docs/REVIEW_TRACKER.md) — Audit tracker mapping every review finding to contract changes and mandatory blind tests.
- [`docs/ROADMAP.md`](docs/ROADMAP.md) — Phased delivery plan (Phase 1 `jstack` -> Phase 2 JDK 17 Unified G1 -> Phase 3 Folded Flame Graph / `histo` / `bundle`).
- [`schemas/jstack-report-v1.json`](schemas/jstack-report-v1.json) — Strict JSON Schema (Draft 2020-12) for Phase 1 `jstack` output.
- [`skill/SKILL.md`](skill/SKILL.md) — Minimal Agent Skill instructions for Phase 1.
