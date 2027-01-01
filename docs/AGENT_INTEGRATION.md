# Coding agent integration

Phase 1 live Coding Agent E2E remains **AUTHOR-RUN / PARTIAL**. These recipes use
the local CLI and a synthetic fixture. They do not require a running JVM to inspect.

## Prepare a local workspace

From this checkout with Java 17+ and Maven, run `mvn -B clean package` once.
For another project, copy the shaded JAR into its `target/` directory and
[skill/SKILL.md](../skill/SKILL.md) into `skill/`. The examples below assume this
checkout's fixtures. Use an approved local capture path for real incidents.

Try this in a terminal first. The subshell keeps the working directory unchanged.

```bash
(
  cd target || exit 1
  java -jar jvm-offline-diag-0.2.0.jar jstack ../fixtures/jstack/bt01_deadlock/dump1.txt
)
```

Expect exit 0, `source_type=jstack`, `schema_version=1.1.0`, `redacted=true`
and a confirmed deadlock with evidence references. Keep production captures
outside agent indexing and chat. If the report needs review before transmission,
run the command yourself and share only approved report content. A hosted agent
may transmit terminal output even when the CLI runs offline.

## Drop-in prompts

Open the repository root. Use the prompt for your client with local terminal
access enabled for this command. The skill supplies interpretation rules.
The shaded JAR replaces the classpath invocation shown in the skill.

### Claude Code

```text
Read skill/SKILL.md. From the project root run only
java -jar target/jvm-offline-diag-0.2.0.jar jstack fixtures/jstack/bt01_deadlock/dump1.txt
Keep the raw dump out of chat. Stop on nonzero exit. Check redaction, jstack
1.1.0 and refusals. Trace the lock cycle using evidence IDs, file IDs and
line ranges. Separate confirmed facts from signals. Do not edit files.
```

### Cursor

Attach `skill/SKILL.md` as file context in Agent mode. Leave the dump unattached.

```text
Apply the attached skill. Run in the project terminal from the repository root
java -jar target/jvm-offline-diag-0.2.0.jar jstack fixtures/jstack/bt01_deadlock/dump1.txt
Stop on nonzero exit. Use only the redacted jstack 1.1.0 JSON. Explain refusals
first. Cite evidence IDs and file/line ranges for confirmed lock ownership.
Suggest source locations to inspect without changing code or opening the dump.
```

### OpenCode

```text
Read skill/SKILL.md from this workspace. Run from the repository root
java -jar target/jvm-offline-diag-0.2.0.jar jstack fixtures/jstack/bt01_deadlock/dump1.txt
Stop on nonzero exit. Verify redacted jstack 1.1.0 and check refusals and budget.
Report confirmed facts with evidence IDs and file/line ranges, then list
unverified signals and missing evidence. Do not read raw captures or edit files.
```

## Handling other inputs

Use the [CLI recipes](CLI_RECIPES.md) to replace the command. Check both type
and version. GC, flame, histo and bundle use 1.0.0. Inspect each bundle child
separately and check comparability before linking observations.

| Exit | Agent action |
| --- | --- |
| 0 | Parse JSON. Honor refusals and pruning before making claims. |
| 1 | Discard stdout. Check local access, encoding and runtime errors. |
| 2 | Discard stdout. Correct arguments, profiler metadata or an impossible budget. |

For the malformed UTF-8, incomplete multibyte tails and NUL-containing binary
samples in the generated matrix, jstack exits 1, GC reports
`UNSUPPORTED_LOG_FORMAT`, and flame/histo report `INVALID_INPUT`. Bundle
preserves these child refusals unless a dump read fails, which exits 1.
Request a complete UTF-8 export. JDK 8 ParallelGC and CMS PrintGCDetails logs
are legacy inputs. Request Unified G1 logging. Synthetic JDK 11/17 pause
variants exercise parsing only. They do not certify capture coverage or
change the Java 17+ runtime requirement.

## Pair with MCP Context Shield v0.1.0-preview

Keep two separate paths. Run the diagnostic JAR on the original local files.
Use [Context Shield](https://github.com/z1010223zero-pixel/mcp-context-shield/releases/tag/v0.1.0-preview)
for large plain-text responses from an existing read-only stdio MCP log server.
The diagnostic JAR is a one-shot CLI and cannot serve as the MCP upstream.

1. Use Java 21+ for Shield. Copy its `shield.example.yaml` to a private location.
   Set `executeAllowlist` to the exact read-only tools you need and
   `compressAllowlist` to eligible log tools, for example `[fetch_jvm_log]`
   if your server advertises that name. Keep the default `shield_` prefix.
2. Replace the client's direct upstream launcher with this command and argument
   sequence. Substitute absolute paths and the original upstream executable
   and arguments after `--`. Avoid registering the direct server alongside it.

```bash
java -jar /opt/tools/mcp-context-shield-0.1.0-preview.jar \
  --config /private/shield.yaml --stats-log /private/shield-stats.jsonl \
  -- /opt/tools/read-only-log-server
```

3. Verify tool discovery includes your log tool and `shield_read_chunk`.
   Test with a long synthetic log. Eligible single plain-text responses above
   the configured threshold can return a summary with line anchors. Structured
   results may bypass compression. Keep diagnostic JSON intact.
4. Ask the agent to check a narrow range around each relevant anchor using
   `shield_read_chunk`. Cite the log source and anchor separately from the
   diagnostic evidence ID. Compare timestamps and JVM identity before linking
   sources. Never feed a compressed excerpt into the diagnostic parser.

> Use the local GC report to identify the pause window. Check its refusals.
> Search the shielded application log for timeouts in that window and verify
> the cited lines. If clocks or process identity cannot be matched, describe
> the observations independently. Do not infer causality from timing alone.
