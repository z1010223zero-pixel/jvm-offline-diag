# Changelog

## [Unreleased]

### Fixed

- Jstack counts repeated monitor waits once per thread and excludes conflicting wait targets from cycle detection and contention counts. Pool names and stack frames containing `|` no longer merge distinct unchanged-stack signals.
- Profile evidence ranges now start at line 1 or later and end no earlier than their start. Equivalent ranges share one evidence ID.
- Jstack detects duplicate resident thread IDs across hex padding, case and decimal native ID spellings. Failed GC identity and clock checks now describe the conflict.
- Jstack, GC and profile validators reject partial report structures. Jstack verifies comparable checks and sample counts, and GC reconciles event counts without integer overflow.
- GC parsing rejects stray durations after heap summaries and ignores malformed region counts and Metaspace sizes. Marker classification ignores decorator text.
- Jstack ignores incomplete stack frames when comparing threads and reports the affected line. Histograms reject malformed JVM array descriptors before ranking.
- Bundle correlation rejects empty method suffixes when matching profile classes. Bundle validation rejects links to refused reports and malformed compact refusals even when the byte count matches.
- GC growth checks now compare decimal heap endpoints so an increase from 80.2 MB to 96.24 MB meets the inclusive 20% threshold.
- GC semantic validation rejects non-finite or negative window, pause, heap and growth metrics, and pause shares above one.
- All five commands reject conflicting `--redact` and `--no-redact` options in either order with exit code 2. Previously, the last flag could disable masking.
- Redaction now covers the query after a bracketed IPv6 host in a JDBC URL and masks standalone `bearer` query parameters.
- Thread dump parsing closes the previous thread at an unrecognized, unindented header (`fd75437`).
- GC window and overlap checks use exact decimal arithmetic for fractional stop-the-world pauses (`521df03`).
- Bundle provenance compares timestamps as instants to avoid overflow (`7934f94`).
- `FoldedStacks` redacts frame names before tie-breaking and compares sample counts with `Long.compare` so tied frames cannot leak raw secret ordering or overflow near `Long.MAX_VALUE`.
- `LockAnalyzer` and `ThreadPoolAnalyzer` break tied waiter counts / pool totals deterministically by `lock_id` and redacted `pool_pattern`.

### Tests

- Added GC edge cases for reversed timestamps, single events, zero pauses, concurrent cycles, collector combinations, fractional timing, large heap deltas and deterministic UTF-8 byte budgets.
- Added CLI coverage for unusual paths, malformed files, conflicting options and output budgets across all five commands. Added redaction checks that preserve JVM object addresses and thread IDs.

## [0.2.0]

- The shaded Java 17+ CLI analyzes saved diagnostics locally without attaching to a running JVM.
- `jstack` analyzes thread dumps, `gc` analyzes G1 logs, `flame` ranks folded stacks, and `histo` summarizes class histograms. `bundle` combines reports from multiple inputs.
- JSON reports include evidence references, default redaction and configurable byte budgets.

Phase 1 status remains `AUTHOR-RUN / PARTIAL`.
