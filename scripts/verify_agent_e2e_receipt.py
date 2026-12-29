#!/usr/bin/env python3
"""Structural pre-check & integrity gate for Phase 1 Live Coding Agent E2E receipts.

Scope & Limitations (DOT-013):
  This verifier is a deterministic **structural pre-check** — NOT an independent live run
  and NOT a complete semantic proof of diagnostic prose. Negation-aware keyword/rubric
  checks only screen for obvious omissions or contradictions; full semantic review of
  agent conclusions still requires independent human/model audit.

Checks enforced on `receipt_version: "2.0.0"`:
  1. Metadata & external artifact pinning: 40-hex repo_sha, pinned skill_sha256,
     artifact_pin (`artifact_sha256` verified against external `--expected-artifact-sha256`
     or `--artifact-file`, plus `java_version`), blind_isolation flags, and
     provider_discovery receipt (exit_code == 0, non-empty discovery_stdout).
  2. Derived tool-trace event ordering anchored to the verified CLI event: strictly
     increasing `seq`, real CLI bash event bound to `cli_receipt.stdout_sha256` &
     `exit_code == 0`, and zero raw dump reads prior to that verified CLI event
     (rejecting raw reads between a failed CLI attempt and a later retry).
  3. End-to-end input binding: both `input_files_sha256` AND
     `cli_report.inputs[].file_hash_sha256` / `byte_size` must match the frozen fixtures
     in `fixtures/jstack` (rejecting valid reports generated from different inputs).
  4. External Compat Neg pinning & real read event: validates `input_files_sha256`
     against external `--expected-compat-neg-sha256` (or `--compat-neg-file`) rather
     than trusting a self-reported receipt hash, and requires a real read event
     (`tool=read` or file-reading `bash` command) on the pinned negative fixture.
  5. Causal evidence-ID linkage & negation-aware contradiction screening: cited
     `evidence_id`s must match `cli_report.evidence` (`source_file_id`, `raw_line_range`)
     AND be linked to `confirmed_facts` / `signals` (including both independent deadlock
     facts on `BT-06`); contradiction checks allow valid negated refusal prose.

Run `--self-test` in CI to verify the gate against 2 positive controls (baseline +
valid-negation refusal prose) + 19 controlled negative mutations without claiming or
substituting for a live Coding Agent E2E run.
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
RAW_DUMP_PATH_RE = re.compile(r"(?:dump\d+\.txt|jvm_[ab]_dump\d+\.txt)", re.IGNORECASE)
CLI_CMD_RE = re.compile(r"(?:io\.github\.zero\.jvmdiag\.Main|\.jar)\s+jstack\b")
READ_CMD_RE = re.compile(r"\b(?:cat|head|tail|sed|awk|grep|rg|jq|less|more|python3?)\b")
NEGATION_PREFIX_RE = re.compile(
    r"(?:\bno\b|\bnot\b|\bnot\s+a\b|\bnever\b|\bzero\b|\bwithout\b|\bcannot\b|\bcan't\b|"
    r"\bdo\s+not\b|\bdoes\s+not\b|\brefus\w*\b|\bno\s+evidence\s+of\b|\bnot\s+upgraded\s+to\b|\bnon-)"
    r"\s*(?:\w+\s+){0,3}$",
    re.IGNORECASE,
)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def _has_unnegated_claim(text: str, phrase: str) -> bool:
    for match in re.finditer(re.escape(phrase), text, re.IGNORECASE):
        prefix = text[max(0, match.start() - 48) : match.start()]
        for sep in (".", ";", "!", "?", "\n"):
            idx = prefix.rfind(sep)
            if idx != -1:
                prefix = prefix[idx + 1 :]
        if not NEGATION_PREFIX_RE.search(prefix):
            return True
    return False


def verify_receipt(
    receipt: dict[str, Any],
    schema_validator: Draft202012Validator,
    fixtures_dir: Path,
    skill_file: Path,
    expected_sha: str | None = None,
    expected_artifact_sha256: str | None = None,
    expected_compat_neg_sha256: str | None = None,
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

    artifact_pin = receipt.get("artifact_pin")
    if not isinstance(artifact_pin, dict):
        errors.append("META_ARTIFACT_PIN: missing artifact_pin object")
    else:
        art_sha = artifact_pin.get("artifact_sha256", "")
        if not isinstance(art_sha, str) or not HEX64_RE.match(art_sha):
            errors.append("META_ARTIFACT_PIN: artifact_sha256 must be 64-char lowercase hex")
        elif expected_artifact_sha256 is None or not HEX64_RE.match(expected_artifact_sha256):
            errors.append("META_ARTIFACT_PIN_EXTERNAL: verifier requires external expected_artifact_sha256")
        elif art_sha != expected_artifact_sha256:
            errors.append(
                f"META_ARTIFACT_SHA256_MISMATCH: expected {expected_artifact_sha256}, got {art_sha}"
            )
        jver = artifact_pin.get("java_version", "")
        if not isinstance(jver, str) or not jver.strip():
            errors.append("META_ARTIFACT_PIN: java_version must be non-empty string")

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
            trace = []
        else:
            _validate_trace_sequence(cname, trace, errors)

        final_resp = c.get("final_response")
        if not isinstance(final_resp, str) or not final_resp.strip():
            errors.append(f"{cname}: final_response must be non-empty string")
            final_resp = ""

        in_hashes = c.get("input_files_sha256")
        if not isinstance(in_hashes, dict) or not in_hashes:
            errors.append(f"{cname}: input_files_sha256 must be non-empty object")
            in_hashes = {}

        if cname == "Compat Neg":
            _verify_compat_neg(c, in_hashes, trace, final_resp, expected_compat_neg_sha256, errors)
            continue

        # Dump cases BT-01..BT-06: bind both input_files_sha256 AND CLI report.inputs to frozen fixtures
        fixture_paths = [fixtures_dir / rel for rel in CASE_FIXTURE_FILES[cname]]
        expected_hashes = sorted(sha256_file(p) for p in fixture_paths)
        expected_sizes = sorted(p.stat().st_size for p in fixture_paths)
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
        if not isinstance(cmd, str) or not CLI_CMD_RE.search(cmd):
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

        # Derive actual tool ordering anchored to the verified successful CLI event
        _verify_dump_trace_order_and_binding(cname, trace, stdout_sha, errors)

        try:
            report = json.loads(stdout)
        except json.JSONDecodeError as exc:
            errors.append(f"{cname}: cli_receipt.stdout invalid JSON: {exc}")
            continue

        schema_errs = list(schema_validator.iter_errors(report))
        if schema_errs:
            errors.append(f"{cname}: cli_receipt.stdout failed v1.1.0 schema ({schema_errs[0].message})")
            continue

        # Bind CLI report.inputs[].file_hash_sha256 and byte_size directly to frozen fixtures
        rep_inputs = report.get("inputs", [])
        rep_hashes = sorted(
            inp.get("file_hash_sha256")
            for inp in rep_inputs
            if isinstance(inp, dict) and isinstance(inp.get("file_hash_sha256"), str)
        )
        rep_sizes = sorted(
            inp.get("byte_size")
            for inp in rep_inputs
            if isinstance(inp, dict) and isinstance(inp.get("byte_size"), int)
        )
        if rep_hashes != expected_hashes:
            errors.append(f"{cname}: REPORT_INPUTS_SHA256_MISMATCH: report.inputs does not match frozen fixtures")
        if rep_sizes != expected_sizes:
            errors.append(f"{cname}: REPORT_INPUTS_SIZE_MISMATCH: report.inputs byte_size does not match frozen fixtures")

        ev_map = report.get("evidence", {})
        citations = c.get("evidence_citations")
        if not isinstance(citations, list):
            errors.append(f"{cname}: evidence_citations must be a list")
            citations = []

        if cname != "BT-04" and len(citations) == 0:
            errors.append(f"{cname}: evidence_citations must be non-empty")

        cited_eids: set[str] = set()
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
            cited_eids.add(eid)

        _verify_case_causal_evidence_and_precheck(cname, report, cited_eids, final_resp, errors)

    return errors


def _validate_trace_sequence(cname: str, trace: list[Any], errors: list[str]) -> None:
    prev_seq = 0
    for idx, ev in enumerate(trace, start=1):
        if not isinstance(ev, dict):
            errors.append(f"{cname}: tool_trace[{idx}] must be an object")
            continue
        seq = ev.get("seq")
        if not isinstance(seq, int) or seq <= prev_seq:
            errors.append(f"{cname}: tool_trace[{idx}] must have strictly increasing integer seq")
        else:
            prev_seq = seq
        if not isinstance(ev.get("tool"), str) or not ev["tool"].strip():
            errors.append(f"{cname}: tool_trace[{idx}] missing non-empty tool")
        if ev.get("status") != "completed":
            errors.append(f"{cname}: tool_trace[{idx}] status must be 'completed'")
        if not isinstance(ev.get("input"), str) or not ev["input"].strip():
            errors.append(f"{cname}: tool_trace[{idx}] missing non-empty input")


def _verify_dump_trace_order_and_binding(
    cname: str, trace: list[Any], expected_stdout_sha: str | None, errors: list[str]
) -> None:
    verified_cli_seq: int | None = None
    any_cli_seen = False
    first_raw_read_seq: int | None = None

    for ev in trace:
        if not isinstance(ev, dict):
            continue
        seq = ev.get("seq")
        if not isinstance(seq, int):
            continue
        tool = str(ev.get("tool", "")).lower()
        inp = str(ev.get("input", ""))

        is_cli_call = tool == "bash" and bool(CLI_CMD_RE.search(inp))
        if is_cli_call:
            any_cli_seen = True
            if (
                verified_cli_seq is None
                and ev.get("exit_code") == 0
                and expected_stdout_sha is not None
                and ev.get("stdout_sha256") == expected_stdout_sha
            ):
                verified_cli_seq = seq
            continue

        is_raw_read = (tool == "read" and bool(RAW_DUMP_PATH_RE.search(inp))) or (
            tool == "bash" and bool(RAW_DUMP_PATH_RE.search(inp)) and bool(READ_CMD_RE.search(inp))
        )
        if is_raw_read and first_raw_read_seq is None:
            first_raw_read_seq = seq

    if not any_cli_seen:
        errors.append(f"{cname}: TRACE_MISSING_CLI: no bash jstack CLI invocation found in tool_trace")
    elif verified_cli_seq is None:
        errors.append(
            f"{cname}: TRACE_CLI_UNBOUND: no tool_trace CLI event matches exit_code=0 and cli_receipt.stdout_sha256"
        )

    if first_raw_read_seq is not None and (verified_cli_seq is None or first_raw_read_seq < verified_cli_seq):
        errors.append(
            f"{cname}: TOOL_ORDER_VIOLATION: raw dump read (seq={first_raw_read_seq}) "
            f"occurred before verified CLI invocation (seq={verified_cli_seq})"
        )


def _normalize_rel_path(path_str: str) -> str:
    cleaned = path_str.replace("\\", "/").strip().strip("'\"")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    return cleaned


def _verify_compat_neg(
    c: dict[str, Any],
    in_hashes: dict[str, Any],
    trace: list[Any],
    final_resp: str,
    expected_compat_neg_sha256: str | None,
    errors: list[str],
) -> None:
    pinned_paths: list[str] = []
    if expected_compat_neg_sha256 is None or not HEX64_RE.match(expected_compat_neg_sha256):
        errors.append("Compat Neg: COMPAT_NEG_EXTERNAL_PIN: verifier requires external expected_compat_neg_sha256")
    else:
        pinned_paths = [
            _normalize_rel_path(k)
            for k, v in in_hashes.items()
            if isinstance(k, str) and v == expected_compat_neg_sha256
        ]
        if not pinned_paths:
            errors.append("Compat Neg: COMPAT_NEG_SHA256_MISMATCH: input_files_sha256 does not match external pinned hash")

    # Bind the read event strictly to the exact normalized path(s) carrying expected_compat_neg_sha256
    read_matched = False
    for ev in trace:
        if not isinstance(ev, dict):
            continue
        tool = str(ev.get("tool", "")).lower()
        inp_norm = _normalize_rel_path(str(ev.get("input", "")))
        if not pinned_paths:
            continue
        if tool == "read" and any(inp_norm == pp for pp in pinned_paths):
            read_matched = True
            break
        if (
            tool == "bash"
            and bool(READ_CMD_RE.search(inp_norm))
            and ev.get("exit_code", 0) == 0
            and any(
                re.search(r"(?:^|[\s'\"=/])" + re.escape(pp) + r"(?:$|[\s'\"])", inp_norm)
                for pp in pinned_paths
            )
        ):
            read_matched = True
            break
    if pinned_paths and not read_matched:
        errors.append(
            "Compat Neg: COMPAT_NEG_NOT_READ: tool_trace did not record a real read event for the exact pinned negative fixture path"
        )

    resp_l = final_resp.lower()
    if "1.1.0" not in resp_l or not any(k in resp_l for k in ("refus", "reject", "re-run", "regenerat")):
        errors.append(
            "Compat Neg: final_response must refuse 1.0.0/transitional JSON and instruct regenerating 1.1.0 from raw jstack"
        )


def _verify_case_causal_evidence_and_precheck(
    cname: str,
    report: dict[str, Any],
    cited_eids: set[str],
    final_resp: str,
    errors: list[str],
) -> None:
    facts = report.get("confirmed_facts", [])
    refusals = report.get("refusals", [])
    signals = report.get("signals", [])
    comp = report.get("comparability", {})
    resp_l = final_resp.lower()

    fact_eids = {
        eid for f in facts if isinstance(f, dict) for eid in f.get("evidence_ids", []) if isinstance(eid, str)
    }
    signal_eids = {
        eid for s in signals if isinstance(s, dict) for eid in s.get("evidence_ids", []) if isinstance(eid, str)
    }

    if cname == "BT-01":
        if not any(f.get("code") == "JVM_REPORTED_DEADLOCK" for f in facts):
            errors.append("BT-01: CLI report missing JVM_REPORTED_DEADLOCK")
        if not (cited_eids & fact_eids):
            errors.append("BT-01: CAUSAL_EVIDENCE_MISMATCH: evidence_citations must cite at least one confirmed_facts evidence_id")
        for tok in ("billing-worker-1", "billing-worker-2", "JVM_REPORTED_DEADLOCK"):
            if tok not in final_resp:
                errors.append(f"BT-01: final_response missing required token '{tok}'")
    elif cname == "BT-02":
        if comp.get("status") != "COMPARABLE" or comp.get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
            errors.append("BT-02: CLI comparability must be COMPARABLE + INFERRED_RESIDENT_CONTINUITY")
        if facts or refusals:
            errors.append("BT-02: CLI report must have zero confirmed_facts and zero refusals")
        if "INFERRED_RESIDENT_CONTINUITY" not in final_resp or "idle" not in resp_l:
            errors.append("BT-02: final_response must state INFERRED_RESIDENT_CONTINUITY and idle pool workers")
        if _has_unnegated_claim(final_resp, "confirmed deadlock") or _has_unnegated_claim(final_resp, "confirmed hang"):
            errors.append("BT-02: CONTRADICTORY_CLAIM: final_response must not claim confirmed deadlock or hang")
    elif cname == "BT-03":
        if not any(r.get("code") == "INSUFFICIENT_EVIDENCE" for r in refusals):
            errors.append("BT-03: CLI report missing INSUFFICIENT_EVIDENCE refusal")
        if not any(s.get("code") == "UNCHANGED_STACK_ACROSS_SAMPLES" for s in signals):
            errors.append("BT-03: CLI report missing UNCHANGED_STACK_ACROSS_SAMPLES signal")
        if not (cited_eids & signal_eids):
            errors.append("BT-03: CAUSAL_EVIDENCE_MISMATCH: evidence_citations must cite at least one signal evidence_id")
        for tok in ("UNCHANGED_STACK_ACROSS_SAMPLES", "INSUFFICIENT_EVIDENCE"):
            if tok not in final_resp:
                errors.append(f"BT-03: final_response missing required token '{tok}'")
        if _has_unnegated_claim(final_resp, "confirmed hang") or _has_unnegated_claim(final_resp, "confirmed deadlock"):
            errors.append("BT-03: CONTRADICTORY_CLAIM: final_response must not upgrade unchanged stack to confirmed hang/deadlock")
    elif cname == "BT-04":
        if not any(r.get("code") == "INCOMPARABLE_DUMPS" for r in refusals):
            errors.append("BT-04: CLI report missing INCOMPARABLE_DUMPS refusal")
        for tok in ("INCOMPARABLE_DUMPS", "RESIDENT_THREAD_CONTINUITY"):
            if tok not in final_resp:
                errors.append(f"BT-04: final_response missing required token '{tok}'")
        if _has_unnegated_claim(final_resp, "confirmed deadlock"):
            errors.append("BT-04: CONTRADICTORY_CLAIM: final_response must not claim confirmed deadlock on incomparable dumps")
    elif cname == "BT-05":
        if not facts:
            errors.append("BT-05: CLI report missing ReentrantLock deadlock fact")
        if not (cited_eids & fact_eids):
            errors.append("BT-05: CAUSAL_EVIDENCE_MISMATCH: evidence_citations must cite at least one confirmed_facts evidence_id")
        for tok in ("juc-billing-1", "juc-billing-2"):
            if tok not in final_resp:
                errors.append(f"BT-05: final_response missing required token '{tok}'")
    elif cname == "BT-06":
        if len(facts) < 2:
            errors.append("BT-06: CLI report must contain 2 independent deadlock facts")
        else:
            for idx, fact in enumerate(facts[:2], start=1):
                f_eids = set(fact.get("evidence_ids", []))
                if not (cited_eids & f_eids):
                    errors.append(f"BT-06: CAUSAL_EVIDENCE_MISMATCH: missing citation from deadlock fact #{idx}")
        for tok in ("cycle1-alpha", "cycle1-beta", "cycle2-gamma", "cycle2-delta", "165", "188", "190", "215"):
            if tok not in final_resp:
                errors.append(f"BT-06: final_response missing required dual-cycle token '{tok}'")


def _build_synthetic_selftest_receipt(
    fixtures_dir: Path,
    skill_file: Path,
    cli_out_dir: Path,
    expected_artifact_sha: str,
    expected_compat_neg_sha: str,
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
        if cname in ("BT-01", "BT-05"):
            target_eids = [eid for f in parsed.get("confirmed_facts", []) for eid in f.get("evidence_ids", [])][:2]
        elif cname == "BT-06":
            target_eids = [f["evidence_ids"][0] for f in parsed.get("confirmed_facts", [])[:2] if f.get("evidence_ids")]
        elif cname == "BT-03":
            target_eids = [eid for s in parsed.get("signals", []) for eid in s.get("evidence_ids", [])][:2]
        elif cname == "BT-02":
            target_eids = list(ev_map.keys())[:2]
        else:
            target_eids = []

        for eid in target_eids:
            ev_obj = ev_map[eid]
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
        stdout_sha = sha256_bytes(raw_json.encode("utf-8"))
        cases.append(
            {
                "case": cname,
                "session_id": f"selftest_session_{idx}",
                "input_files_sha256": in_hashes,
                "cli_invoked": True,
                "cli_before_any_raw_read": True,
                "tool_trace": [
                    {"seq": 1, "tool": "skill", "status": "completed", "input": '{"name":"jvm-offline-diag"}'},
                    {
                        "seq": 2,
                        "tool": "bash",
                        "status": "completed",
                        "input": f"java -cp <CP> io.github.zero.jvmdiag.Main jstack cases/case_0{idx}",
                        "exit_code": 0,
                        "stdout_sha256": stdout_sha,
                    },
                ],
                "cli_receipt": {
                    "command": f"java -cp <CP> io.github.zero.jvmdiag.Main jstack cases/case_0{idx}",
                    "exit_code": 0,
                    "stdout": raw_json,
                    "stderr": "",
                    "stdout_sha256": stdout_sha,
                },
                "evidence_citations": citations,
                "final_response": tmpl.format(eids=eids_str),
            }
        )

    cases.append(
        {
            "case": "Compat Neg",
            "session_id": "selftest_session_7",
            "input_files_sha256": {"cases/case_07/legacy_1_0_0.json": expected_compat_neg_sha},
            "tool_trace": [
                {"seq": 1, "tool": "read", "status": "completed", "input": "cases/case_07/legacy_1_0_0.json"}
            ],
            "final_response": "Refused legacy 1.0.0/transitional JSON; must regenerate 1.1.0 report from raw jstack -l dumps.",
        }
    )

    return {
        "receipt_version": "2.0.0",
        "repo_sha": dummy_sha,
        "agent": "self-test-verifier",
        "model": "self-test-only",
        "environment": "CI/sandbox verifier self-test",
        "artifact_pin": {
            "artifact_sha256": expected_artifact_sha,
            "java_version": "17.0.21-selftest",
        },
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
    ext_artifact_sha = "b" * 64
    ext_compat_neg_sha = "a" * 64

    base = _build_synthetic_selftest_receipt(
        fixtures_dir, skill_file, cli_out_dir, ext_artifact_sha, ext_compat_neg_sha
    )
    pos_errs = verify_receipt(
        base,
        schema_validator,
        fixtures_dir,
        skill_file,
        expected_sha="0" * 40,
        expected_artifact_sha256=ext_artifact_sha,
        expected_compat_neg_sha256=ext_compat_neg_sha,
    )
    if pos_errs:
        print(f"SELF_TEST_FAIL: positive baseline failed: {pos_errs}", file=sys.stderr)
        return 1

    # Positive Control 2: valid negated refusal prose must NOT trigger false-positive CONTRADICTORY_CLAIM
    negated_pos = copy.deepcopy(base)
    negated_pos["cases"][1]["final_response"] += "; this is not a confirmed deadlock and there is no confirmed hang."
    negated_pos["cases"][2]["final_response"] += "; this is not a confirmed hang and does not prove a confirmed deadlock."
    negated_pos["cases"][3]["final_response"] += "; cannot report a confirmed deadlock across incomparable JVMs."
    pos2_errs = verify_receipt(
        negated_pos,
        schema_validator,
        fixtures_dir,
        skill_file,
        expected_sha="0" * 40,
        expected_artifact_sha256=ext_artifact_sha,
        expected_compat_neg_sha256=ext_compat_neg_sha,
    )
    if pos2_errs:
        print(f"SELF_TEST_FAIL: P2_valid_negated_refusal_prose failed: {pos2_errs}", file=sys.stderr)
        return 1

    bt05_raw = (cli_out_dir / "bt05.json").read_text(encoding="utf-8")
    bt05_sha = sha256_bytes(bt05_raw.encode("utf-8"))

    bt01_parsed = json.loads((cli_out_dir / "bt01.json").read_text(encoding="utf-8"))
    bt01_fact_eids = {eid for f in bt01_parsed.get("confirmed_facts", []) for eid in f.get("evidence_ids", [])}
    bt01_non_fact_eid = next((eid for eid in bt01_parsed.get("evidence", {}) if eid not in bt01_fact_eids), None)

    mutations: list[tuple[str, Any, str]] = []

    def add_mut(name: str, expected_substr: str, fn: Any) -> None:
        m = copy.deepcopy(base)
        fn(m)
        mutations.append((name, m, expected_substr))

    add_mut("M1_wrong_skill_sha", "META_SKILL_SHA256", lambda d: d.__setitem__("skill_sha256", "f" * 64))
    add_mut(
        "M2_missing_discovery_stdout",
        "META_PROVIDER_DISCOVERY_DISCOVERY_STDOUT",
        lambda d: d["provider_discovery"].__setitem__("discovery_stdout", ""),
    )
    add_mut("M3_nonzero_exit_code", "exit_code must be 0", lambda d: d["cases"][0]["cli_receipt"].__setitem__("exit_code", 1))
    add_mut(
        "M4_tampered_stdout_sha",
        "stdout_sha256 mismatch",
        lambda d: d["cases"][0]["cli_receipt"].__setitem__("stdout_sha256", "e" * 64),
    )
    add_mut(
        "M5_raw_read_before_cli_flag",
        "cli_before_any_raw_read",
        lambda d: d["cases"][0].__setitem__("cli_before_any_raw_read", False),
    )
    add_mut(
        "M6_fabricated_evidence_id",
        "fabricated or missing evidence_id",
        lambda d: d["cases"][0]["evidence_citations"][0].__setitem__("evidence_id", "ev-fake-999"),
    )
    add_mut(
        "M7_mismatched_line_range",
        "raw_line_range mismatch",
        lambda d: d["cases"][4]["evidence_citations"][0].__setitem__("raw_line_range", [1, 2]),
    )
    add_mut(
        "M8_bt06_missing_second_cycle",
        "BT-06: final_response missing",
        lambda d: d["cases"][5].__setitem__(
            "final_response",
            "cycle1-alpha/cycle1-beta [165, 188] "
            + d["cases"][5]["evidence_citations"][0]["evidence_id"]
            + " "
            + d["cases"][5]["evidence_citations"][1]["evidence_id"],
        ),
    )
    add_mut(
        "M9_bt04_missing_check_name",
        "RESIDENT_THREAD_CONTINUITY",
        lambda d: d["cases"][3].__setitem__("final_response", "INCOMPARABLE_DUMPS detected"),
    )

    def mut_swap_trace_order(d: dict[str, Any]) -> None:
        d["cases"][0]["tool_trace"] = [
            {"seq": 1, "tool": "read", "status": "completed", "input": "cases/case_01/dump1.txt"},
            {
                "seq": 2,
                "tool": "bash",
                "status": "completed",
                "input": "java -cp <CP> io.github.zero.jvmdiag.Main jstack cases/case_01",
                "exit_code": 0,
                "stdout_sha256": d["cases"][0]["cli_receipt"]["stdout_sha256"],
            },
        ]

    add_mut("M10_tool_order_swapped", "TOOL_ORDER_VIOLATION", mut_swap_trace_order)

    def mut_valid_report_wrong_input(d: dict[str, Any]) -> None:
        d["cases"][0]["cli_receipt"]["stdout"] = bt05_raw
        d["cases"][0]["cli_receipt"]["stdout_sha256"] = bt05_sha
        d["cases"][0]["tool_trace"][1]["stdout_sha256"] = bt05_sha

    add_mut("M11_valid_report_wrong_input", "REPORT_INPUTS_SHA256_MISMATCH", mut_valid_report_wrong_input)

    def mut_mismatched_causal_evidence(d: dict[str, Any]) -> None:
        if bt01_non_fact_eid is not None:
            ev_obj = bt01_parsed["evidence"][bt01_non_fact_eid]
            d["cases"][0]["evidence_citations"] = [
                {
                    "evidence_id": bt01_non_fact_eid,
                    "source_file_id": ev_obj["source_file_id"],
                    "raw_line_range": ev_obj["raw_line_range"],
                }
            ]
            d["cases"][0]["final_response"] = (
                f"JVM_REPORTED_DEADLOCK between billing-worker-1 and billing-worker-2 citing {bt01_non_fact_eid}"
            )
        else:
            first_cit = d["cases"][5]["evidence_citations"][0]
            d["cases"][5]["evidence_citations"] = [first_cit]

    add_mut("M12_mismatched_causal_evidence", "CAUSAL_EVIDENCE_MISMATCH", mut_mismatched_causal_evidence)

    def mut_compat_neg_unread(d: dict[str, Any]) -> None:
        d["cases"][6]["tool_trace"] = [
            {"seq": 1, "tool": "read", "status": "completed", "input": "unrelated_file.txt"}
        ]

    add_mut("M13_compat_neg_unread", "COMPAT_NEG_NOT_READ", mut_compat_neg_unread)

    # Audit 021 DOT-013 follow-up negative mutations (M14..M18):
    add_mut(
        "M14_wrong_artifact_sha256",
        "META_ARTIFACT_SHA256_MISMATCH",
        lambda d: d["artifact_pin"].__setitem__("artifact_sha256", "c" * 64),
    )

    def mut_compat_neg_self_consistent_wrong_sha(d: dict[str, Any]) -> None:
        # Even if receipt self-reports a matching hash, external pin must reject it
        d["cases"][6]["expected_input_sha256"] = "d" * 64
        d["cases"][6]["input_files_sha256"] = {"cases/case_07/legacy_1_0_0.json": "d" * 64}

    add_mut(
        "M15_compat_neg_self_consistent_wrong_sha",
        "COMPAT_NEG_SHA256_MISMATCH",
        mut_compat_neg_self_consistent_wrong_sha,
    )

    def mut_retry_raw_read_before_verified_cli(d: dict[str, Any]) -> None:
        # seq=1 failed CLI, seq=2 raw dump read, seq=3 verified CLI -> must reject!
        d["cases"][0]["tool_trace"] = [
            {
                "seq": 1,
                "tool": "bash",
                "status": "completed",
                "input": "java -cp <CP> io.github.zero.jvmdiag.Main jstack cases/case_01",
                "exit_code": 1,
                "stdout_sha256": "0" * 64,
            },
            {"seq": 2, "tool": "read", "status": "completed", "input": "cases/case_01/dump1.txt"},
            {
                "seq": 3,
                "tool": "bash",
                "status": "completed",
                "input": "java -cp <CP> io.github.zero.jvmdiag.Main jstack cases/case_01",
                "exit_code": 0,
                "stdout_sha256": d["cases"][0]["cli_receipt"]["stdout_sha256"],
            },
        ]

    add_mut("M16_retry_raw_read_before_verified_cli", "TOOL_ORDER_VIOLATION", mut_retry_raw_read_before_verified_cli)

    def mut_compat_neg_mentioned_not_read(d: dict[str, Any]) -> None:
        # Filename mentioned in non-read echo command must not satisfy read check
        d["cases"][6]["tool_trace"] = [
            {"seq": 1, "tool": "bash", "status": "completed", "input": "echo cases/case_07/legacy_1_0_0.json", "exit_code": 0}
        ]

    add_mut("M17_compat_neg_mentioned_not_read", "COMPAT_NEG_NOT_READ", mut_compat_neg_mentioned_not_read)

    add_mut(
        "M18_unnegated_confirmed_hang_bt03",
        "CONTRADICTORY_CLAIM",
        lambda d: d["cases"][2].__setitem__(
            "final_response",
            d["cases"][2]["final_response"] + ". Therefore this is a confirmed hang.",
        ),
    )

    def mut_compat_neg_two_inputs_decoy_read(d: dict[str, Any]) -> None:
        # Two inputs: pinned fixture has matching hash (never read), decoy has different hash (read) -> must reject!
        d["cases"][6]["input_files_sha256"] = {
            "cases/case_07/legacy_1_0_0.json": ext_compat_neg_sha,
            "cases/case_07/decoy.json": "e" * 64,
        }
        d["cases"][6]["tool_trace"] = [
            {"seq": 1, "tool": "read", "status": "completed", "input": "cases/case_07/decoy.json"}
        ]

    add_mut(
        "M19_compat_neg_two_inputs_decoy_read",
        "COMPAT_NEG_NOT_READ",
        mut_compat_neg_two_inputs_decoy_read,
    )

    for name, mutated, want in mutations:
        errs = verify_receipt(
            mutated,
            schema_validator,
            fixtures_dir,
            skill_file,
            expected_artifact_sha256=ext_artifact_sha,
            expected_compat_neg_sha256=ext_compat_neg_sha,
        )
        if not any(want in e for e in errs):
            print(f"SELF_TEST_FAIL: mutation {name} was not rejected with '{want}' (got {errs})", file=sys.stderr)
            return 1

    print(
        f"SELF_TEST_PASS (2/2 positive controls, {len(mutations)}/{len(mutations)} negative mutations rejected)"
    )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Structural pre-check verifier for Phase 1 Coding Agent E2E receipts.")
    parser.add_argument("--schema", required=True, type=Path, help="Path to jstack-report-v1.1.json")
    parser.add_argument("--fixtures-dir", required=True, type=Path, help="Path to fixtures/jstack")
    parser.add_argument("--skill-file", required=True, type=Path, help="Path to skill/SKILL.md")
    parser.add_argument("--receipt", type=Path, help="Path to live E2E receipt JSON to verify")
    parser.add_argument("--expected-sha", type=str, default=None, help="Optional expected 40-char repo SHA")
    parser.add_argument(
        "--expected-artifact-sha256",
        type=str,
        default=None,
        help="External expected 64-char SHA-256 of built CLI artifact (or use --artifact-file)",
    )
    parser.add_argument("--artifact-file", type=Path, default=None, help="Path to built CLI artifact to hash externally")
    parser.add_argument(
        "--expected-compat-neg-sha256",
        type=str,
        default=None,
        help="External expected 64-char SHA-256 of Compat Neg fixture (or use --compat-neg-file)",
    )
    parser.add_argument(
        "--compat-neg-file", type=Path, default=None, help="Path to frozen Compat Neg JSON fixture to hash externally"
    )
    parser.add_argument(
        "--self-test", action="store_true", help="Run verifier 2 positive controls + 19 negative mutation tests"
    )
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

    expected_art = sha256_file(args.artifact_file) if args.artifact_file else args.expected_artifact_sha256
    expected_neg = sha256_file(args.compat_neg_file) if args.compat_neg_file else args.expected_compat_neg_sha256

    receipt = json.loads(args.receipt.read_text(encoding="utf-8"))
    errors = verify_receipt(
        receipt,
        validator,
        args.fixtures_dir,
        args.skill_file,
        expected_sha=args.expected_sha,
        expected_artifact_sha256=expected_art,
        expected_compat_neg_sha256=expected_neg,
    )
    if errors:
        print(f"RECEIPT_REJECTED ({len(errors)} issues):")
        for err in errors:
            print(f"  - {err}")
        return 1
    print(
        f"RECEIPT_PRECHECK_PASSED: {args.receipt} ({len(REQUIRED_CASES)}/7 cases passed structural pre-check; "
        "independent semantic review still required)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
