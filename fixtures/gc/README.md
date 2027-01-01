# GC fixture provenance

Each directory contains `gc.log` except GC-NEG-06, which takes `jvm_a.log` followed by `jvm_b.log`. GC-NEG-08 reuses the healthy capture. All inputs are offline test data. The two real logs came from **HotSpot JDK 21**, not the JDK 17 target. They exercise a common Unified G1 log format and do not establish general JDK 21 support.

| Case | Directory | Provenance | Expected observation |
| --- | --- | --- | --- |
| GC-BT-01 | gc_bt01_healthy_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Six normal Young pauses and a concurrent mark cycle. STW totals 7.066 ms over 44 ms. No Full GC or growth. |
| GC-BT-02 | gc_bt02_growth_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Five forced Full GCs with deliberately retained arrays. Post-GC heap rises from 7 to 35 MiB. Growth alone cannot establish a leak. |
| GC-BT-03 | gc_bt03_full_gc_g1 | SYNTHETIC_EDGE_CASE | Normal, Mixed and Full in separate series. Full evidence spans lines 4–5. |
| GC-NEG-01 | gc_neg01_parallel | SYNTHETIC_EDGE_CASE | Parallel banner only, unsupported collector. |
| GC-NEG-02 | gc_neg02_mixed | SYNTHETIC_EDGE_CASE | Conflicting G1 and Parallel banners. |
| GC-NEG-03 | gc_neg03_legacy_jdk8 | SYNTHETIC_EDGE_CASE | Legacy allocation failure syntax. |
| GC-NEG-04 | gc_neg04_truncated | SYNTHETIC_EDGE_CASE | BT-01 cut immediately after the concurrent cycle starts. |
| GC-NEG-05 | gc_neg05_missing_meta | SYNTHETIC_EDGE_CASE | No banner or clocks. Ratio unavailable. |
| GC-NEG-06 | gc_neg06_incomparable | SYNTHETIC_EDGE_CASE | Two files with different PIDs. Do not combine the four Mixed samples. |
| GC-NEG-07 | gc_neg07_redaction | SYNTHETIC_EDGE_CASE | Fake token, URL, IP and path in a Full pause. Compare default, `--redact` and `--no-redact` on this input only. |
| GC-NEG-08 | gc_bt01_healthy_g1 | REAL_HOTSPOT_JDK21_CAPTURE | Separate runs with `--max-bytes 900` and `--max-file-bytes 100`. |

## Capture and replay

Local Windows x64 `java -version` for both captures:

```text
openjdk version "21.0.2" 2024-01-16
OpenJDK Runtime Environment (build 21.0.2+13-58)
OpenJDK 64-Bit Server VM (build 21.0.2+13-58, mixed mode, sharing)
```

The workload uses fixed allocation counts. PID, clocks, GC scheduling and timings vary across captures. These commands reproduce the flags with output redirected to scratch files. The original file destinations were `fixtures/gc/gc_bt01_healthy_g1/gc.log` and `fixtures/gc/gc_bt02_growth_g1/gc.log` respectively.

```bash
mvn -B test-compile
GEN=io.github.zero.jvmdiag.fixtures.GcFixtureGenerator
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/healthy.log:time,uptime,pid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt01_healthy_g1
java -Xms128m -Xmx128m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:-ExplicitGCInvokesConcurrent \
  '-Xlog:gc*:file=target/growth.log:time,uptime,pid,level,tags:filecount=0' \
  -cp target/test-classes "$GEN" gc_bt02_growth_g1
java -cp target/test-classes "$GEN" synthetic fixtures/gc/gc_bt01_healthy_g1/gc.log target/gc-synthetic
mvn -B -Dtest=GcFixtureBlindTest test
```

JUnit replays the frozen inputs without a live JVM workload. It also compares all nine regenerated synthetic files to the originals with line endings normalized to LF.
