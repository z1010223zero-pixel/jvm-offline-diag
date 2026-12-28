# Pinned TDA 3.2 Baseline Comparison (`BT-01` .. `BT-04`)

This document records the reproducible side-by-side comparison between **pinned TDA 3.2** (`tda-3.2.jar --mcp`) and `jvm-offline-diag` on the exact same frozen HotSpot OpenJDK 17.0.21.1 fixtures (`fixtures/jstack/bt01_*` .. `bt04_*`).

## Pinned Baseline Provenance
- **Baseline Artifact**: `irockel/tda` release tag `3.2` (`tda-3.2.jar`, NOT `irockel/tda` `main` branch Agent Skill)
- **Pinned SHA-256**: `3363988aaa54f526fff88ccef30dc520d98e02bc2a58c2381d0e1a45d4f21e1a`
- **MCP Server Info**: `{"name": "tda-mcp-server", "version": "3.2.0"}`
- **Harness**: `scripts/compare_tda32.py`
- **Verified CI Run**: [GitHub Actions #52251413485](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52251413485) on `main@1abf7da943fbcc1069d4c083280a80098ebd42b2` (`completed success`, 24s)

## Side-by-Side Results

| Case | Input Fixture | Pinned TDA 3.2 (`--mcp`) Output | `jvm-offline-diag` CLI Output | Key Behavioral Difference |
| :--- | :--- | :--- | :--- | :--- |
| **BT-01** | `bt01_deadlock/dump1.txt` (real platform-thread deadlock) | `get_summary`: `deadlockCount: 1`; `check_deadlocks`: `Deadlocks (1 deadlock)` | `comparability: SINGLE_DUMP`; `confirmed_facts: [JVM_REPORTED_DEADLOCK]`; `signals: []`; `refusals: []` | Both detect the deadlock; `jvm-offline-diag` attaches stable `evidence_id` + `raw_line_range` under a validated JSON Schema. |
| **BT-02** | `bt02_idle_pool/dump{1..3}.txt` (healthy workers completing tasks `8 -> 20 -> 36` between captures) | `check_deadlocks`: 0; `find_long_running`: flags healthy worker `contract-parse-2` plus JVM daemon threads (`Monitor Deflation Thread`, `Notification Thread`, `C2 CompilerThread0`) as `Long running thread` | `comparability: COMPARABLE`; `confirmed_facts: []`; `signals: [UNCHANGED_STACK_ACROSS_SAMPLES (likely_idle_worker=true)]`; `refusals: []` | TDA 3.2 flags healthy idle pool workers and JVM daemons as long-running; `jvm-offline-diag` distinguishes `likely_idle_worker=true` and does not report a hang. |
| **BT-03** | `bt03_unchanged_no_progress/dump{1..3}.txt` (3 identical non-idle stacks without lock/progress evidence) | `check_deadlocks`: 0; `find_long_running`: flags `invoice-sync-1`, `invoice-sync-2` (alongside `C1 CompilerThread0`, `Common-Cleaner`) as `Long running thread` with no refusal | `comparability: COMPARABLE`; `confirmed_facts: []`; `signals: [UNCHANGED_STACK_ACROSS_SAMPLES (likely_idle_worker=false)]`; `refusals: [INSUFFICIENT_EVIDENCE]` | `jvm-offline-diag` explicitly emits `INSUFFICIENT_EVIDENCE` with `missing_evidence` instead of treating unchanged stacks as a confirmed hang. |
| **BT-04** | `bt04_incomparable/jvm_{a,b}_dump1.txt` (2 separate JVM processes) | `parse_log` accepts both as `Dump No. 0` / `Dump No. 1`; `find_long_running` returns `[]` with no cross-JVM warning/refusal | `comparability: INCOMPARABLE`; `confirmed_facts: []`; `signals: []`; `refusals: [INCOMPARABLE_DUMPS]` | TDA 3.2 silently returns empty `[]` (indistinguishable from "no long-running threads"); `jvm-offline-diag` explicitly refuses cross-dump correlation (`RESIDENT_THREAD_CONTINUITY` failed). |

## Reproducible Command
```bash
CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
curl -fsSL -o /tmp/tda-3.2.jar https://github.com/irockel/tda/releases/download/3.2/tda-3.2.jar
echo "3363988aaa54f526fff88ccef30dc520d98e02bc2a58c2381d0e1a45d4f21e1a  /tmp/tda-3.2.jar" | sha256sum -c -
python3 scripts/compare_tda32.py --tda-jar /tmp/tda-3.2.jar --classpath "$CP" --out-json /tmp/tda32-comparison.json
```

## Scope & Remaining Untested Items
- Comparison covers Phase 1 HotSpot JDK 17 platform-thread `jstack -l` fixtures only; TDA 3.2's virtual-thread / JSON dump features are outside Phase 1 scope.
- Real Coding Agent end-to-end invocation (using `skill/SKILL.md` with authorized model quota) remains untested and is tracked separately in `docs/REVIEW_TRACKER.md`.
