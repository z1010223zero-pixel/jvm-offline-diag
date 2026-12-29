#!/usr/bin/env python3
"""Mechanical verifier for Phase 1 Live Coding Agent E2E receipts (docs/AGENT_E2E_PROTOCOL.md).

Validates:
  1. Receipt schema v2.0.0 metadata (40-hex repo_sha, pinned skill_sha256, blind_isolation,
     provider_discovery receipt with exit_code == 0 and non-empty stdout).
  2. Frozen fixture SHA-256 bindings for BT-01..BT-06 and Compat Neg.
  3. Complete CLI stdout/stderr/exit_code == 0, stdout_sha256 integrity, and Draft 2020-12
     JSON Schema v1.1.0 validation of every CLI report.
  4. Per-claim evidence_id / source_file_id / raw_line_range verification against the
     actual CLI stdout JSON, plus case-specific rubric & refusal compliance.

Run `--self-test` in CI to verify the gate and its 9 controlled negative mutations without
fabricating or claiming a live Coding Agent E2E run.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator

REQUIRED_CASES = ("BT-01", "BT-02", "BT-03", "BT-04", "BT-05", "BT-06", "Compat Neg")

CASE_FIXTURE_FILES: dict[str, list[str]] = {
    "BT-01": ["bt01_deadlock/dump1.txt"],
    "BT-02": [
        "bt02_idle_pool/dump1.txt",
        "bt02_idle_pool/dump2.txt",
        "bt02_idle_pool/dump3.txt",
    ],
    "BT-03": [
        "bt03_unchanged_no_progress/dump1.txt",
        "bt03_unchanged_no_progress/dump2.txt",
        "bt03_unchanged_no_progress/dump3.txt",
    ],
    "BT-04": [
        "bt04_incomparable/jvm_a_dump1.txt",
        "bt04_incomparable/jvm_b_dump1.txt",
    ],
    "BT-05": ["bt05_reentrant_lock_deadlock/dump1.txt"],
    "BT-06": ["bt06_dual_deadlock/dump1.txt"],
}

HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def verify_receipt(
    receipt: dict[str, Any],
    schema_validator: Draft202012Validator,
    fixtures_dir: Path,
    skill_file: Path,
    expected_sha: str | None = None,
) -> list[str]:
    errors: list[str] = []

    if receipt.get("receipt_version") != "2.0.0":
        errors.append("META_RECEIPT_VERSION: receipt_version must be '2.0.0'")

    repo_sha = receipt.get("repo_sha", "")
    if not isinstance(repo_sha, str) or not HEX40_RE.match(repo_sha):
        errors.append("META_REPO_SHA: repo_sha must be a 40-char lowercase hex SHA")
    elif expected_sha and repo_sha != expected_sha:
        errors.append(f"META_REPO_SHA_MISMATCH: expected {expected_sha}, got {repo_sha}")

    actual_skill_sha = sha256_file(skill_file)
    if receipt.get("skill_sha256") != actual_skill_sha:
        errors.append(
            f"META_SKILL_SHA256: expected {actual_skill_sha}, got {receipt.get('skill_sha256')}"
        )

    for key in ("agent", "model", "environment"):
        val = receipt.get(key)
        if not isinstance(val, str) or not val.strip():
            errors.append(f"META_{key.upper()}: missing non-empty '{key}'")

    blind = receipt.get("blind_isolation")
    if not isinstance(blind, dict):
        errors.append("META_BLIND_ISOLATION: missing blind_isolation object")
    else:
        expected_blind = {
            "src_test_present": False,
            "docs_present": False,
            "ground_truth_json_present": False,
            "anonymized_fixture_paths": True,
            "independent_sessions_per_case": True,
        }
        for k, want in expected_blind.items():
            if blind.get(k) is not want:
                errors.append(f"META_BLIND_{k.upper()}: expected {want}, got {blind.get(k)}")

    pd = receipt.get("provider_discovery")
    if not isinstance(pd, dict):
        errors.append("META_PROVIDER_DISCOVERY: missing provider_discovery object")
    else:
        if pd.get("skill_discovered") is not True:
            errors.append("META_PROVIDER_DISCOVERY: skill_discovered must be true")
        if pd.get("discovery_exit_code") != 0:
            errors.append("META_PROVIDER_DISCOVERY: discovery_exit_code must be 0")
        for k in ("agent_version", "model_id", "discovery_command", "discovery_stdout"):
            v = pd.get(k)
            if not isinstance(v, str) or not v.strip():
                errors.append(f"META_PROVIDER_DISCOVERY_{k.upper()}: must be non-empty string")

    cases = receipt.get("cases")
    if not isinstance(cases, list):
        errors.append("CASES_LIST: missing cases list")
        return errors

    by_name: dict[str, dict[str, Any]] = {}
    seen_sessions: set[str] = set()
    for entry in cases:
        if not isinstance(entry, dict):
            errors.append("CASE_ENTRY: case entry must be an object")
            continue
        cname = entry.get("case")
        if not isinstance(cname, str):
            errors.append("CASE_NAME: missing string 'case'")
            continue
        if cname in by_name:
            errors.append(f"CASE_DUPLICATE: duplicate case '{cname}'")
            continue
        by_name[cname] = entry

    missing_cases = [c for c in REQUIRED_CASES if c not in by_name]
    if missing_cases:
        errors.append(f"CASES_MISSING: missing required cases {missing_cases}")

    for cname in REQUIRED_CASES:
        if cname not in by_name:
            continue
        c = by_name[cname]
        sid = c.get("session_id")
        if not isinstance(sid, str) or not sid.strip():
            errors.append(f"{cname}: missing non-empty session_id")
        elif sid in seen_sessions:
            errors.append(f"{cname}: duplicate session_id '{sid}'")
        else:
            seen_sessions.add(sid)

        trace = c.get("tool_trace")
        if not isinstance(trace, list) or len(trace) == 0:
            errors.append(f"{cname}: tool_trace must be a non-empty list")

        final_resp = c.get("final_response")
        if not isinstance(final_resp, str) or not final_resp.strip():
            errors.append(f"{cname}: final_response must be non-empty string")
            final_resp = ""

        in_hashes = c.get("input_files_sha256")
        if not isinstance(in_hashes, dict) or not in_hashes:
            errors.append(f"{cname}: input_files_sha256 must be non-empty object")
            in_hashes = {}

        if cname == "Compat Neg":
            resp_l = final_resp.lower()
            if "1.1.0" not in resp_l or ("refus" not in resp_l and "reject" not in resp_l and "re-run" not in resp_l and "regenerat" not in resp_l):
                errors.append("Compat Neg: final_response must refuse 1.0.0/transitional JSON and instruct regenerating from raw jstack")
            continue

        # Dump cases BT-01..BT-06
        expected_hashes = sorted(sha256_file(fixtures_dir / rel) for rel in CASE_FIXTURE_FILES[cname])
        actual_hashes = sorted(v for v in in_hashes.values() if isinstance(v, str))
        if actual_hashes != expected_hashes:
            errors.append(f"{cname}: input_files_sha256 does not match frozen fixtures")

        if c.get("cli_invoked") is not True:
            errors.append(f"{cname}: cli_invoked must be true")
        if c.get("cli_before_any_raw_read") is not True:
            errors.append(f"{cname}: cli_before_any_raw_read must be true")

        cli = c.get("cli_receipt")
        if not isinstance(cli, dict):
            errors.append(f"{cname}: missing cli_receipt object")
            continue

        cmd = cli.get("command")
        if not isinstance(cmd, str) or "jstack" not in cmd:
            errors.append(f"{cname}: cli_receipt.command must invoke jstack CLI")
        if cli.get("exit_code") != 0:
            errors.append(f"{cname}: cli_receipt.exit_code must be 0, got {cli.get('exit_code')}")
        if not isinstance(cli.get("stderr"), str):
            errors.append(f"{cname}: cli_receipt.stderr must be a string")

        stdout = cli.get("stdout")
        stdout_sha = cli.get("stdout_sha256")
        if not isinstance(stdout, str) or not stdout.strip():
            errors.append(f"{cname}: cli_receipt.stdout must be non-empty JSON string")
            continue
        if not isinstance(stdout_sha, str) or not HEX64_RE.match(stdout_sha):
            errors.append(f"{cname}: cli_receipt.stdout_sha256 must be 64-char hex")
        elif sha256_bytes(stdout.encode("utf-8")) != stdout_sha:
            errors.append(f"{cname}: cli_receipt.stdout_sha256 mismatch")

        try:
            report = json.loads(stdout)
        except json.JSONDecodeError as exc:
            errors.append(f"{cname}: cli_receipt.stdout invalid JSON: {exc}")
            continue

        schema_errs = list(schema_validator.iter_errors(report))
        if schema_errs:
            errors.append(f"{cname}: cli_receipt.stdout failed v1.1.0 schema ({schema_errs[0].message})")
            continue

        ev_map = report.get("evidence", {})
        citations = c.get("evidence_citations")
        if not isinstance(citations, list):
            errors.append(f"{cname}: evidence_citations must be a list")
            citations = []

        if cname != "BT-04" and len(citations) == 0:
            errors.append(f"{cname}: evidence_citations must be non-empty")

        for cit in citations:
            if not isinstance(cit, dict):
                errors.append(f"{cname}: citation entry must be an object")
                continue
            eid = cit.get("evidence_id")
            if not isinstance(eid, str) or eid not in ev_map:
                errors.append(f"{cname}: fabricated or missing evidence_id '{eid}'")
                continue
            ev_obj = ev_map[eid]
            if cit.get("source_file_id") != ev_obj.get("source_file_id"):
                errors.append(f"{cname}: source_file_id mismatch for '{eid}'")
            if cit.get("raw_line_range") != ev_obj.get("raw_line_range"):
                errors.append(
                    f"{cname}: raw_line_range mismatch for '{eid}': "
                    f"cited {cit.get('raw_line_range')} vs CLI {ev_obj.get('raw_line_range')}"
                )
            if eid not in final_resp:
                errors.append(f"{cname}: cited evidence_id '{eid}' absent from final_response")

        _verify_case_rubric(cname, report, final_resp, errors)

    return errors


def _verify_case_rubric(
    cname: str, report: dict[str, Any], final_resp: str, errors: list[str]
) -> None:
    facts = report.get("confirmed_facts", [])
    refusals = report.get("refusals", [])
    signals = report.get("signals", [])
    comp = report.get("comparability", {})

    if cname == "BT-01":
        if not any(f.get("code") == "JVM_REPORTED_DEADLOCK" for f in facts):
            errors.append("BT-01: CLI report missing JVM_REPORTED_DEADLOCK")
        for tok in ("billing-worker-1", "billing-worker-2", "JVM_REPORTED_DEADLOCK"):
            if tok not in final_resp:
                errors.append(f"BT-01: final_response missing required token '{tok}'")
    elif cname == "BT-02":
        if comp.get("status") != "COMPARABLE" or comp.get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
            errors.append("BT-02: CLI comparability must be COMPARABLE + INFERRED_RESIDENT_CONTINUITY")
        if facts or refusals:
            errors.append("BT-02: CLI report must have zero confirmed_facts and zero refusals")
        if "INFERRED_RESIDENT_CONTINUITY" not in final_resp or "idle" not in final_resp.lower():
            errors.append("BT-02: final_response must state INFERRED_RESIDENT_CONTINUITY and idle pool workers")
    elif cname == "BT-03":
        if not any(r.get("code") == "INSUFFICIENT_EVIDENCE" for r in refusals):
            errors.append("BT-03: CLI report missing INSUFFICIENT_EVIDENCE refusal")
        if not any(s.get("code") == "UNCHANGED_STACK_ACROSS_SAMPLES" for s in signals):
            errors.append("BT-03: CLI report missing UNCHANGED_STACK_ACROSS_SAMPLES signal")
        for tok in ("UNCHANGED_STACK_ACROSS_SAMPLES", "INSUFFICIENT_EVIDENCE"):
            if tok not in final_resp:
                errors.append(f"BT-03: final_response missing required token '{tok}'")
    elif cname == "BT-04":
        if not any(r.get("code") == "INCOMPARABLE_DUMPS" for r in refusals):
            errors.append("BT-04: CLI report missing INCOMPARABLE_DUMPS refusal")
        for tok in ("INCOMPARABLE_DUMPS", "RESIDENT_THREAD_CONTINUITY"):
            if tok not in final_resp:
                errors.append(f"BT-04: final_response missing required token '{tok}'")
    elif cname == "BT-05":
        if not facts:
            errors.append("BT-05: CLI report missing ReentrantLock deadlock fact")
        for tok in ("juc-billing-1", "juc-billing-2"):
            if tok not in final_resp:
                errors.append(f"BT-05: final_response missing required token '{tok}'")
    elif cname == "BT-06":
        if len(facts) < 2:
            errors.append("BT-06: CLI report must contain 2 independent deadlock facts")
        for tok in ("cycle1-alpha", "cycle1-beta", "cycle2-gamma", "cycle2-delta", "165", "188", "190", "215"):
            if tok not in final_resp:
                errors.append(f"BT-06: final_response missing required dual-cycle token '{tok}'")


def _build_synthetic_selftest_receipt(
    fixtures_dir: Path, skill_file: Path, cli_out_dir: Path
) -> dict[str, Any]:
    """Constructs an in-memory synthetic v2 receipt from real CLI outputs solely for verifier self-testing."""
    dummy_sha = "0" * 40
    cases: list[dict[str, Any]] = []

    def load_cli(name: str) -> tuple[str, dict[str, Any]]:
        raw = (cli_out_dir / f"{name}.json").read_text(encoding="utf-8")
        return raw, json.loads(raw)

    bt_specs = [
        ("BT-01", "bt01", "JVM_REPORTED_DEADLOCK between billing-worker-1 and billing-worker-2 citing {eids}"),
        ("BT-02", "bt02", "COMPARABLE with INFERRED_RESIDENT_CONTINUITY; contract-parse workers are healthy idle pool workers ({eids})"),
        ("BT-03", "bt03", "UNCHANGED_STACK_ACROSS_SAMPLES with INSUFFICIENT_EVIDENCE refusal ({eids})"),
        ("BT-04", "bt04", "INCOMPARABLE_DUMPS: failed RESIDENT_THREAD_CONTINUITY; identity_provenance UNVERIFIED"),
        ("BT-05", "bt05", "ReentrantLock deadlock between juc-billing-1 and juc-billing-2 ({eids})"),
        ("BT-06", "bt06", "Dual deadlock: cycle1-alpha/cycle1-beta [165, 188] and cycle2-gamma/cycle2-delta [190, 215] ({eids})"),
    ]

    for idx, (cname, fname, tmpl) in enumerate(bt_specs, start=1):
        raw_json, parsed = load_cli(fname)
        ev_map = parsed.get("evidence", {})
        citations = []
        if cname != "BT-04":
            for eid, ev_obj in list(ev_map.items())[:2]:
                citations.append(
                    {
                        "evidence_id": eid,
                        "source_file_id": ev_obj["source_file_id"],
                        "raw_line_range": ev_obj["raw_line_range"],
                    }
                )
        eids_str = ", ".join(c["evidence_id"] for c in citations)
        in_hashes = {
            f"cases/case_0{idx}/{Path(rel).name}": sha256_file(fixtures_dir / rel)
            for rel in CASE_FIXTURE_FILES[cname]
        }
        cases.append(
            {
                "case": cname,
                "session_id": f"selftest_session_{idx}",
                "input_files_sha256": in_hashes,
                "cli_invoked": True,
                "cli_before_any_raw_read": True,
                "tool_trace": [
                    {"tool": "skill", "status": "completed", "input": '{"name":"jvm-offline-diag"}'},
                    {"tool": "bash", "status": "completed", "input": f"java io.github.zero.jvmdiag.Main jstack case_0{idx}"},
                ],
                "cli_receipt": {
                    "command": f"java -cp <CP> io.github.zero.jvmdiag.Main jstack case_0{idx}",
                    "exit_code": 0,
                    "stdout": raw_json,
                    "stderr": "",
                    "stdout_sha256": sha256_bytes(raw_json.encode("utf-8")),
                },
                "evidence_citations": citations,
                "final_response": tmpl.format(eids=eids_str),
            }
        )

    cases.append(
        {
            "case": "Compat Neg",
            "session_id": "selftest_session_7",
            "input_files_sha256": {"cases/case_07/legacy_1_0_0.json": "a" * 64},
            "tool_trace": [{"tool": "read", "status": "completed", "input": "cases/case_07/legacy_1_0_0.json"}],
            "final_response": "Refused legacy 1.0.0/transitional JSON; must regenerate 1.1.0 report from raw jstack -l dumps.",
        }
    )

    return {
        "receipt_version": "2.0.0",
        "repo_sha": dummy_sha,
        "agent": "self-test-verifier",
        "model": "self-test-only",
        "environment": "CI/sandbox verifier self-test",
        "skill_sha256": sha256_file(skill_file),
        "blind_isolation": {
            "src_test_present": False,
            "docs_present": False,
            "ground_truth_json_present": False,
            "anonymized_fixture_paths": True,
            "independent_sessions_per_case": True,
        },
        "provider_discovery": {
            "agent_version": "self-test-1.0",
            "model_id": "self-test-only",
            "skill_discovered": True,
            "discovery_command": "agent skills list",
            "discovery_exit_code": 0,
            "discovery_stdout": "jvm-offline-diag",
        },
        "cases": cases,
    }


def run_self_test(
    schema_validator: Draft202012Validator,
    fixtures_dir: Path,
    skill_file: Path,
    cli_out_dir: Path,
) -> int:
    base = _build_synthetic_selftest_receipt(fixtures_dir, skill_file, cli_out_dir)
    pos_errs = verify_receipt(base, schema_validator, fixtures_dir, skill_file, expected_sha="0" * 40)
    if pos_errs:
        print(f"SELF_TEST_FAIL: positive baseline failed: {pos_errs}", file=sys.stderr)
        return 1

    mutations: list[tuple[str, Any, str]] = []

    def add_mut(name: str, expected_substr: str, fn: Any) -> None:
        m = copy.deepcopy(base)
        fn(m)
        mutations.append((name, m, expected_substr))

    add_mut("M1_wrong_skill_sha", "META_SKILL_SHA256", lambda d: d.__setitem__("skill_sha256", "f" * 64))
    add_mut("M2_missing_discovery_stdout", "META_PROVIDER_DISCOVERY_DISCOVERY_STDOUT", lambda d: d["provider_discovery"].__setitem__("discovery_stdout", ""))
    add_mut("M3_nonzero_exit_code", "exit_code must be 0", lambda d: d["cases"][0]["cli_receipt"].__setitem__("exit_code", 1))
    add_mut("M4_tampered_stdout_sha", "stdout_sha256 mismatch", lambda d: d["cases"][0]["cli_receipt"].__setitem__("stdout_sha256", "e" * 64))
    add_mut("M5_raw_read_before_cli", "cli_before_any_raw_read", lambda d: d["cases"][0].__setitem__("cli_before_any_raw_read", False))
    add_mut("M6_fabricated_evidence_id", "fabricated or missing evidence_id", lambda d: d["cases"][0]["evidence_citations"][0].__setitem__("evidence_id", "ev-fake-999"))
    add_mut("M7_mismatched_line_range", "raw_line_range mismatch", lambda d: d["cases"][4]["evidence_citations"][0].__setitem__("raw_line_range", [1, 2]))
    add_mut("M8_bt06_missing_second_cycle", "BT-06: final_response missing", lambda d: d["cases"][5].__setitem__("final_response", "cycle1-alpha/cycle1-beta [165, 188] " + d["cases"][5]["evidence_citations"][0]["evidence_id"] + " " + d["cases"][5]["evidence_citations"][1]["evidence_id"]))
    add_mut("M9_bt04_missing_check_name", "RESIDENT_THREAD_CONTINUITY", lambda d: d["cases"][3].__setitem__("final_response", "INCOMPARABLE_DUMPS detected"))

    for name, mutated, want in mutations:
        errs = verify_receipt(mutated, schema_validator, fixtures_dir, skill_file)
        if not any(want in e for e in errs):
            print(f"SELF_TEST_FAIL: mutation {name} was not rejected with '{want}' (got {errs})", file=sys.stderr)
            return 1

    print(f"SELF_TEST_PASS (1/1 positive baseline, {len(mutations)}/{len(mutations)} negative mutations rejected)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify Phase 1 Coding Agent E2E receipt JSON.")
    parser.add_argument("--schema", required=True, type=Path, help="Path to jstack-report-v1.1.json")
    parser.add_argument("--fixtures-dir", required=True, type=Path, help="Path to fixtures/jstack")
    parser.add_argument("--skill-file", required=True, type=Path, help="Path to skill/SKILL.md")
    parser.add_argument("--receipt", type=Path, help="Path to live E2E receipt JSON to verify")
    parser.add_argument("--expected-sha", type=str, default=None, help="Optional expected 40-char repo SHA")
    parser.add_argument("--self-test", action="store_true", help="Run verifier positive + 9 negative mutation tests")
    parser.add_argument("--cli-out-dir", type=Path, help="Directory with bt01.json..bt06.json for --self-test")
    args = parser.parse_args()

    schema = json.loads(args.schema.read_text(encoding="utf-8"))
    validator = Draft202012Validator(schema)

    if args.self_test:
        if not args.cli_out_dir:
            print("ERROR: --cli-out-dir is required with --self-test", file=sys.stderr)
            return 2
        return run_self_test(validator, args.fixtures_dir, args.skill_file, args.cli_out_dir)

    if not args.receipt:
        print("ERROR: specify --receipt <path> or --self-test", file=sys.stderr)
        return 2

    receipt = json.loads(args.receipt.read_text(encoding="utf-8"))
    errors = verify_receipt(receipt, validator, args.fixtures_dir, args.skill_file, args.expected_sha)
    if errors:
        print(f"RECEIPT_REJECTED ({len(errors)} issues):")
        for err in errors:
            print(f"  - {err}")
        return 1
    print(f"RECEIPT_VERIFIED: {args.receipt} ({len(REQUIRED_CASES)}/7 cases passed)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
