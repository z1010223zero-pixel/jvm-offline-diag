# Offline incident response

Work on private copies of captures. The commands below read local files and use
synthetic fixtures so you can rehearse before substituting incident paths.
Run from the repository root in Bash with JDK 17 or 21 and a populated Maven
cache, including the dependency plugin. Maven's `-o` keeps the build offline.
Use a fresh private output directory for each incident.

```bash
set -e
umask 077
mvn -o -q compile dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/t16.cp
CP="target/classes:$(cat target/t16.cp)"
diag() { java -cp "$CP" io.github.zero.jvmdiag.Main "$@"; }
out=$(mktemp -d)
echo "$out"
```

On Windows use `;` between classpath entries. Keep stderr separate from JSON.
Exit **0** can include refusals. Check `refusals`, `comparability`,
`budget_exceeded` and `truncation_summary` before reading findings. On **1**
check local file access and runtime errors. On **2** check arguments and
whether the byte cap can hold even a minimal refusal. Discard redirected
output on failure.

## Investigate a stall

```bash
diag jstack fixtures/jstack/bt01_deadlock/dump1.txt > "$out/jstack.json"
```

For repeated captures, append dump paths in time order from the same JVM.
Trace each confirmed lock cycle through its evidence IDs to the original
lines. Repeated stacks alone cannot establish deadlock. With JDK 21
virtual-thread markers, expect an `INSUFFICIENT_EVIDENCE` refusal for
virtual-thread lock ownership, deadlocks and pinning. Keep platform-thread
findings separate.

## Check G1 pause pressure

```bash
diag gc fixtures/gc/gc_bt02_growth_g1/gc.log > "$out/gc.json"
```

Supply JDK 17 G1 Unified Logging rotations oldest first, e.g.
`diag gc gc.log.2 gc.log.1 gc.log`. Inspect `parse_warnings` for gaps and
check comparability before using the observation window. Avoid counting
replayed boundaries twice. Compare stop-the-world totals and pause
percentiles by event type. Concurrent cycle durations can overlap other work.

## Find hot frames

```bash
diag flame fixtures/flame/recursive.folded --event cpu --unit samples --top 10 > "$out/flame.json"
```

Use folded text and the recorded event (`cpu`, `wall`, `alloc` or `lock`)
and unit. Compare leaf weight in `top_self` with stack presence in
`top_inclusive`. Recursion counts once per stack for each frame. Do not
interpret allocation or wall weights as CPU percentages. For `INVALID_INPUT`
check the indicated line for empty frames or a missing positive integer weight.

## Review shallow heap usage

```bash
diag histo fixtures/histo/arrays.txt --top 10 > "$out/histo.json"
```

Use a complete `jmap -histo` text capture including its Total row. Check
`totals_reconciled` before quoting counts. A cut-off tail can invalidate
the entire ranking. Class totals measure shallow bytes only.
`RETENTION_UNSUPPORTED` is expected. For retained size or leak investigation,
open an authorized heap dump (`.hprof`) locally in Eclipse MAT and inspect
the dominator tree and paths to GC roots.

## Combine available evidence

```bash
diag bundle --jstack fixtures/bundle/threads.txt --gc fixtures/bundle/incident.log \
  --flame fixtures/bundle/profile.folded --flame-event cpu --flame-unit samples \
  --histo fixtures/bundle/classes.txt --max-bytes 32768 > "$out/bundle.json"
```

Omit unavailable flags and their values, including flame metadata when
omitting folded stacks. An explicitly named nonexistent file is an I/O
error. A readable malformed profile can instead produce a child refusal.
Review each child under `reports`. Missing provenance limits correlation,
and even matching capture metadata cannot prove causation. Never invent
headers to obtain a match.

The default 12,288-byte output cap applies to the whole bundle. If reports
and links were withheld together, increase `--max-bytes` or inspect the
artifacts separately. Input limits (`--max-lines`, `--max-file-bytes`)
are independent.

## Verify before sharing

With Python and `jsonschema` already installed, validate locally, including
all embedded bundle children.

```bash
python3 scripts/validate_schema.py schemas/jstack-report-v1.1.json "$out/jstack.json"
for kind in gc flame histo bundle; do
  python3 scripts/validate_schema.py "schemas/$kind-report-v1.json" "$out/$kind.json"
done
```

- [ ] Confirm `redacted: true` on the report and every child. Keep the
  default redaction enabled. Never share raw captures or `--no-redact` output.
- [ ] Search locally for known hostnames, IPs, path fragments, account names
  and secret markers in JSON and stderr. Keep real secrets out of shell history.
- [ ] Review evidence excerpts, thread names, GC causes, frames and class
  names manually. Host masking recognizes explicit fields such as `host=`.
  Bare names can resemble Java symbols. Schema validation cannot detect leaks.
- [ ] Withhold any suspect output. Verify cited line ranges privately and
  share only the reviewed minimum.

The Phase 1 live Coding Agent E2E gate remains **AUTHOR-RUN / PARTIAL**.
These local checks cover CLI behavior and schema conformance only.
