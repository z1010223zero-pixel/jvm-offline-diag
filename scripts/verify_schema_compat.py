#!/usr/bin/env python3
"""Cross-version Draft 2020-12 compatibility and consumer-dispatch verification for jstack-report v1.0.0 vs v1.1.0 (DOT-008)."""

import argparse
import copy
import json
import sys
from pathlib import Path
from jsonschema import Draft202012Validator


# Realistic multi-dump frozen 1.0.0 fixture matching the pre-v1.1 wire contract (without comparability.identity_provenance).
FROZEN_V10_MULTI_DUMP_FIXTURE = {
    "schema_version": "1.0.0",
    "tool_version": "0.1.0-SNAPSHOT",
    "source_type": "jstack",
    "redacted": True,
    "budget_exceeded": False,
    "truncation_summary": None,
    "inputs": [
        {
            "source_file_id": "d1",
            "file_hash_sha256": "a" * 64,
            "dump_timestamp": "2026-12-28 05:33:35",
            "jvm_header": "Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):",
            "line_count": 120,
            "byte_size": 4096,
        },
        {
            "source_file_id": "d2",
            "file_hash_sha256": "b" * 64,
            "dump_timestamp": "2026-12-28 05:33:45",
            "jvm_header": "Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):",
            "line_count": 120,
            "byte_size": 4112,
        },
    ],
    "comparability": {
        "status": "COMPARABLE",
        "checks": [
            {"check": "UNIQUE_INDEPENDENT_SAMPLES", "passed": True, "detail": "Distinct SHA-256 digests"},
            {"check": "JVM_HEADER_MATCH", "passed": True, "detail": "Identical JVM banner"},
            {"check": "TIMESTAMP_MONOTONIC", "passed": True, "detail": "Strictly increasing"},
            {"check": "TIME_WINDOW_WITHIN_LIMIT", "passed": True, "detail": "Span 10s (limit 1800s)"},
            {"check": "RESIDENT_THREAD_CONTINUITY", "passed": True, "detail": "Resident threads match"},
        ],
        "reason": None,
    },
    "confirmed_facts": [],
    "signals": [
        {
            "code": "UNCHANGED_STACK_ACROSS_SAMPLES",
            "summary": "Worker stack unchanged across 2 dumps",
            "likely_idle_worker": False,
            "details": {"thread_count": 1},
            "evidence_ids": ["ev-d1-t1", "ev-d2-t1"],
        }
    ],
    "refusals": [
        {
            "code": "INSUFFICIENT_EVIDENCE",
            "reason": "Unchanged stack alone does not prove hang",
            "missing_evidence": ["task_progress_counter"],
            "evidence_ids": ["ev-d1-t1", "ev-d2-t1"],
        }
    ],
    "summary": {
        "total_threads_per_dump": {"d1": 10, "d2": 10},
        "thread_states_latest": {"TIMED_WAITING": 1, "RUNNABLE": 9},
        "thread_pools": [],
        "lock_contention_top": [],
    },
    "evidence": {
        "ev-d1-t1": {
            "evidence_id": "ev-d1-t1",
            "source_file_id": "d1",
            "dump_timestamp": "2026-12-28 05:33:35",
            "raw_line_range": [10, 20],
            "thread_name": "worker-1",
            "nid": "0x20",
            "excerpt": "java.lang.Thread.sleep(Native Method)",
        },
        "ev-d2-t1": {
            "evidence_id": "ev-d2-t1",
            "source_file_id": "d2",
            "dump_timestamp": "2026-12-28 05:33:45",
            "raw_line_range": [10, 20],
            "thread_name": "worker-1",
            "nid": "0x20",
            "excerpt": "java.lang.Thread.sleep(Native Method)",
        },
    },
    "parse_warnings": [],
}


def validate(validator: Draft202012Validator, payload: dict) -> list[str]:
    return [f"{list(e.path)}: {e.message}" for e in validator.iter_errors(payload)]


def strict_consumer_dispatch(payload: dict, expected_version: str, validator: Draft202012Validator) -> tuple[bool, str]:
    """Simulate a strict version-pinned consumer that refuses mismatched/transitional schemas without backfilling."""
    ver = payload.get("schema_version")
    if ver != expected_version:
        return False, f"unsupported schema_version={ver!r} (expected {expected_version!r}; regenerate from raw dumps)"
    errs = validate(validator, payload)
    if errs:
        return False, f"schema validation failed: {errs[0]}"
    return True, "accepted"


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify v1.0.0 frozen vs v1.1.0 schema compatibility & consumer dispatch.")
    parser.add_argument("--v10-schema", default="schemas/jstack-report-v1.json")
    parser.add_argument("--v11-schema", default="schemas/jstack-report-v1.1.json")
    parser.add_argument("--v11-sample", required=True, help="Path to a live v1.1.0 CLI JSON output")
    args = parser.parse_args()

    v10_schema = json.loads(Path(args.v10_schema).read_text(encoding="utf-8"))
    v11_schema = json.loads(Path(args.v11_schema).read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(v10_schema)
    Draft202012Validator.check_schema(v11_schema)

    v10_val = Draft202012Validator(v10_schema)
    v11_val = Draft202012Validator(v11_schema)
    v11_sample = json.loads(Path(args.v11_sample).read_text(encoding="utf-8"))

    # Transitional malformed snapshot (declares 1.0.0 but injects v1.1 identity_provenance): must be rejected by BOTH.
    transitional_snapshot = copy.deepcopy(FROZEN_V10_MULTI_DUMP_FIXTURE)
    transitional_snapshot["comparability"]["identity_provenance"] = "INFERRED_RESIDENT_CONTINUITY"

    failures = []

    # 1. Frozen 1.0.0 fixture: PASS v1.0, FAIL v1.1
    if validate(v10_val, FROZEN_V10_MULTI_DUMP_FIXTURE):
        failures.append("Frozen v1.0.0 multi-dump fixture failed v1.0 schema")
    if not validate(v11_val, FROZEN_V10_MULTI_DUMP_FIXTURE):
        failures.append("Frozen v1.0.0 multi-dump fixture unexpectedly passed v1.1 schema")

    # 2. Live 1.1.0 CLI output: PASS v1.1, FAIL v1.0
    if validate(v11_val, v11_sample):
        failures.append("Live v1.1.0 CLI output failed v1.1 schema")
    if not validate(v10_val, v11_sample):
        failures.append("Live v1.1.0 CLI output unexpectedly passed frozen v1.0 schema")

    # 3. Transitional malformed snapshot: FAIL BOTH v1.0 and v1.1
    if not validate(v10_val, transitional_snapshot):
        failures.append("Transitional 1.0.0+identity_provenance snapshot unexpectedly passed v1.0 schema")
    if not validate(v11_val, transitional_snapshot):
        failures.append("Transitional 1.0.0+identity_provenance snapshot unexpectedly passed v1.1 schema")

    # 4. Strict consumer dispatch checks (no silent provenance backfilling)
    ok_v10_on_v10, _ = strict_consumer_dispatch(FROZEN_V10_MULTI_DUMP_FIXTURE, "1.0.0", v10_val)
    ok_v11_on_v10, _ = strict_consumer_dispatch(v11_sample, "1.0.0", v10_val)
    ok_v10_on_v11, _ = strict_consumer_dispatch(FROZEN_V10_MULTI_DUMP_FIXTURE, "1.1.0", v11_val)
    ok_v11_on_v11, _ = strict_consumer_dispatch(v11_sample, "1.1.0", v11_val)
    ok_trans_on_v10, _ = strict_consumer_dispatch(transitional_snapshot, "1.0.0", v10_val)
    ok_trans_on_v11, _ = strict_consumer_dispatch(transitional_snapshot, "1.1.0", v11_val)

    if not (ok_v10_on_v10 and not ok_v11_on_v10 and not ok_v10_on_v11 and ok_v11_on_v11
            and not ok_trans_on_v10 and not ok_trans_on_v11):
        failures.append("Strict consumer dispatch matrix failed")

    if failures:
        for f in failures:
            print(f"[FAIL] {f}", file=sys.stderr)
        return 1

    print("[OK] v1.0.0 multi-dump fixture -> PASS v1.0 schema & v1.0 consumer; REJECTED by v1.1 schema & v1.1 consumer")
    print(f"[OK] v1.1.0 live sample ({args.v11_sample}) -> PASS v1.1 schema & v1.1 consumer; REJECTED by v1.0 schema & v1.0 consumer")
    print("[OK] Transitional 1.0.0+identity_provenance snapshot -> REJECTED by both v1.0 and v1.1 schemas & consumers")
    return 0


if __name__ == "__main__":
    sys.exit(main())
