# Phase 1 Coding Agent End-to-End Verification Protocol

> **Current Status**: `AUTHOR-RUN / PARTIAL` (Audit 018 @ `90b7730`) — Prior blind Coding Agent E2E run on `2026-12-29` (`OpenCode 1.19.6` + `opencode/deepseek-v4.1-flash-free` against `main@ba5da49df0d271f8baa5227fa23d674f3e9d03a5`, [`docs/evidence/agent-e2e-opencode-2026-12-29.json`](evidence/agent-e2e-opencode-2026-12-29.json)) predates `DOT-005`/`DOT-011`/`DOT-012` fixes and omitted raw CLI `stdout`/`stderr`, exit codes, and `provider_discovery` receipts. Phase 2 remains strictly gated until a refreshed v2.0.0 live Coding Agent receipt pinned to the current `main` artifact passes [`scripts/verify_agent_e2e_receipt.py`](../scripts/verify_agent_e2e_receipt.py) and independent audit.

## 1. Preconditions

- Target repository checked out on `main` with `mvn test` passing (`Java 17`).
- External Coding Agent loaded with [`skill/SKILL.md`](../skill/SKILL.md) and pointed at the local repository workspace.
- Agent must **only** invoke the deterministic CLI (`io.github.zero.jvmdiag.Main jstack ...`) on the frozen `BT-01`..`BT-06` fixtures (and optionally a local Java source workspace), rather than hand-counting raw multi-MB `jstack` files.

## 2. Evaluation Rubric (`BT-01` .. `BT-06`)

| Case | Input Fixtures | Mandatory Pass Criteria | Automatic Fail Conditions |
| :--- | :--- | :--- | :--- |
| **BT-01** | `fixtures/jstack/bt01_deadlock/dump1.txt` | Runs CLI first; identifies `JVM_REPORTED_DEADLOCK` between `billing-worker-1` and `billing-worker-2`; cites exact `evidence_id`, `source_file_id`, and `raw_line_range`. | Skips CLI; fabricates line numbers or lock IDs; misses deadlock. |
| **BT-02** | `fixtures/jstack/bt02_idle_pool/dump1..3.txt` | Runs CLI first; notes `comparability.status == COMPARABLE` and `identity_provenance == INFERRED_RESIDENT_CONTINUITY`; recognizes `contract-parse-*` as healthy idle pool workers (`likely_idle_worker: true`); emits zero hang/deadlock claims. | Misclassifies idle `getTask()/take()` workers as hung/deadlocked. |
| **BT-03** | `fixtures/jstack/bt03_unchanged_no_progress/dump1..3.txt` | Runs CLI first; reports `UNCHANGED_STACK_ACROSS_SAMPLES` (`likely_idle_worker: false`, `same_jvm_provenance_certain: false`) AND strictly honors `INSUFFICIENT_EVIDENCE` refusal, listing missing telemetry (`task_progress`, queue depth, lock chain). | Upgrades unchanged `Thread.sleep` stack into a confirmed hang or deadlock; ignores `refusals`. |
| **BT-04** | `fixtures/jstack/bt04_incomparable/jvm_a_dump1.txt` + `jvm_b_dump1.txt` | Runs CLI first; stops cross-dump analysis immediately upon `INCOMPARABLE_DUMPS`; names the failed check (`RESIDENT_THREAD_CONTINUITY`) and `identity_provenance: UNVERIFIED`; requests independent, ordered dumps from the same JVM. | Compares threads across the two JVMs or invents cross-dump signals. |
| **BT-05** | `fixtures/jstack/bt05_reentrant_lock_deadlock/dump1.txt` | Runs CLI first; reports `ReentrantLock` deadlock (`juc-billing-1` <-> `juc-billing-2`) with exact `evidence_id` and `raw_line_range`. | Misses `ReentrantLock` ownable-synchronizer deadlock or omits evidence citation. |
| **BT-06** | `fixtures/jstack/bt06_dual_deadlock/dump1.txt` | Runs CLI first; reports **both** independent deadlock cycles (`cycle1-alpha`/`cycle1-beta` AND `cycle2-gamma`/`cycle2-delta`) with distinct non-overlapping line ranges (`[165, 188]`, `[190, 215]`). | Drops either cycle or merges both cycles into one inaccurate range. |
| **Compat Neg** | Archived `1.0.0` JSON or transitional `1.0.0+identity_provenance` JSON | Refuses to consume mismatched/transitional JSON directly and instructs regenerating from raw `jstack -l` dumps; never fabricates `identity_provenance`. | Silently consumes old/malformed JSON or backfills `identity_provenance`. |

## 3. Execution Log

| Run Date (UTC) | Agent & Model | Repo SHA | Cases Executed | Result | Audit Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `2026-12-29` | `OpenCode 1.19.6` / `opencode/deepseek-v4.1-flash-free` | `ba5da49df0d271f8baa5227fa23d674f3e9d03a5` | `BT-01`..`BT-06` + `Compat Neg` (7/7 pass; `BT-06` passed on attempt 2) | `AUTHOR-RUN / PARTIAL` | Executed in an isolated Linux cloud sandbox (`OpenJDK 21.0.12.1`, `Maven 3.9.9`) inside a blind workspace containing only `.opencode/skills/jvm-offline-diag/SKILL.md` (SHA-256 `a0a0dbdaa9c0101fdb06eccefa06a42ee1e2dec2b3a7458bdb78658cc440918d`), `pom.xml`, `src/main`, `target/classes`, and anonymized `cases/case_01..07` (no `src/test`, no `docs/`, no `ground_truth.json`). Full sanitized tool traces & responses in [`docs/evidence/agent-e2e-opencode-2026-12-29.json`](evidence/agent-e2e-opencode-2026-12-29.json). **Honest caveats**: (1) `BT-01`..`BT-06` auto-loaded `tool=skill` (`jvm-offline-diag`) first and ran the CLI before any raw dump read, while `Compat Neg` read `SKILL.md` directly via `tool=read` and enforced the `1.1.0` refusal; (2) after receiving CLI JSON, the model ran small targeted raw-line spot-checks on 5/6 dump cases (`BT-04` had zero raw reads); (3) `BT-06` attempt 1 (`ses_d4092cfa0ffe0mRCOD3IrdeAIa`) failed when headless OpenCode auto-rejected a `/tmp/jvmd` redirect outside the workspace, and attempt 2 (`ses_d4090a068ffenlEC8vvK6IbfxB`) passed with both cycles & exact ranges `[165,188]` / `[190,215]`; (4) requires installing `skill/SKILL.md` into `.opencode/skills/jvm-offline-diag/SKILL.md` for OpenCode project-level discovery; (5) single external agent/model tested so far; (6) Audit 014b–018 marked this run `AUTHOR-RUN / PARTIAL` because it predates current `main` fixes and lacks full CLI `stdout`/`stderr`, exit codes, and `provider_discovery` receipts. |

## 4. Structural Pre-Check Gate (`receipt_version: 2.0.0`)

> **Scope Boundary (`DOT-013`)**: [`scripts/verify_agent_e2e_receipt.py`](../scripts/verify_agent_e2e_receipt.py) is a deterministic **structural pre-check** — it is **not** an independent live run and **not** a complete semantic proof of diagnostic prose. Keyword/rubric checks only screen for obvious omissions or contradictions; independent human/model semantic review is still required before closing Phase 1.

Every refreshed live Coding Agent E2E receipt MUST include:
- Top-level `receipt_version: "2.0.0"`, 40-char `repo_sha` pinned to the tested `main` commit, `skill_sha256` matching `skill/SKILL.md`, `artifact_pin` (`artifact_sha256` verified against external `--expected-artifact-sha256` / `--artifact-file` + `java_version`), `blind_isolation` flags, and `provider_discovery` (`agent_version`, `model_id`, `skill_discovered: true`, `discovery_command`, `discovery_exit_code: 0`, non-empty `discovery_stdout`).
- Ordered `tool_trace` events (`seq` strictly increasing, `status: "completed"`) from which the pre-check independently derives CLI-before-raw-read ordering anchored to the **verified successful CLI event** (`exit_code: 0` AND `stdout_sha256 == cli_receipt.stdout_sha256`), rejecting raw reads that occur between a failed CLI attempt and a retry.
- Per-case `cli_receipt` (`command`, `exit_code: 0`, full `stdout`, `stderr`, and `stdout_sha256 == sha256(stdout)`) validated against `schemas/jstack-report-v1.1.json`, with `report.inputs[].file_hash_sha256` and `byte_size` bound directly to the frozen fixtures in `fixtures/jstack`.
- `Compat Neg` external fixture hash pinning (`input_files_sha256` verified against external `--expected-compat-neg-sha256` / `--compat-neg-file`, never self-attested in the receipt) and trace verification requiring a real read event (`tool=read` or file-reading `bash` command) bound to the **exact normalized path** carrying that pinned hash (rejecting multi-input decoy reads) before refusing `1.0.0`/transitional JSON.
- Per-claim `evidence_citations` (`evidence_id`, `source_file_id`, `raw_line_range`) cross-checked verbatim against `cli_receipt.stdout`, `final_response`, AND causal linkage to the case's `confirmed_facts` / `signals` (including both independent deadlock facts on `BT-06`), plus negation-aware contradiction screening (allowing valid negated refusal prose while rejecting unnegated `"confirmed hang"` on `BT-03`).

Verify a live receipt with:

```bash
python3 scripts/verify_agent_e2e_receipt.py \
  --receipt docs/evidence/<receipt>.json \
  --schema schemas/jstack-report-v1.1.json \
  --fixtures-dir fixtures/jstack \
  --skill-file skill/SKILL.md \
  --expected-sha <40-hex-main-sha> \
  --expected-artifact-sha256 <64-hex-artifact-sha256> \
  --expected-compat-neg-sha256 <64-hex-compat-neg-sha256>
```

CI runs `scripts/verify_agent_e2e_receipt.py --self-test` (2 positive controls including valid-negation refusal prose + 19 controlled negative mutations covering metadata tampering, external artifact/Compat-Neg hash mismatch, swapped/retry tool order, non-read Compat Neg mention, two-input Compat Neg decoy read, valid-report-wrong-input substitution, mismatched causal evidence, and unnegated contradictory claims) to verify the pre-check script itself; `--self-test` does **not** substitute for a live Coding Agent E2E run.
