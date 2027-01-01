# GC fixture provenance

Each directory contains `gc.log` except GC-NEG-06 (`jvm_a.log`, `jvm_b.log`) and `gc_jdk17_rotated_pid_tid` (`gc_01.log`, `gc_02.log`). GC-NEG-08 reuses the healthy capture. All inputs are offline test data. `gc_bt01_healthy_g1` and `gc_bt02_growth_g1` came from **HotSpot JDK 21.0.2**; `gc_jdk17_pid_only`, `gc_jdk17_pid_tid`, `gc_jdk17_tid_only`, and `gc_jdk17_rotated_pid_tid` came from **HotSpot OpenJDK 17.0.21.1** (`linux/amd64`).

| Case | Directory | Provenance | Expected observation |
| --- | --- | --- | --- |
| GC-BT-01 | gc_bt01_healthy_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Six normal Young pauses and a concurrent mark cycle. STW totals 7.066 ms over 44 ms. No Full GC or growth. |
| GC-BT-02 | gc_bt02_growth_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Five forced Full GCs with deliberately retained arrays. Post-GC heap rises from 7 to 35 MiB. Growth alone cannot establish a leak. |
| GC-BT-03 | gc_bt03_full_gc_g1 | SYNTHETIC_EDGE_CASE | Normal, Mixed and Full in separate series. Full evidence spans lines 4–5. |
| GC-JDK17-PID | gc_jdk17_pid_only | REAL_HOTSPOT_JDK17_CAPTURE | Real HotSpot 17 `time,uptime,pid,level,tags` capture; under default `--numeric-decorator-layout auto` single numeric decorator stays `pid=null` with warning, and under `--numeric-decorator-layout pid-only` the constant PID is extracted cleanly. |
| GC-JDK17-PID-TID | gc_jdk17_pid_tid | REAL_HOTSPOT_JDK17_CAPTURE | Real HotSpot 17 `time,uptime,pid,tid,level,tags` capture (3 distinct TIDs, constant PID); PID extracted without false conflict. |
| GC-JDK17-TID | gc_jdk17_tid_only | REAL_HOTSPOT_JDK17_CAPTURE | Real HotSpot 17 `time,uptime,tid,level,tags` capture (3 distinct TIDs); PID left `null` with warning (TID never mislabeled as PID). |
| GC-JDK17-ROT | gc_jdk17_rotated_pid_tid | REAL_HOTSPOT_JDK17_CAPTURE | Real HotSpot 17 same-process rotated `pid+tid` capture (`gc_01.log`, `gc_02.log`); passes `COMPARABLE` + `EXPLICIT_PID_MATCH` with paired boot-epoch drift <= 2000 ms. |
| GC-NEG-01 | gc_neg01_parallel | SYNTHETIC_EDGE_CASE | Parallel banner only, unsupported collector. |
| GC-NEG-02 | gc_neg02_mixed | SYNTHETIC_EDGE_CASE | Conflicting G1 and Parallel banners. |
| GC-NEG-03 | gc_neg03_legacy_jdk8 | SYNTHETIC_EDGE_CASE | Legacy allocation failure syntax. |
| GC-NEG-04 | gc_neg04_truncated | SYNTHETIC_EDGE_CASE | BT-01 cut immediately after the concurrent cycle starts. |
| GC-NEG-05 | gc_neg05_missing_meta | SYNTHETIC_EDGE_CASE | No banner or clocks. Ratio unavailable. |
| GC-NEG-06 | gc_neg06_incomparable | SYNTHETIC_EDGE_CASE | Two files with different PIDs (`[101]` vs `[202]`, evaluated with `--numeric-decorator-layout pid-only`). Do not combine the four Mixed samples. |
| GC-NEG-07 | gc_neg07_redaction | SYNTHETIC_EDGE_CASE | Fake token, URL, IP and path in a Full pause. Compare default, `--redact` and `--no-redact` on this input only. |
| GC-NEG-08 | gc_bt01_healthy_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Separate runs with `--max-bytes 900` and `--max-file-bytes 100`. |

## Capture and replay

Local Windows x64 `java -version` for the JDK 21 captures (`gc_bt01_healthy_g1`, `gc_bt02_growth_g1`):

```text
openjdk version "21.0.2" 2024-01-16
OpenJDK Runtime Environment (build 21.0.2+13-58)
OpenJDK 64-Bit Server VM (build 21.0.2+13-58, mixed mode, sharing)
```

Linux x64 `java -version` for the JDK 17 decorator & rotation captures (`gc_jdk17_*`):

```text
openjdk version "17.0.21.1" 2026-11-17
OpenJDK Runtime Environment (build 17.0.21.1+2-1-deb12u1-Debian)
OpenJDK 64-Bit Server VM (build 17.0.21.1+2-1-deb12u1-Debian, mixed mode, sharing)
```

The workload uses fixed allocation counts. PID, TID, clocks, GC scheduling and timings vary across captures. These commands reproduce the flags with output redirected to scratch files:

```bash
mvn -B test-compile
GEN=io.github.zero.jvmdiag.fixtures.GcFixtureGenerator
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/healthy.log:time,uptime,pid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt01_healthy_g1
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/pid_tid.log:time,uptime,pid,tid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt01_healthy_g1
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/tid_only.log:time,uptime,tid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt01_healthy_g1
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExplicitGCInvokesConcurrent \
  '-Xlog:gc,gc+init:file=target/rot.log:time,uptime,pid,tid,level,tags:filecount=3,filesize=1700' \
  -cp target/test-classes "$GEN" gc_bt01_healthy_g1
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:-ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/growth.log:time,uptime,pid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt02_growth_g1
java -cp target/test-classes "$GEN" synthetic fixtures/gc/gc_bt01_healthy_g1/gc.log target/gc-synthetic
mvn -B -Dtest=GcFixtureBlindTest test
```

> **Decorator & clock contract notes**:
> - HotSpot Unified Logging emits `[pid]` and `[tid]` in canonical `[pid][tid]` order when both are enabled, and as plain `[%d]` with no prefix when only one is enabled. Under default `--numeric-decorator-layout auto`, a single numeric decorator `[N]` is NEVER trusted as an explicit PID (`pid = null` + warning) so single-thread `tid`-only slices cannot be mislabeled as `EXPLICIT_PID_MATCH`; pass `--numeric-decorator-layout pid-only` when the log is known to use `pid` without `tid`.
> - Paired wall-clock vs uptime boot-epoch (`wall - uptime`) drift exceeding `2000 ms` is conservatively refused as `INCOMPARABLE_LOGS` without claiming that clock mismatch proves separate physical JVM processes.

JUnit replays the frozen inputs without a live JVM workload. It also compares all nine regenerated synthetic files to the originals with line endings normalized to LF.
