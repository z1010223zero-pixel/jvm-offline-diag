#!/usr/bin/env python3
"""Validate CLI JSON outputs against schemas/jstack-report-v1.1.json using Draft202012Validator."""
import json
import pathlib
import sys
from jsonschema import Draft202012Validator


def main() -> int:
    if len(sys.argv) < 3:
        print("Usage: validate_schema.py <schema.json> <report1.json> [report2.json ...]", file=sys.stderr)
        return 2

    schema_path = pathlib.Path(sys.argv[1])
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(schema)
    validator = Draft202012Validator(schema)

    failed = 0
    for arg in sys.argv[2:]:
        report_path = pathlib.Path(arg)
        data = json.loads(report_path.read_text(encoding="utf-8"))
        errors = sorted(validator.iter_errors(data), key=lambda e: list(e.path))
        if errors:
            failed += 1
            print(f"FAIL {report_path}:")
            for err in errors:
                print(f"  - {list(err.path)}: {err.message}")
        else:
            print(f"OK   {report_path} ({report_path.stat().st_size} bytes)")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
