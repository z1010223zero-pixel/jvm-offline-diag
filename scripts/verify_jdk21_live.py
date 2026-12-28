#!/usr/bin/env python3
"""Verify live HotSpot platform-thread jstack -l raw dumps and CLI outputs (BT-01..BT-04) for a target JDK major version."""

import argparse
import json
import sys
from pathlib import Path


def load_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def check_raw_header(dump_path: Path, expected_major: str, errors: list[str]) -> None:
    if not dump_path.exists():
        errors.append(f"Missing raw dump file: {dump_path}")
        return
    expected_prefix = f"({expected_major}."
    for line in dump_path.read_text(encoding="utf-8", errors="replace").splitlines()[:25]:
        if line.startswith("Full thread dump "):
            if expected_prefix not in line:
                errors.append(f"{dump_path}: expected JDK {expected_major} header containing {expected_prefix!r}, got {line!r}")
            return
    errors.append(f"{dump_path}: missing 'Full thread dump ' header in first 25 lines")


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify BT-01..BT-04 raw dumps and CLI outputs from live HotSpot jstack -l.")
    parser.add_argument("--fixtures-dir", required=True, help="Directory containing bt01..bt04 raw dump subdirectories")
    parser.add_argument("--out-dir", required=True, help="Directory containing bt01.json..bt04.json")
    parser.add_argument("--expected-major", default="21", help="Expected HotSpot JDK major version prefix in raw jvm_header")
    args = parser.parse_args()

    fixtures_dir = Path(args.fixtures_dir)
    out_dir = Path(args.out_dir)
    errors: list[str] = []

    raw_candidates = list(fixtures_dir.glob("bt01*/dump1.txt")) + \
                     list(fixtures_dir.glob("bt02*/dump*.txt")) + \
                     list(fixtures_dir.glob("bt03*/dump*.txt")) + \
                     list(fixtures_dir.glob("bt04*/jvm_*_dump1.txt"))
    if len(raw_candidates) < 9:
        errors.append(f"Expected >= 9 raw BT-01..BT-04 dump files under {fixtures_dir}, found {len(raw_candidates)}")
    for raw_file in sorted(raw_candidates):
        check_raw_header(raw_file, args.expected_major, errors)

    reports = {}
    for name in ("bt01", "bt02", "bt03", "bt04"):
        p = out_dir / f"{name}.json"
        if not p.exists():
            errors.append(f"Missing report file: {p}")
            continue
        rep = load_json(p)
        reports[name] = rep
        if rep.get("schema_version") != "1.1.0":
            errors.append(f"{name}: expected schema_version 1.1.0, got {rep.get('schema_version')!r}")

    if "bt01" in reports:
        r = reports["bt01"]
        if r["comparability"]["status"] != "SINGLE_DUMP":
            errors.append(f"bt01: expected SINGLE_DUMP, got {r['comparability']['status']}")
        if not any(f["code"] == "JVM_REPORTED_DEADLOCK" for f in r["confirmed_facts"]):
            errors.append("bt01: missing JVM_REPORTED_DEADLOCK in confirmed_facts")

    if "bt02" in reports:
        r = reports["bt02"]
        if r["comparability"]["status"] != "COMPARABLE":
            errors.append(f"bt02: expected COMPARABLE, got {r['comparability']['status']} ({r['comparability'].get('reason')})")
        if r["confirmed_facts"]:
            errors.append(f"bt02: unexpected confirmed_facts on healthy idle pool: {r['confirmed_facts']}")
        if r["refusals"]:
            errors.append(f"bt02: unexpected refusals on healthy idle pool: {r['refusals']}")

    if "bt03" in reports:
        r = reports["bt03"]
        if r["comparability"]["status"] != "COMPARABLE":
            errors.append(f"bt03: expected COMPARABLE, got {r['comparability']['status']} ({r['comparability'].get('reason')})")
        if not any(s["code"] == "UNCHANGED_STACK_ACROSS_SAMPLES" and not s["likely_idle_worker"] for s in r["signals"]):
            errors.append("bt03: missing non-idle UNCHANGED_STACK_ACROSS_SAMPLES signal")
        if not any(ref["code"] == "INSUFFICIENT_EVIDENCE" for ref in r["refusals"]):
            errors.append("bt03: missing INSUFFICIENT_EVIDENCE refusal")

    if "bt04" in reports:
        r = reports["bt04"]
        if r["comparability"]["status"] != "INCOMPARABLE":
            errors.append(f"bt04: expected INCOMPARABLE, got {r['comparability']['status']}")
        if r["comparability"]["identity_provenance"] != "UNVERIFIED":
            errors.append(f"bt04: expected UNVERIFIED provenance, got {r['comparability']['identity_provenance']}")
        if not any(ref["code"] == "INCOMPARABLE_DUMPS" for ref in r["refusals"]):
            errors.append("bt04: missing INCOMPARABLE_DUMPS refusal")
        if r["signals"]:
            errors.append(f"bt04: expected zero signals on INCOMPARABLE dumps, got {r['signals']}")

    if errors:
        for e in errors:
            print(f"[FAIL] {e}", file=sys.stderr)
        return 1

    print(f"[OK] Live HotSpot JDK {args.expected_major} platform-thread verification passed ({len(raw_candidates)} raw dumps, BT-01..BT-04, schema v1.1.0)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
