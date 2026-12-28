#!/usr/bin/env python3
"""
Reproducible side-by-side baseline harness comparing pinned TDA 3.2 (tda-3.2.jar --mcp)
against jvm-offline-diag CLI on the exact same frozen BT-01..BT-04 HotSpot JDK 17 fixtures.

Note: Pins TDA 3.2 release JAR only (does NOT use irockel/tda main branch Agent Skill).
"""
import argparse
import hashlib
import json
import select
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

PINNED_TDA_32_SHA256 = "3363988aaa54f526fff88ccef30dc520d98e02bc2a58c2381d0e1a45d4f21e1a"

CASES = [
    ("BT-01", ["fixtures/jstack/bt01_deadlock/dump1.txt"]),
    (
        "BT-02",
        [
            "fixtures/jstack/bt02_idle_pool/dump1.txt",
            "fixtures/jstack/bt02_idle_pool/dump2.txt",
            "fixtures/jstack/bt02_idle_pool/dump3.txt",
        ],
    ),
    (
        "BT-03",
        [
            "fixtures/jstack/bt03_unchanged_no_progress/dump1.txt",
            "fixtures/jstack/bt03_unchanged_no_progress/dump2.txt",
            "fixtures/jstack/bt03_unchanged_no_progress/dump3.txt",
        ],
    ),
    (
        "BT-04",
        [
            "fixtures/jstack/bt04_incomparable/jvm_a_dump1.txt",
            "fixtures/jstack/bt04_incomparable/jvm_b_dump1.txt",
        ],
    ),
]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


class McpStdioClient:
    def __init__(self, jar_path: Path, timeout: float = 20.0):
        self.timeout = timeout
        self.req_id = 0
        self.proc = subprocess.Popen(
            ["java", "-Djava.awt.headless=true", "-jar", str(jar_path), "--mcp"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )

    def _send(self, payload: Dict[str, Any]) -> None:
        assert self.proc.stdin is not None
        self.proc.stdin.write(json.dumps(payload) + "\n")
        self.proc.stdin.flush()

    def _read_response(self, expected_id: int) -> Dict[str, Any]:
        assert self.proc.stdout is not None
        fd = self.proc.stdout.fileno()
        while True:
            ready, _, _ = select.select([fd], [], [], self.timeout)
            if not ready:
                raise TimeoutError(f"Timed out waiting for MCP response id={expected_id}")
            line = self.proc.stdout.readline()
            if not line:
                err = self.proc.stderr.read() if self.proc.stderr else ""
                raise RuntimeError(f"TDA MCP process exited unexpectedly. stderr={err[:500]}")
            line = line.strip()
            if not line or not line.startswith("{"):
                continue
            msg = json.loads(line)
            if msg.get("id") == expected_id:
                return msg

    def request(self, method: str, params: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        self.req_id += 1
        req: Dict[str, Any] = {"jsonrpc": "2.0", "id": self.req_id, "method": method}
        if params is not None:
            req["params"] = params
        self._send(req)
        return self._read_response(self.req_id)

    def notify(self, method: str, params: Optional[Dict[str, Any]] = None) -> None:
        msg: Dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        self._send(msg)

    def close(self) -> None:
        try:
            if self.proc.stdin:
                self.proc.stdin.close()
            self.proc.terminate()
            self.proc.wait(timeout=5)
        except Exception:
            self.proc.kill()


def pick_path_param(tool_schema: Dict[str, Any]) -> str:
    props = tool_schema.get("inputSchema", {}).get("properties", {})
    for candidate in ("filePath", "file_path", "path", "logFile", "log_file", "filename", "file"):
        if candidate in props:
            return candidate
    if props:
        return next(iter(props.keys()))
    return "path"


def run_our_cli(classpath: str, files: List[str]) -> Dict[str, Any]:
    cmd = ["java", "-cp", classpath, "io.github.zero.jvmdiag.Main", "jstack"] + files
    out = subprocess.check_output(cmd, text=True)
    return json.loads(out)


def extract_tool_text(resp: Dict[str, Any]) -> str:
    result = resp.get("result", {})
    content = result.get("content", [])
    parts = [c.get("text", "") for c in content if isinstance(c, dict)]
    if parts:
        return "\n".join(parts)
    if "error" in resp:
        return f"MCP_ERROR: {json.dumps(resp['error'])}"
    return json.dumps(result)


def main() -> int:
    parser = argparse.ArgumentParser(description="Compare pinned TDA 3.2 vs jvm-offline-diag on BT-01..BT-04")
    parser.add_argument("--tda-jar", required=True, help="Path to pinned tda-3.2.jar")
    parser.add_argument("--classpath", required=True, help="Java classpath for jvm-offline-diag")
    parser.add_argument("--out-json", required=True, help="Output path for comparison JSON")
    parser.add_argument("--skip-sha-check", action="store_true", help="Skip pinned SHA-256 verification (not recommended)")
    args = parser.parse_args()

    jar_path = Path(args.tda_jar).resolve()
    actual_sha = sha256_file(jar_path)
    if not args.skip_sha_check and actual_sha != PINNED_TDA_32_SHA256:
        print(
            f"ERROR: tda-3.2.jar SHA-256 mismatch!\n  expected: {PINNED_TDA_32_SHA256}\n  actual:   {actual_sha}",
            file=sys.stderr,
        )
        return 1

    work_dir = Path("/tmp/tda32-baseline-inputs")
    work_dir.mkdir(parents=True, exist_ok=True)

    client = McpStdioClient(jar_path)
    try:
        init_resp = client.request(
            "initialize",
            {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "jvm-offline-diag-baseline", "version": "0.1.0"},
            },
        )
        client.notify("notifications/initialized")
        tools_resp = client.request("tools/list", {})
        tools = tools_resp.get("result", {}).get("tools", [])
        tool_map = {t["name"]: t for t in tools}

        print(f"TDA 3.2 SHA-256 verified: {actual_sha}")
        print(f"TDA 3.2 MCP serverInfo: {init_resp.get('result', {}).get('serverInfo')}")
        print(f"TDA 3.2 MCP tools ({len(tools)}): {sorted(tool_map.keys())}")

        parse_tool_name = next((n for n in tool_map if "parse" in n.lower()), None)
        summary_tool_name = next((n for n in tool_map if "summary" in n.lower()), None)
        deadlock_tool_name = next((n for n in tool_map if "deadlock" in n.lower()), None)
        long_running_tool_name = next((n for n in tool_map if "long" in n.lower()), None)

        results: List[Dict[str, Any]] = []
        for case_id, files in CASES:
            combined = work_dir / f"{case_id.lower()}.log"
            combined.write_text(
                "\n\n".join(Path(f).read_text(encoding="utf-8") for f in files) + "\n",
                encoding="utf-8",
            )

            ours = run_our_cli(args.classpath, files)
            tda_outputs: Dict[str, Any] = {}

            if parse_tool_name:
                p_param = pick_path_param(tool_map[parse_tool_name])
                parse_resp = client.request(
                    "tools/call",
                    {"name": parse_tool_name, "arguments": {p_param: str(combined.resolve())}},
                )
                tda_outputs[parse_tool_name] = extract_tool_text(parse_resp)

            for tname in (summary_tool_name, deadlock_tool_name, long_running_tool_name):
                if not tname:
                    continue
                schema = tool_map[tname].get("inputSchema", {})
                props = schema.get("properties", {})
                req = schema.get("required", [])
                call_args: Dict[str, Any] = {}
                if len(req) == 1 and req[0] in ("filePath", "file_path", "path", "logFile", "log_file"):
                    call_args[req[0]] = str(combined.resolve())
                elif "dumpIndex" in props and "dumpIndex" in req:
                    call_args["dumpIndex"] = 0
                resp = client.request("tools/call", {"name": tname, "arguments": call_args})
                tda_outputs[tname] = extract_tool_text(resp)

            entry = {
                "case_id": case_id,
                "inputs": files,
                "jvm_offline_diag": {
                    "comparability_status": ours["comparability"]["status"],
                    "confirmed_facts": [f["code"] for f in ours["confirmed_facts"]],
                    "signals": [
                        {"code": s["code"], "likely_idle_worker": s.get("likely_idle_worker")}
                        for s in ours["signals"]
                    ],
                    "refusals": [r["code"] for r in ours["refusals"]],
                },
                "tda_3_2": tda_outputs,
            }
            results.append(entry)
            print(f"\n=== {case_id} ===")
            print("jvm-offline-diag:", json.dumps(entry["jvm_offline_diag"], ensure_ascii=False))
            for k, v in tda_outputs.items():
                snippet = v if len(v) <= 600 else v[:600] + "... [truncated]"
                print(f"TDA 3.2 [{k}]: {snippet}")

        report = {
            "tda_version": "3.2",
            "tda_jar_sha256": actual_sha,
            "tda_tools": sorted(tool_map.keys()),
            "cases": results,
        }
        Path(args.out_json).write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"\nWrote comparison report to {args.out_json}")
        return 0
    finally:
        client.close()


if __name__ == "__main__":
    raise SystemExit(main())
