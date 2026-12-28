#!/usr/bin/env python3
"""Cross-version Draft 2020-12 compatibility verification for jstack-report v1.0.0 vs v1.1.0 (DOT-008)."""

import argparse
import json
import sys
from pathlib import Path
from jsonschema import Draft202012Validator


FROZEN_V10_FIXTURE = {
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
            "line_count": 100,
            "byte_size": 4096,
        }
    ],
    "comparability": {
        "status": "SINGLE_DUMP",
        "checks": [],
        "reason": None,
    },
    "confirmed_facts": [],
    "signals": [],
    "refusals": [],
    "summary": {
        "total_threads_per_dump": {"d1": 10},
        "thread_states_latest": {"RUNNABLE": 10},
        "thread_pools": [],
        "lock_contention_top": [],
    },
    "evidence": {},
    "parse_warnings": [],
}


def validate(validator: Draft202012Validator, payload: dict) -> list[str]:
    return [f"{list(e.path)}: {e.message}" for e in validator.iter_errors(payload)]


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify v1.0.0 frozen vs v1.1.0 schema compatibility matrix.")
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

    failures = []

    err_10_on_10 = validate(v10_val, FROZEN_V10_FIXTURE)
    if err_10_on_10:
        failures.append(f"Expected v1.0.0 fixture to PASS v1.0 schema, got: {err_10_on_10}")

    err_10_on_11 = validate(v11_val, FROZEN_V10_FIXTURE)
    if not err_10_on_11:
        failures.append("Expected v1.0.0 fixture to FAIL v1.1 schema, but it passed")

    err_11_on_11 = validate(v11_val, v11_sample)
    if err_11_on_11:
        failures.append(f"Expected live v1.1.0 output to PASS v1.1 schema, got: {err_11_on_11}")

    err_11_on_10 = validate(v10_val, v11_sample)
    if not err_11_on_10:
        failures.append("Expected live v1.1.0 output to FAIL frozen v1.0 schema, but it passed")

    if failures:
        for f in failures:
            print(f"[FAIL] {f}", file=sys.stderr)
        return 1

    print("[OK] v1.0.0 fixture -> PASS v1.0 schema, FAIL v1.1 schema")
    print(f"[OK] v1.1.0 live sample ({args.v11_sample}) -> PASS v1.1 schema, FAIL v1.0 schema")
    return 0


if __name__ == "__main__":
    sys.exit(main())
