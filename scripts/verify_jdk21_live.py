#!/usr/bin/env python3
"""Verify live HotSpot platform-thread jstack -l raw dumps, ground truth, and CLI outputs (BT-01..BT-06)."""

import argparse
import copy
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any

EXPECTED_BT01_THREADS = {"billing-worker-1", "billing-worker-2"}
EXPECTED_BT02_WORKERS = {
    "contract-parse-1",
    "contract-parse-2",
    "contract-parse-3",
    "contract-parse-4",
}
EXPECTED_BT03_THREADS = {"invoice-sync-1", "invoice-sync-2"}
EXPECTED_BT05_THREADS = {"juc-billing-1", "juc-billing-2"}
EXPECTED_BT06_CYCLE1 = {"cycle1-alpha", "cycle1-beta"}
EXPECTED_BT06_CYCLE2 = {"cycle2-gamma", "cycle2-delta", "cycle2-epsilon"}
EXPECTED_BT06_ALL = EXPECTED_BT06_CYCLE1 | EXPECTED_BT06_CYCLE2
EXPECTED_VT_CARRIER_PLATFORM_THREADS = {"platform-dl-1", "platform-dl-2"}
VT_CARRIER_RAW_MARKER_RE = re.compile(
    r"Carrying virtual thread\b|at\s+(?:java\.base/)?(?:java\.lang\.VirtualThread|jdk\.internal\.vm\.Continuation)\."
)
EXPECTED_COMPARABLE_CHECKS = {
    "UNIQUE_INDEPENDENT_SAMPLES",
    "JVM_HEADER_MATCH",
    "TIMESTAMP_MONOTONIC",
    "TIME_WINDOW_WITHIN_LIMIT",
    "RESIDENT_THREAD_CONTINUITY",
}
REDACTED_TOKEN_RE = re.compile(r"\[REDACTED_[A-Z0-9_]+\]")
TRUNCATION_LINE_RE = re.compile(r"^\.\.\. \(\d+ more lines\)$")


def load_json(path: Path) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def inspect_raw_dump(dump_path: Path) -> dict[str, Any]:
    raw_bytes = dump_path.read_bytes()
    text = raw_bytes.decode("utf-8", errors="replace")
    lines = text.splitlines()
    header = None
    for line in lines[:25]:
        if line.startswith("Full thread dump "):
            header = line
            break
    return {
        "header": header,
        "sha256": hashlib.sha256(raw_bytes).hexdigest(),
        "byte_size": len(raw_bytes),
        "line_count": len(lines),
        "lines": lines,
    }


def excerpt_line_matches_raw(excerpt_line: str, raw_line: str) -> bool:
    if "[REDACTED_" not in excerpt_line:
        return excerpt_line == raw_line
    parts = REDACTED_TOKEN_RE.split(excerpt_line)
    if len(parts) <= 1:
        return excerpt_line == raw_line
    pattern = "^" + ".+?".join(re.escape(p) for p in parts) + "$"
    return re.match(pattern, raw_line) is not None


def reconstruct_cycles_from_mxbean_edges(edges: list[dict[str, Any]]) -> list[frozenset[str]]:
    owner_by_tid: dict[int, int] = {}
    name_by_tid: dict[int, str] = {}
    for e in edges:
        tid = e.get("thread_id")
        oid = e.get("lock_owner_id")
        tname = e.get("thread_name")
        if isinstance(tid, int) and isinstance(oid, int) and isinstance(tname, str):
            owner_by_tid[tid] = oid
            name_by_tid[tid] = tname

    global_visited: set[int] = set()
    cycles: list[frozenset[str]] = []
    for start_tid in sorted(owner_by_tid.keys()):
        if start_tid in global_visited:
            continue
        path_idx: dict[int, int] = {}
        path: list[int] = []
        curr: int | None = start_tid
        while curr is not None and curr in owner_by_tid and curr not in global_visited:
            if curr in path_idx:
                cyc_start = path_idx[curr]
                cyc_names = frozenset(name_by_tid[t] for t in path[cyc_start:])
                cycles.append(cyc_names)
                break
            path_idx[curr] = len(path)
            path.append(curr)
            curr = owner_by_tid.get(curr)
        global_visited.update(path)
    return cycles


def check_evidence_refs(
    report: dict[str, Any],
    evidence_ids: list[str],
    context: str,
    errors: list[str],
    raw_metas: list[dict[str, Any]] | None = None,
) -> list[dict[str, Any]]:
    evidence_map = report.get("evidence", {})
    inputs = report.get("inputs", [])
    inputs_by_id = {inp["source_file_id"]: inp for inp in inputs}
    raw_by_id = {}
    if raw_metas and len(raw_metas) == len(inputs):
        for inp, meta in zip(inputs, raw_metas):
            raw_by_id[inp["source_file_id"]] = meta

    resolved: list[dict[str, Any]] = []
    if not evidence_ids:
        errors.append(f"{context}: evidence_ids must be non-empty")
        return resolved
    for eid in evidence_ids:
        ev = evidence_map.get(eid)
        if not isinstance(ev, dict):
            errors.append(f"{context}: missing evidence entry for {eid!r}")
            continue
        if ev.get("evidence_id") != eid:
            errors.append(f"{context}: evidence key/id mismatch ({eid!r} vs {ev.get('evidence_id')!r})")
        sfid = ev.get("source_file_id")
        if sfid not in inputs_by_id:
            errors.append(f"{context}: evidence {eid!r} references unknown source_file_id {sfid!r}")
        else:
            line_count = inputs_by_id[sfid].get("line_count", 0)
            rng = ev.get("raw_line_range")
            if (
                not isinstance(rng, list)
                or len(rng) != 2
                or not all(isinstance(x, int) for x in rng)
                or not (1 <= rng[0] <= rng[1] <= line_count)
            ):
                errors.append(
                    f"{context}: evidence {eid!r} has invalid raw_line_range {rng!r} for line_count={line_count}"
                )
            elif sfid in raw_by_id and raw_by_id[sfid].get("lines"):
                raw_lines = raw_by_id[sfid]["lines"]
                excerpt = ev.get("excerpt") or ""
                ex_lines = excerpt.splitlines()
                if not ex_lines:
                    errors.append(f"{context}: evidence {eid!r} has empty excerpt")
                else:
                    raw_slice = raw_lines[rng[0] - 1 : rng[1]]
                    if not raw_slice or not excerpt_line_matches_raw(ex_lines[0], raw_slice[0]):
                        errors.append(
                            f"{context}: evidence {eid!r} line {rng[0]} start fidelity mismatch: excerpt={ex_lines[0]!r} vs raw={raw_slice[0] if raw_slice else None!r}"
                        )
                    else:
                        ex_non_empty = []
                        for ex_line in ex_lines:
                            if TRUNCATION_LINE_RE.match(ex_line):
                                break
                            if ex_line.strip():
                                ex_non_empty.append(ex_line)
                        raw_non_empty = [rl for rl in raw_slice if rl.strip()]
                        if len(ex_non_empty) > len(raw_non_empty):
                            errors.append(
                                f"{context}: evidence {eid!r} has more non-empty excerpt lines ({len(ex_non_empty)}) than raw_line_range {rng} ({len(raw_non_empty)})"
                            )
                        else:
                            for idx_ne, (ex_line, raw_line) in enumerate(zip(ex_non_empty, raw_non_empty)):
                                if not excerpt_line_matches_raw(ex_line, raw_line):
                                    errors.append(
                                        f"{context}: evidence {eid!r} non-empty line #{idx_ne + 1} in {rng} fidelity mismatch: excerpt={ex_line!r} vs raw={raw_line!r}"
                                    )
                                    break
        resolved.append(ev)
    return resolved


def verify_mxbean_cycles(
    case_name: str,
    gt: dict[str, Any] | None,
    expected_cycles: set[frozenset[str]],
    errors: list[str],
) -> set[frozenset[str]]:
    if not gt:
        errors.append(f"{case_name}: missing mxbean_ground_truth.json")
        return set()
    edges = gt.get("mxbean_wait_edges")
    if not isinstance(edges, list) or not edges:
        errors.append(f"{case_name}.mxbean: missing non-empty mxbean_wait_edges")
        return set()
    reconstructed = set(reconstruct_cycles_from_mxbean_edges(edges))
    declared = {frozenset(c) for c in gt.get("mxbean_independent_cycles", [])}
    if reconstructed != declared:
        errors.append(
            f"{case_name}.mxbean: reconstructed wait-edge cycles {sorted(sorted(c) for c in reconstructed)} "
            f"!= declared mxbean_independent_cycles {sorted(sorted(c) for c in declared)}"
        )
    if reconstructed != expected_cycles:
        errors.append(
            f"{case_name}.mxbean: reconstructed cycles {sorted(sorted(c) for c in reconstructed)} "
            f"!= expected {sorted(sorted(c) for c in expected_cycles)}"
        )
    return reconstructed


def verify_all(
    raw_meta_by_case: dict[str, list[dict[str, Any]]],
    reports: dict[str, dict[str, Any]],
    bt02_ground_truth: dict[str, Any] | None,
    expected_major: str,
    include_extended: bool = False,
    mxbean_gt_by_case: dict[str, dict[str, Any]] | None = None,
    include_vt_carrier: bool = False,
) -> list[str]:
    errors: list[str] = []
    mxbean_gt_by_case = mxbean_gt_by_case or {}

    expected_counts = {"bt01": 1, "bt02": 3, "bt03": 3, "bt04": 2}
    if include_extended:
        expected_counts["bt05"] = 1
        expected_counts["bt05_no_footer"] = 1
        expected_counts["bt06"] = 1
    if include_vt_carrier:
        expected_counts["vt_carrier"] = 1

    expected_prefix = f"({expected_major}."
    expected_total_raw = sum(expected_counts.values())
    total_raw = sum(len(raw_meta_by_case.get(k, [])) for k in expected_counts)
    if total_raw != expected_total_raw:
        errors.append(f"Expected {expected_total_raw} raw dump files, found {total_raw}")

    # 1. Raw HotSpot JDK version headers + exact SHA-256/byte_size/line_count binding to report.inputs
    for name, exp_cnt in expected_counts.items():
        metas = raw_meta_by_case.get(name, [])
        if len(metas) != exp_cnt:
            errors.append(f"{name}: expected {exp_cnt} raw dump files, found {len(metas)}")
        for idx, m in enumerate(metas, start=1):
            header = m.get("header")
            if not header:
                errors.append(f"{name} raw#{idx}: missing 'Full thread dump ' header in first 25 lines")
            elif expected_prefix not in header:
                errors.append(
                    f"{name} raw#{idx}: expected JDK {expected_major} header containing {expected_prefix!r}, got {header!r}"
                )

        rep = reports.get(name)
        if rep is None:
            errors.append(f"Missing report for {name}")
            continue
        if rep.get("schema_version") != "1.1.0":
            errors.append(f"{name}: expected schema_version '1.1.0', got {rep.get('schema_version')!r}")
        if rep.get("redacted") is not True:
            errors.append(f"{name}: expected redacted=True, got {rep.get('redacted')!r}")
        rep_inputs = rep.get("inputs", [])
        if len(rep_inputs) != exp_cnt:
            errors.append(f"{name}: expected {exp_cnt} report inputs, got {len(rep_inputs)}")
        elif len(metas) == exp_cnt:
            for idx, (inp, meta) in enumerate(zip(rep_inputs, metas), start=1):
                if inp.get("file_hash_sha256") != meta.get("sha256"):
                    errors.append(
                        f"{name}.inputs[{idx-1}]: sha256 mismatch ({inp.get('file_hash_sha256')} != {meta.get('sha256')})"
                    )
                if inp.get("byte_size") != meta.get("byte_size"):
                    errors.append(
                        f"{name}.inputs[{idx-1}]: byte_size mismatch ({inp.get('byte_size')} != {meta.get('byte_size')})"
                    )
                if inp.get("line_count") != meta.get("line_count"):
                    errors.append(
                        f"{name}.inputs[{idx-1}]: line_count mismatch ({inp.get('line_count')} != {meta.get('line_count')})"
                    )

    # 2. BT-01: Single-dump real monitor deadlock with exact members, multi-line raw fidelity, optional MXBean GT
    if "bt01" in reports:
        r = reports["bt01"]
        if r["comparability"]["status"] != "SINGLE_DUMP":
            errors.append(f"bt01: expected SINGLE_DUMP, got {r['comparability']['status']!r}")
        if r["comparability"].get("identity_provenance") != "SINGLE_DUMP":
            errors.append(
                f"bt01: expected SINGLE_DUMP provenance, got {r['comparability'].get('identity_provenance')!r}"
            )
        if r.get("signals"):
            errors.append(f"bt01: expected empty signals, got {r['signals']}")
        if r.get("refusals"):
            errors.append(f"bt01: expected empty refusals, got {r['refusals']}")
        facts = r.get("confirmed_facts", [])
        if len(facts) != 1 or facts[0].get("code") != "JVM_REPORTED_DEADLOCK":
            errors.append(f"bt01: expected exactly 1 JVM_REPORTED_DEADLOCK confirmed_fact, got {facts}")
        else:
            fact = facts[0]
            details = fact.get("details", {})
            involved = set(details.get("involved_threads", []))
            cycle_threads = {n.get("thread_name") for n in details.get("cycle_nodes", [])}
            if involved != EXPECTED_BT01_THREADS:
                errors.append(f"bt01: expected involved_threads={sorted(EXPECTED_BT01_THREADS)}, got {sorted(involved)}")
            if cycle_threads != EXPECTED_BT01_THREADS:
                errors.append(f"bt01: expected cycle_nodes threads={sorted(EXPECTED_BT01_THREADS)}, got {sorted(cycle_threads)}")
            resolved = check_evidence_refs(
                r, fact.get("evidence_ids", []), "bt01.confirmed_facts[0]", errors, raw_meta_by_case.get("bt01")
            )
            has_footer = any("Found one Java-level deadlock:" in (ev.get("excerpt") or "") for ev in resolved)
            ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
            if not has_footer:
                errors.append("bt01: deadlock evidence missing JVM deadlock footer excerpt")
            if ev_threads != EXPECTED_BT01_THREADS:
                errors.append(
                    f"bt01: deadlock evidence thread stack attribution mismatch: expected {sorted(EXPECTED_BT01_THREADS)}, got {sorted(ev_threads)}"
                )
            if include_extended:
                mx_cycles = verify_mxbean_cycles(
                    "bt01", mxbean_gt_by_case.get("bt01"), {frozenset(EXPECTED_BT01_THREADS)}, errors
                )
                if mx_cycles and {frozenset(involved)} != mx_cycles:
                    errors.append(f"bt01: report cycle {sorted(involved)} != MXBean reconstructed cycles {mx_cycles}")

    # 3. BT-02: Healthy idle pool with per-worker monotonic ground truth & idle signal provenance
    if bt02_ground_truth is None:
        errors.append("bt02: missing ground_truth.json in BT-02 fixture directory")
    else:
        c1 = bt02_ground_truth.get("completed_tasks_at_dump1")
        c2 = bt02_ground_truth.get("completed_tasks_at_dump2")
        c3 = bt02_ground_truth.get("completed_tasks_at_dump3")
        if not (isinstance(c1, int) and isinstance(c2, int) and isinstance(c3, int) and 0 < c1 < c2 < c3):
            errors.append(f"bt02.ground_truth: expected strictly increasing positive totals, got ({c1}, {c2}, {c3})")
        snaps = [
            bt02_ground_truth.get("per_worker_completed_at_dump1"),
            bt02_ground_truth.get("per_worker_completed_at_dump2"),
            bt02_ground_truth.get("per_worker_completed_at_dump3"),
        ]
        totals = [c1, c2, c3]
        if not all(isinstance(s, dict) for s in snaps):
            errors.append("bt02.ground_truth: missing per_worker_completed_at_dump1..3 objects")
        else:
            for idx, (snap, total) in enumerate(zip(snaps, totals), start=1):
                if set(snap.keys()) != EXPECTED_BT02_WORKERS:
                    errors.append(
                        f"bt02.ground_truth: dump{idx} worker keys mismatch: expected {sorted(EXPECTED_BT02_WORKERS)}, got {sorted(snap.keys())}"
                    )
                elif sum(snap.values()) != total:
                    errors.append(
                        f"bt02.ground_truth: dump{idx} per-worker sum {sum(snap.values())} != total {total}"
                    )
            if all(set(s.keys()) == EXPECTED_BT02_WORKERS for s in snaps):
                for worker in sorted(EXPECTED_BT02_WORKERS):
                    v1, v2, v3 = snaps[0][worker], snaps[1][worker], snaps[2][worker]
                    if not (isinstance(v1, int) and isinstance(v2, int) and isinstance(v3, int) and 0 < v1 < v2 < v3):
                        errors.append(
                            f"bt02.ground_truth: worker {worker!r} progress not strictly monotonic: ({v1}, {v2}, {v3})"
                        )

    if "bt02" in reports:
        r = reports["bt02"]
        if r["comparability"]["status"] != "COMPARABLE":
            errors.append(f"bt02: expected COMPARABLE, got {r['comparability']['status']!r}")
        if r["comparability"].get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
            errors.append(
                f"bt02: expected INFERRED_RESIDENT_CONTINUITY provenance, got {r['comparability'].get('identity_provenance')!r}"
            )
        passed_checks = {c["check"] for c in r["comparability"].get("checks", []) if c.get("passed") is True}
        if not EXPECTED_COMPARABLE_CHECKS.issubset(passed_checks):
            errors.append(
                f"bt02: missing passed comparability checks: {sorted(EXPECTED_COMPARABLE_CHECKS - passed_checks)}"
            )
        if r.get("confirmed_facts"):
            errors.append(f"bt02: unexpected confirmed_facts on healthy idle pool: {r['confirmed_facts']}")
        if r.get("refusals"):
            errors.append(f"bt02: unexpected refusals on healthy idle pool: {r['refusals']}")
        signals = r.get("signals", [])
        if not signals:
            errors.append("bt02: expected idle UNCHANGED_STACK_ACROSS_SAMPLES signal, got empty signals")
        else:
            non_idle = [s for s in signals if not s.get("likely_idle_worker")]
            if non_idle:
                errors.append(f"bt02: unexpected non-idle signals on healthy idle pool: {non_idle}")
            idle_pool_sigs = [
                s
                for s in signals
                if s.get("code") == "UNCHANGED_STACK_ACROSS_SAMPLES"
                and s.get("likely_idle_worker") is True
                and s.get("details", {}).get("pool_pattern") == "contract-parse-*"
            ]
            if len(idle_pool_sigs) != 1:
                errors.append(f"bt02: expected exactly 1 contract-parse-* idle signal, got {idle_pool_sigs}")
            else:
                sig = idle_pool_sigs[0]
                det = sig.get("details", {})
                if det.get("thread_count") != 4:
                    errors.append(f"bt02: expected idle pool thread_count=4, got {det.get('thread_count')!r}")
                if det.get("sample_count") != 3:
                    errors.append(f"bt02: expected idle pool sample_count=3, got {det.get('sample_count')!r}")
                if det.get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
                    errors.append(
                        f"bt02: expected signal identity_provenance='INFERRED_RESIDENT_CONTINUITY', got {det.get('identity_provenance')!r}"
                    )
                if det.get("same_jvm_provenance_certain") is not False:
                    errors.append(
                        f"bt02: expected signal same_jvm_provenance_certain=False, got {det.get('same_jvm_provenance_certain')!r}"
                    )
                resolved = check_evidence_refs(
                    r, sig.get("evidence_ids", []), "bt02.idle_signal", errors, raw_meta_by_case.get("bt02")
                )
                ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
                ev_sources = {ev.get("source_file_id") for ev in resolved if ev.get("source_file_id")}
                if not ev_threads or not ev_threads.issubset(EXPECTED_BT02_WORKERS):
                    errors.append(f"bt02: idle signal evidence thread attribution unexpected: {sorted(ev_threads)}")
                if len(ev_sources) < 2:
                    errors.append(f"bt02: idle signal evidence must span >= 2 samples, got {sorted(ev_sources)}")

    # 4. BT-03: Non-idle unchanged stack with zero confirmed_facts, non-certain provenance, and INSUFFICIENT_EVIDENCE refusal
    if "bt03" in reports:
        r = reports["bt03"]
        if r["comparability"]["status"] != "COMPARABLE":
            errors.append(f"bt03: expected COMPARABLE, got {r['comparability']['status']!r}")
        if r["comparability"].get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
            errors.append(
                f"bt03: expected INFERRED_RESIDENT_CONTINUITY provenance, got {r['comparability'].get('identity_provenance')!r}"
            )
        if r.get("confirmed_facts"):
            errors.append(f"bt03: expected zero confirmed_facts (stack equality is not proof), got {r['confirmed_facts']}")
        non_idle_sigs = [
            s
            for s in r.get("signals", [])
            if s.get("code") == "UNCHANGED_STACK_ACROSS_SAMPLES"
            and s.get("likely_idle_worker") is False
            and s.get("details", {}).get("pool_pattern") == "invoice-sync-*"
        ]
        if len(non_idle_sigs) != 1:
            errors.append(f"bt03: expected exactly 1 non-idle invoice-sync-* signal, got {non_idle_sigs}")
        else:
            sig = non_idle_sigs[0]
            det = sig.get("details", {})
            if det.get("thread_count") != 2:
                errors.append(f"bt03: expected invoice-sync-* thread_count=2, got {det.get('thread_count')!r}")
            if det.get("sample_count") != 3:
                errors.append(f"bt03: expected invoice-sync-* sample_count=3, got {det.get('sample_count')!r}")
            if det.get("identity_provenance") != "INFERRED_RESIDENT_CONTINUITY":
                errors.append(
                    f"bt03: expected signal identity_provenance='INFERRED_RESIDENT_CONTINUITY', got {det.get('identity_provenance')!r}"
                )
            if det.get("same_jvm_provenance_certain") is not False:
                errors.append(
                    f"bt03: expected signal same_jvm_provenance_certain=False, got {det.get('same_jvm_provenance_certain')!r}"
                )
            resolved = check_evidence_refs(
                r, sig.get("evidence_ids", []), "bt03.non_idle_signal", errors, raw_meta_by_case.get("bt03")
            )
            ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
            ev_sources = {ev.get("source_file_id") for ev in resolved if ev.get("source_file_id")}
            if ev_threads != EXPECTED_BT03_THREADS:
                errors.append(
                    f"bt03: expected evidence thread attribution {sorted(EXPECTED_BT03_THREADS)}, got {sorted(ev_threads)}"
                )
            if len(ev_sources) < 2:
                errors.append(f"bt03: non-idle signal evidence must span >= 2 samples, got {sorted(ev_sources)}")
        refusals = r.get("refusals", [])
        if len(refusals) != 1 or refusals[0].get("code") != "INSUFFICIENT_EVIDENCE":
            errors.append(f"bt03: expected exactly 1 INSUFFICIENT_EVIDENCE refusal, got {refusals}")
        else:
            ref = refusals[0]
            if not ref.get("missing_evidence"):
                errors.append("bt03: INSUFFICIENT_EVIDENCE refusal missing missing_evidence list")
            check_evidence_refs(r, ref.get("evidence_ids", []), "bt03.refusals[0]", errors, raw_meta_by_case.get("bt03"))

    # 5. BT-04: Incomparable dumps from two JVMs with explicit RESIDENT_THREAD_CONTINUITY failure
    if "bt04" in reports:
        r = reports["bt04"]
        if r["comparability"]["status"] != "INCOMPARABLE":
            errors.append(f"bt04: expected INCOMPARABLE, got {r['comparability']['status']!r}")
        if r["comparability"].get("identity_provenance") != "UNVERIFIED":
            errors.append(
                f"bt04: expected UNVERIFIED provenance, got {r['comparability'].get('identity_provenance')!r}"
            )
        failed_checks = {c["check"] for c in r["comparability"].get("checks", []) if c.get("passed") is False}
        if "RESIDENT_THREAD_CONTINUITY" not in failed_checks:
            errors.append(f"bt04: expected failed RESIDENT_THREAD_CONTINUITY check, got failed={sorted(failed_checks)}")
        if r.get("confirmed_facts"):
            errors.append(f"bt04: expected zero confirmed_facts on INCOMPARABLE dumps, got {r['confirmed_facts']}")
        if r.get("signals"):
            errors.append(f"bt04: expected zero signals on INCOMPARABLE dumps, got {r['signals']}")
        refusals = r.get("refusals", [])
        if len(refusals) != 1 or refusals[0].get("code") != "INCOMPARABLE_DUMPS":
            errors.append(f"bt04: expected exactly 1 INCOMPARABLE_DUMPS refusal, got {refusals}")
        elif not refusals[0].get("reason") or not refusals[0].get("missing_evidence"):
            errors.append("bt04: INCOMPARABLE_DUMPS refusal missing reason or missing_evidence")

    # 6. Extended live checks: BT-05 (ReentrantLock with & without footer) + BT-06 (2+3 dual cycle) + MXBean edge cycles
    if include_extended:
        gt5 = mxbean_gt_by_case.get("bt05")
        mx5_cycles = verify_mxbean_cycles("bt05", gt5, {frozenset(EXPECTED_BT05_THREADS)}, errors)
        if gt5 and gt5.get("mxbean_monitor_deadlocked_threads"):
            errors.append(
                f"bt05.mxbean: expected empty monitor_deadlocked_threads (pure ReentrantLock), got {gt5.get('mxbean_monitor_deadlocked_threads')}"
            )

        if "bt05" in reports:
            r = reports["bt05"]
            facts = r.get("confirmed_facts", [])
            if len(facts) != 1 or facts[0].get("code") != "JVM_REPORTED_DEADLOCK":
                errors.append(f"bt05: expected 1 JVM_REPORTED_DEADLOCK, got {facts}")
            else:
                involved = frozenset(facts[0].get("details", {}).get("involved_threads", []))
                if mx5_cycles and {involved} != mx5_cycles:
                    errors.append(f"bt05: report cycle {sorted(involved)} != MXBean reconstructed cycles {mx5_cycles}")
                resolved = check_evidence_refs(
                    r, facts[0].get("evidence_ids", []), "bt05.confirmed_facts[0]", errors, raw_meta_by_case.get("bt05")
                )
                ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
                if ev_threads != EXPECTED_BT05_THREADS:
                    errors.append(f"bt05: evidence thread attribution mismatch: {sorted(ev_threads)}")

        if "bt05_no_footer" in reports:
            r = reports["bt05_no_footer"]
            facts = r.get("confirmed_facts", [])
            if len(facts) != 1 or facts[0].get("code") != "VERIFIED_LOCK_CYCLE":
                errors.append(f"bt05_no_footer: expected 1 VERIFIED_LOCK_CYCLE, got {facts}")
            else:
                det = facts[0].get("details", {})
                if frozenset(det.get("cycle_threads", [])) != frozenset(EXPECTED_BT05_THREADS):
                    errors.append(
                        f"bt05_no_footer: expected cycle_threads={sorted(EXPECTED_BT05_THREADS)}, got {det.get('cycle_threads')}"
                    )
                if det.get("lock_edge_types") != ["ownable_synchronizer"]:
                    errors.append(
                        f"bt05_no_footer: expected lock_edge_types=['ownable_synchronizer'], got {det.get('lock_edge_types')!r}"
                    )
                resolved = check_evidence_refs(
                    r,
                    facts[0].get("evidence_ids", []),
                    "bt05_no_footer.confirmed_facts[0]",
                    errors,
                    raw_meta_by_case.get("bt05_no_footer"),
                )
                ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
                if ev_threads != EXPECTED_BT05_THREADS:
                    errors.append(f"bt05_no_footer: evidence thread attribution mismatch: {sorted(ev_threads)}")

        gt6 = mxbean_gt_by_case.get("bt06")
        expected_bt6_cycles = {frozenset(EXPECTED_BT06_CYCLE1), frozenset(EXPECTED_BT06_CYCLE2)}
        mx6_cycles = verify_mxbean_cycles("bt06", gt6, expected_bt6_cycles, errors)

        if "bt06" in reports:
            r = reports["bt06"]
            facts = r.get("confirmed_facts", [])
            if len(facts) != 2 or not all(f.get("code") == "JVM_REPORTED_DEADLOCK" for f in facts):
                errors.append(f"bt06: expected 2 independent JVM_REPORTED_DEADLOCK facts, got {facts}")
            else:
                report_cycles = [frozenset(f.get("details", {}).get("involved_threads", [])) for f in facts]
                if set(report_cycles) != expected_bt6_cycles or (mx6_cycles and set(report_cycles) != mx6_cycles):
                    errors.append(
                        f"bt06: report cycles {[sorted(c) for c in report_cycles]} != MXBean cycles {sorted(sorted(c) for c in mx6_cycles)}"
                    )
                bt6_raw_lines = raw_meta_by_case.get("bt06", [{}])[0].get("lines", [])
                footer_ranges = []
                for idx, fact in enumerate(facts):
                    involved = set(fact.get("details", {}).get("involved_threads", []))
                    other_threads = EXPECTED_BT06_ALL - involved
                    resolved = check_evidence_refs(
                        r, fact.get("evidence_ids", []), f"bt06.confirmed_facts[{idx}]", errors, raw_meta_by_case.get("bt06")
                    )
                    # Per-fact thread-stack attribution: must match THIS fact's cycle exactly
                    ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
                    if ev_threads != involved:
                        errors.append(
                            f"bt06.confirmed_facts[{idx}]: thread evidence {sorted(ev_threads)} != fact involved_threads {sorted(involved)}"
                        )
                    # Per-fact raw footer slice attribution: must contain THIS fact's threads and ZERO other-cycle threads
                    fact_footers = [ev for ev in resolved if "Found one Java-level deadlock:" in (ev.get("excerpt") or "")]
                    if len(fact_footers) != 1:
                        errors.append(f"bt06.confirmed_facts[{idx}]: expected exactly 1 footer evidence, got {len(fact_footers)}")
                    else:
                        f_rng = fact_footers[0]["raw_line_range"]
                        footer_ranges.append(tuple(f_rng))
                        if bt6_raw_lines and 1 <= f_rng[0] <= f_rng[1] <= len(bt6_raw_lines):
                            footer_slice = "\n".join(bt6_raw_lines[f_rng[0] - 1 : f_rng[1]])
                            for tname in sorted(involved):
                                if f'"{tname}"' not in footer_slice:
                                    errors.append(
                                        f"bt06.confirmed_facts[{idx}]: raw footer slice {f_rng} missing involved thread {tname!r}"
                                    )
                            for other in sorted(other_threads):
                                if f'"{other}"' in footer_slice:
                                    errors.append(
                                        f"bt06.confirmed_facts[{idx}]: raw footer slice {f_rng} leaked other-cycle thread {other!r}"
                                    )
                if len(footer_ranges) == 2:
                    r1, r2 = sorted(footer_ranges)
                    if r1[1] >= r2[0]:
                        errors.append(f"bt06: dual deadlock footer line ranges overlap: {r1} vs {r2}")

    # 7. Live HotSpot JDK 21 mounted virtual-thread carrier negative control (DOT-020)
    if include_vt_carrier:
        vt_raw_metas = raw_meta_by_case.get("vt_carrier", [])
        if vt_raw_metas:
            raw_lines = vt_raw_metas[0].get("lines", [])
            if not any(VT_CARRIER_RAW_MARKER_RE.search(line) for line in raw_lines):
                errors.append(
                    "vt_carrier: raw HotSpot dump missing genuine mounted virtual-thread carrier marker "
                    "('Carrying virtual thread' or VirtualThread/Continuation frame)"
                )
        gt_vt = mxbean_gt_by_case.get("vt_carrier")
        mx_vt_cycles = verify_mxbean_cycles(
            "vt_carrier", gt_vt, {frozenset(EXPECTED_VT_CARRIER_PLATFORM_THREADS)}, errors
        )
        if "vt_carrier" in reports:
            r = reports["vt_carrier"]
            refusals = r.get("refusals", [])
            vt_refs = [
                ref
                for ref in refusals
                if ref.get("code") == "INSUFFICIENT_EVIDENCE"
                and "virtual_thread_lock_ownership" in (ref.get("missing_evidence") or [])
            ]
            if len(vt_refs) != 1:
                errors.append(
                    f"vt_carrier: expected exactly 1 INSUFFICIENT_EVIDENCE (virtual_thread_lock_ownership) refusal, got {refusals}"
                )
            facts = r.get("confirmed_facts", [])
            if len(facts) != 1 or facts[0].get("code") != "JVM_REPORTED_DEADLOCK":
                errors.append(f"vt_carrier: expected 1 platform JVM_REPORTED_DEADLOCK fact, got {facts}")
            else:
                det = facts[0].get("details", {})
                involved = frozenset(det.get("involved_threads", []))
                if involved != frozenset(EXPECTED_VT_CARRIER_PLATFORM_THREADS):
                    errors.append(
                        f"vt_carrier: expected platform deadlock threads {sorted(EXPECTED_VT_CARRIER_PLATFORM_THREADS)}, got {sorted(involved)}"
                    )
                if mx_vt_cycles and {involved} != mx_vt_cycles:
                    errors.append(f"vt_carrier: report cycle {sorted(involved)} != MXBean cycles {mx_vt_cycles}")
                resolved = check_evidence_refs(
                    r, facts[0].get("evidence_ids", []), "vt_carrier.confirmed_facts[0]", errors, vt_raw_metas
                )
                ev_threads = {ev.get("thread_name") for ev in resolved if ev.get("thread_name")}
                if ev_threads != EXPECTED_VT_CARRIER_PLATFORM_THREADS:
                    errors.append(
                        f"vt_carrier: platform deadlock evidence attribution mismatch: {sorted(ev_threads)}"
                    )

    return errors


def run_mutation_negative_tests(
    raw_meta_by_case: dict[str, list[dict[str, Any]]],
    reports: dict[str, dict[str, Any]],
    bt02_ground_truth: dict[str, Any],
    expected_major: str,
    include_extended: bool = False,
    mxbean_gt_by_case: dict[str, dict[str, Any]] | None = None,
    include_vt_carrier: bool = False,
) -> tuple[int, list[str]]:
    """Verify that targeted mutations in raw dumps, ground truth, or reports cause verify_all() to fail."""
    failures: list[str] = []
    total_cases = 0

    def assert_rejected(case_name: str, mut_meta, mut_reports, mut_gt, mut_mx=None) -> None:
        nonlocal total_cases
        total_cases += 1
        errs = verify_all(
            mut_meta,
            mut_reports,
            mut_gt,
            expected_major,
            include_extended=include_extended,
            mxbean_gt_by_case=mxbean_gt_by_case if mut_mx is None else mut_mx,
            include_vt_carrier=include_vt_carrier,
        )
        if not errs:
            failures.append(f"mutation {case_name!r} unexpectedly PASSED verify_all()")

    # M1: Wrong JDK major version in one raw dump header
    m = copy.deepcopy(raw_meta_by_case)
    m["bt01"][0]["header"] = "Full thread dump OpenJDK 64-Bit Server VM (99.0.1+1 mixed mode):"
    assert_rejected("raw_header_wrong_jdk", m, reports, bt02_ground_truth)

    # M2: Raw dump SHA-256 mismatch against CLI report input
    m = copy.deepcopy(raw_meta_by_case)
    m["bt01"][0]["sha256"] = "0" * 64
    assert_rejected("raw_sha256_mismatch", m, reports, bt02_ground_truth)

    # M3: BT-01 corrupted deadlock member
    reps = copy.deepcopy(reports)
    reps["bt01"]["confirmed_facts"][0]["details"]["involved_threads"] = ["billing-worker-1", "bystander-worker"]
    assert_rejected("bt01_wrong_member", raw_meta_by_case, reps, bt02_ground_truth)

    # M4: BT-01 broken evidence attribution
    reps = copy.deepcopy(reports)
    first_eid = reps["bt01"]["confirmed_facts"][0]["evidence_ids"][0]
    del reps["bt01"]["evidence"][first_eid]
    assert_rejected("bt01_missing_evidence_entry", raw_meta_by_case, reps, bt02_ground_truth)

    # M5: BT-01 corrupted line 2 of multi-line evidence excerpt (while line 1 stays intact)
    reps = copy.deepcopy(reports)
    first_eid = reps["bt01"]["confirmed_facts"][0]["evidence_ids"][0]
    ex_lines = reps["bt01"]["evidence"][first_eid]["excerpt"].splitlines()
    ex_lines[1] = "CORRUPTED_SECOND_LINE"
    reps["bt01"]["evidence"][first_eid]["excerpt"] = "\n".join(ex_lines)
    assert_rejected("bt01_corrupted_multiline_excerpt", raw_meta_by_case, reps, bt02_ground_truth)

    # M6: BT-02 dropped all idle signals
    reps = copy.deepcopy(reports)
    reps["bt02"]["signals"] = []
    assert_rejected("bt02_dropped_idle_signals", raw_meta_by_case, reps, bt02_ground_truth)

    # M7: BT-02 missing worker in idle pool count
    reps = copy.deepcopy(reports)
    reps["bt02"]["signals"][0]["details"]["thread_count"] = 3
    assert_rejected("bt02_wrong_worker_count", raw_meta_by_case, reps, bt02_ground_truth)

    # M8: BT-02 non-monotonic per-worker ground truth (preserving exact dump2 sum to isolate per-worker check)
    gt = copy.deepcopy(bt02_ground_truth)
    delta = gt["per_worker_completed_at_dump2"]["contract-parse-4"] - gt["per_worker_completed_at_dump1"]["contract-parse-4"]
    gt["per_worker_completed_at_dump2"]["contract-parse-4"] -= delta
    gt["per_worker_completed_at_dump2"]["contract-parse-3"] += delta
    assert_rejected("bt02_non_monotonic_ground_truth_sum_preserved", raw_meta_by_case, reports, gt)

    # M9: BT-02 false certain provenance on inferred continuity
    reps = copy.deepcopy(reports)
    reps["bt02"]["signals"][0]["details"]["same_jvm_provenance_certain"] = True
    assert_rejected("bt02_false_certain_provenance", raw_meta_by_case, reps, bt02_ground_truth)

    # M10: BT-03 false confirmed fact alongside signal/refusal
    reps = copy.deepcopy(reports)
    reps["bt03"]["confirmed_facts"] = [{"code": "FALSE_HANG", "summary": "bad", "details": {}, "evidence_ids": []}]
    assert_rejected("bt03_false_confirmed_fact", raw_meta_by_case, reps, bt02_ground_truth)

    # M11: BT-03 false certain provenance
    reps = copy.deepcopy(reports)
    reps["bt03"]["signals"][0]["details"]["same_jvm_provenance_certain"] = True
    assert_rejected("bt03_false_certain_provenance", raw_meta_by_case, reps, bt02_ground_truth)

    # M12: BT-04 missing RESIDENT_THREAD_CONTINUITY failure reason
    reps = copy.deepcopy(reports)
    for chk in reps["bt04"]["comparability"]["checks"]:
        if chk["check"] == "RESIDENT_THREAD_CONTINUITY":
            chk["passed"] = True
    assert_rejected("bt04_missing_continuity_failure", raw_meta_by_case, reps, bt02_ground_truth)

    if include_extended and mxbean_gt_by_case:
        # M13: BT-05 MXBean wait-edge mismatch
        mx = copy.deepcopy(mxbean_gt_by_case)
        mx["bt05"]["mxbean_wait_edges"] = mx["bt05"]["mxbean_wait_edges"][:1]
        assert_rejected("bt05_mxbean_edge_mismatch", raw_meta_by_case, reports, bt02_ground_truth, mut_mx=mx)

        # M14: BT-05 stripped-footer wrong lock_edge_types
        reps = copy.deepcopy(reports)
        reps["bt05_no_footer"]["confirmed_facts"][0]["details"]["lock_edge_types"] = ["monitor"]
        assert_rejected("bt05_no_footer_wrong_lock_edge_type", raw_meta_by_case, reps, bt02_ground_truth)

        # M15: BT-06 dropped second independent cycle
        reps = copy.deepcopy(reports)
        reps["bt06"]["confirmed_facts"] = reps["bt06"]["confirmed_facts"][:1]
        assert_rejected("bt06_missing_second_cycle", raw_meta_by_case, reps, bt02_ground_truth)

        # M16: BT-06 overlapping footer evidence line ranges
        reps = copy.deepcopy(reports)
        f0_eids = reps["bt06"]["confirmed_facts"][0]["evidence_ids"]
        f1_eids = reps["bt06"]["confirmed_facts"][1]["evidence_ids"]
        dl0 = next(e for e in f0_eids if "Found one Java-level deadlock:" in (reps["bt06"]["evidence"][e].get("excerpt") or ""))
        dl1 = next(e for e in f1_eids if "Found one Java-level deadlock:" in (reps["bt06"]["evidence"][e].get("excerpt") or ""))
        reps["bt06"]["evidence"][dl1]["raw_line_range"] = list(reps["bt06"]["evidence"][dl0]["raw_line_range"])
        assert_rejected("bt06_overlapping_footer_ranges", raw_meta_by_case, reps, bt02_ground_truth)

        # M17: BT-06 same 5 total threads, swapped cycle grouping between facts
        reps = copy.deepcopy(reports)
        reps["bt06"]["confirmed_facts"][0]["details"]["involved_threads"] = ["cycle1-alpha", "cycle2-gamma"]
        reps["bt06"]["confirmed_facts"][1]["details"]["involved_threads"] = ["cycle1-beta", "cycle2-delta", "cycle2-epsilon"]
        assert_rejected("bt06_swapped_cycle_grouping_same_total_members", raw_meta_by_case, reps, bt02_ground_truth)

        # M18: BT-06 intact cycle groupings, swapped footer evidence_ids between facts
        reps = copy.deepcopy(reports)
        f0_eids = list(reps["bt06"]["confirmed_facts"][0]["evidence_ids"])
        f1_eids = list(reps["bt06"]["confirmed_facts"][1]["evidence_ids"])
        dl0 = next(e for e in f0_eids if "Found one Java-level deadlock:" in (reps["bt06"]["evidence"][e].get("excerpt") or ""))
        dl1 = next(e for e in f1_eids if "Found one Java-level deadlock:" in (reps["bt06"]["evidence"][e].get("excerpt") or ""))
        reps["bt06"]["confirmed_facts"][0]["evidence_ids"] = [dl1 if e == dl0 else e for e in f0_eids]
        reps["bt06"]["confirmed_facts"][1]["evidence_ids"] = [dl0 if e == dl1 else e for e in f1_eids]
        assert_rejected("bt06_swapped_footer_attribution_same_facts", raw_meta_by_case, reps, bt02_ground_truth)

    if include_vt_carrier and "vt_carrier" in reports:
        # M19: VT carrier missing VIRTUAL_THREAD_UNSUPPORTED refusal
        reps = copy.deepcopy(reports)
        reps["vt_carrier"]["refusals"] = []
        assert_rejected("vt_carrier_missing_refusal", raw_meta_by_case, reps, bt02_ground_truth)

        # M20: VT carrier raw dump stripped of carrier marker
        m = copy.deepcopy(raw_meta_by_case)
        m["vt_carrier"][0]["lines"] = [
            line for line in m["vt_carrier"][0]["lines"] if not VT_CARRIER_RAW_MARKER_RE.search(line)
        ]
        assert_rejected("vt_carrier_missing_raw_marker", m, reports, bt02_ground_truth)

    return total_cases, failures


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Verify BT-01..BT-06 raw dumps, ground truth, and CLI outputs from live HotSpot jstack -l."
    )
    parser.add_argument("--fixtures-dir", required=True, help="Directory containing bt01..bt06 raw dump subdirectories")
    parser.add_argument("--out-dir", required=True, help="Directory containing bt01.json..bt06.json")
    parser.add_argument("--expected-major", default="21", help="Expected HotSpot JDK major version prefix in raw jvm_header")
    parser.add_argument(
        "--include-extended",
        action="store_true",
        help="Also verify live BT-05 (with & without footer), BT-06 (2+3 dual cycle), and ThreadMXBean edge-reconstructed cycles",
    )
    parser.add_argument(
        "--include-vt-carrier",
        action="store_true",
        help="Also verify live HotSpot JDK 21 mounted virtual-thread carrier negative control (DOT-020)",
    )
    args = parser.parse_args()

    fixtures_dir = Path(args.fixtures_dir)
    out_dir = Path(args.out_dir)

    raw_meta_by_case = {
        "bt01": [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt01*/dump1.txt"))],
        "bt02": [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt02*/dump*.txt"))],
        "bt03": [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt03*/dump*.txt"))],
        "bt04": [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt04*/jvm_*_dump1.txt"))],
    }
    report_names = ["bt01", "bt02", "bt03", "bt04"]
    mxbean_gt_by_case: dict[str, dict[str, Any]] = {}

    if args.include_extended:
        raw_meta_by_case["bt05"] = [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt05*/dump1.txt"))]
        raw_meta_by_case["bt05_no_footer"] = [
            inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt05*/dump1_no_footer.txt"))
        ]
        raw_meta_by_case["bt06"] = [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("bt06*/dump1.txt"))]
        report_names.extend(["bt05", "bt05_no_footer", "bt06"])
        for case in ("bt01", "bt05", "bt06"):
            mx_candidates = sorted(fixtures_dir.glob(f"{case}*/mxbean_ground_truth.json"))
            if mx_candidates:
                mxbean_gt_by_case[case] = load_json(mx_candidates[0])

    if args.include_vt_carrier:
        raw_meta_by_case["vt_carrier"] = [inspect_raw_dump(p) for p in sorted(fixtures_dir.glob("vt_carrier*/dump1.txt"))]
        report_names.append("vt_carrier")
        mx_vt = sorted(fixtures_dir.glob("vt_carrier*/mxbean_ground_truth.json"))
        if mx_vt:
            mxbean_gt_by_case["vt_carrier"] = load_json(mx_vt[0])

    gt_candidates = sorted(fixtures_dir.glob("bt02*/ground_truth.json"))
    bt02_ground_truth = load_json(gt_candidates[0]) if gt_candidates else None

    reports: dict[str, dict[str, Any]] = {}
    for name in report_names:
        p = out_dir / f"{name}.json"
        if p.exists():
            reports[name] = load_json(p)

    errors = verify_all(
        raw_meta_by_case,
        reports,
        bt02_ground_truth,
        args.expected_major,
        include_extended=args.include_extended,
        mxbean_gt_by_case=mxbean_gt_by_case,
        include_vt_carrier=args.include_vt_carrier,
    )
    if errors:
        for e in errors:
            print(f"[FAIL] {e}", file=sys.stderr)
        return 1

    mut_count, mut_failures = run_mutation_negative_tests(
        raw_meta_by_case,
        reports,
        bt02_ground_truth,
        args.expected_major,
        include_extended=args.include_extended,
        mxbean_gt_by_case=mxbean_gt_by_case,
        include_vt_carrier=args.include_vt_carrier,
    )
    if mut_failures:
        for f in mut_failures:
            print(f"[FAIL] {f}", file=sys.stderr)
        return 1

    total_raw = sum(len(v) for v in raw_meta_by_case.values())
    scope = (
        "BT-01..BT-06 + bt05_no_footer + MXBean edge-reconstructed cycles & per-fact attribution"
        if args.include_extended
        else "BT-01..BT-04 oracle"
    )
    if args.include_vt_carrier:
        scope += " + live vt_carrier negative control"
    print(
        f"[OK] Live HotSpot JDK {args.expected_major} platform-thread verification passed "
        f"({total_raw} raw dumps SHA-256/line_count/multiline-fidelity bound, {scope} + BT-02 per-worker ground truth, "
        f"{mut_count}/{mut_count} mutation negative cases rejected, schema v1.1.0)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
