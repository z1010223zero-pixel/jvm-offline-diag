# Roadmap

## Phase 0: Repository Skeleton & Frozen Contract (Current)
- Establish standalone repository, architecture specification, GPT review tracker, `schemas/jstack-report-v1.json`, and minimal `skill/SKILL.md`.
- Gate: Schema and docs reviewed before writing parser implementation.

## Phase 1: `jstack` Multi-Dump Vertical MVP
- Java 17 CLI (`jstack` subcommand) with streaming parser, redactor, stable `evidence_id` + `raw_line_range` registry, lock-cycle detector, thread-pool grouper with idle-worker classifier, cross-dump comparability gate, and item-level budget pruner.
- Real Java 17 fixture generator producing redacted `jstack -l` samples for all 4 mandatory positive/negative blind tests (`BT-01` ~ `BT-04`).
- Cross-check outputs against a pinned version of TDA for reproducibility.
- End-to-end validation with a real Coding Agent invoking `skill/SKILL.md`.

## Phase 2: HotSpot JDK 17 Unified G1 GC Analyzer
- Add `gc` subcommand supporting HotSpot JDK 17 `-Xlog:gc*` (G1).
- Separate comparable time series by `(collector, gc_event_type)`; compute `non_gc_pause_time_ratio`; emit `SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION` without claiming confirmed leaks.
- Validate JDK 11 Unified G1 against real samples before claiming support; defer JDK 8 (Parallel/CMS/G1) to incremental follow-ups.

## Phase 3: Folded Flame Graph, `jmap -histo`, and `bundle`
- Add `flame` subcommand for folded/collapsed stack text with mandatory `event` and `unit` metadata (SVG/HTML deferred).
- Add lightweight `histo` subcommand (`jmap -histo` shallow summary with explicit MAT handoff recommendation when retention analysis is needed).
- Add `bundle` subcommand combining multi-source evidence under the unified contract.
