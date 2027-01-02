# Roadmap

## Phase 0: Repository Skeleton & Initial Contract (Completed)
- Established standalone repository, architecture specification, review tracker, `schemas/jstack-report-v1.json`, and minimal `skill/SKILL.md`.

## Phase 1: `jstack` Multi-Dump Vertical MVP (Implemented — Ready for Independent Review)
- **CLI Build & Runtime**: Java 17 (`maven.compiler.release=17`); input scope is HotSpot JDK 17/21 traditional platform-thread `jstack -l` dumps (virtual-thread lock detection explicitly out of scope for Phase 1).
- Implemented streaming `JstackParser`, `Redactor`, `ComparabilityChecker` (DOT-002), `LockAnalyzer`, `ThreadPoolAnalyzer`, `BudgetPruner` (DOT-003), and post-prune `SemanticValidator` (DOT-001 & DOT-003).
- Added real HotSpot JDK 17 `FixtureGenerator` and frozen fixtures for `BT-01` .. `BT-04` (including `BT-02` independent task-completion `ground_truth.json`).
- Added GitHub Actions CI workflow (`.github/workflows/ci.yml`) running `mvn test` and Python `Draft202012Validator` (`scripts/validate_schema.py`).
- **Completed in Phase 1**: Independent audit verification of **all** `DOT-001`..`DOT-030` findings and Issues `#1`..`#7` (Audit 008–044 through `3a28c95`, including the externally pinned `v2.0.0` receipt structural pre-check in `scripts/verify_agent_e2e_receipt.py` with 2 positive controls + 19 negative mutations), pinned TDA 3.2 baseline comparison (`docs/TDA_3_2_BASELINE.md`), and live HotSpot JDK 21 platform-thread CI verification (`jdk21-platform-thread-verify` job covering `BT-01`..`BT-06`, stripped-footer `ReentrantLock` cycle, 2+3 dual deadlock, `ThreadMXBean` edge-reconstructed ground truth, and redacted CI verification bundle artifact upload).
- **Remaining Gate before Phase 2**: Prior live blind Coding Agent E2E (`OpenCode 1.19.6` / `opencode/deepseek-v4.1-flash-free` on `ba5da49`, 7/7 pass; [`docs/AGENT_E2E_PROTOCOL.md`](AGENT_E2E_PROTOCOL.md) & [`docs/evidence/agent-e2e-opencode-2026-12-29.json`](evidence/agent-e2e-opencode-2026-12-29.json)) is marked `AUTHOR-RUN / PARTIAL` in Audit 018 (`90b7730`). Before unlocking Phase 2 Unified G1 GC, a refreshed live Coding Agent E2E run pinned to the current `main` artifact must capture provider discovery, actual tool calls, complete CLI `stdout`/`stderr` + exit codes, and per-claim evidence verification for independent audit.

## Phase 2: HotSpot JDK 17 Unified G1 GC Analyzer (Implemented — Awaiting Independent Phase 2 Acceptance)
- Add `gc` subcommand supporting HotSpot JDK 17 `-Xlog:gc*` (G1).
- Separate comparable time series by `(collector, gc_event_type)`; compute `non_gc_pause_time_ratio`; emit `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION` without claiming confirmed leaks.
- Validate JDK 11 Unified G1 against real samples before claiming support; defer JDK 8 (Parallel/CMS/G1) to incremental follow-ups.

## Phase 3: Folded Flame Graph, `jmap -histo`, and `bundle` (Implemented — Awaiting Independent Phase 3 Acceptance)
- Add `flame` subcommand for folded/collapsed stack text with mandatory `event` and `unit` metadata (SVG/HTML deferred).
- Add lightweight `histo` subcommand (`jmap -histo` shallow summary with explicit MAT handoff recommendation when retention analysis is needed).
- Add `bundle` subcommand combining multi-source evidence under the unified contract.
