# Roadmap

## Phase 0: Repository Skeleton & Initial Contract (Completed)
- Established standalone repository, architecture specification, review tracker, `schemas/jstack-report-v1.json`, and minimal `skill/SKILL.md`.

## Phase 1: `jstack` Multi-Dump Vertical MVP (Implemented — Ready for Independent Review)
- **CLI Build & Runtime**: Java 17 (`maven.compiler.release=17`); input scope is HotSpot JDK 17/21 traditional platform-thread `jstack -l` dumps (virtual-thread lock detection explicitly out of scope for Phase 1).
- Implemented streaming `JstackParser`, `Redactor`, `ComparabilityChecker` (DOT-002), `LockAnalyzer`, `ThreadPoolAnalyzer`, `BudgetPruner` (DOT-003), and post-prune `SemanticValidator` (DOT-001 & DOT-003).
- Added real HotSpot JDK 17 `FixtureGenerator` and frozen fixtures for `BT-01` .. `BT-04` (including `BT-02` independent task-completion `ground_truth.json`).
- Added GitHub Actions CI workflow (`.github/workflows/ci.yml`) running `mvn test` and Python `Draft202012Validator` (`scripts/validate_schema.py`).
- **Completed in Phase 1**: Independent audit verification of `DOT-001`..`DOT-010` and Issues `#1`..`#5` (Audit 008–013 @ `7015dea`..`a3ecfe8`), pinned TDA 3.2 baseline comparison (`docs/TDA_3_2_BASELINE.md`), and live HotSpot JDK 21 platform-thread CI verification (`jdk21-platform-thread-verify` job covering `BT-01`..`BT-06`, stripped-footer `ReentrantLock` cycle, 2+3 dual deadlock, `ThreadMXBean` edge-reconstructed ground truth, and redacted CI verification bundle artifact upload).
- **In Independent Review before Phase 2**: Live blind Coding Agent end-to-end validation executed (`OpenCode 1.19.6` / `opencode/deepseek-v4.1-flash-free`, 7/7 cases passed; see [`docs/AGENT_E2E_PROTOCOL.md`](AGENT_E2E_PROTOCOL.md) & [`docs/evidence/agent-e2e-opencode-2026-12-29.json`](evidence/agent-e2e-opencode-2026-12-29.json), currently `READY_FOR_REVIEW`). Phase 2 Unified G1 GC remains gated until independent audit verifies the E2E evidence.

## Phase 2: HotSpot JDK 17 Unified G1 GC Analyzer
- Add `gc` subcommand supporting HotSpot JDK 17 `-Xlog:gc*` (G1).
- Separate comparable time series by `(collector, gc_event_type)`; compute `non_gc_pause_time_ratio`; emit `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION` without claiming confirmed leaks.
- Validate JDK 11 Unified G1 against real samples before claiming support; defer JDK 8 (Parallel/CMS/G1) to incremental follow-ups.

## Phase 3: Folded Flame Graph, `jmap -histo`, and `bundle`
- Add `flame` subcommand for folded/collapsed stack text with mandatory `event` and `unit` metadata (SVG/HTML deferred).
- Add lightweight `histo` subcommand (`jmap -histo` shallow summary with explicit MAT handoff recommendation when retention analysis is needed).
- Add `bundle` subcommand combining multi-source evidence under the unified contract.
