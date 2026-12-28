package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers DOT-002 independent sampling & JVM continuity negative/positive cases:
 * - duplicate file re-upload, reverse timestamp order, missing JVM identity,
 * - fewer than 3 core resident daemons, duplicate tid/nid across resident threads,
 * - container PID/nid reuse across different ASLR tid instances,
 * - mismatched/partial explicit capture session headers,
 * - explicit capture identity (EXPLICIT_CAPTURE_IDENTITY) vs heuristic resident continuity
 *   (INFERRED_RESIDENT_CONTINUITY) propagation into signals,
 * - strict unique (name, tid, nid) cross-dump matching (no name-only fallback and no guessing on
 *   duplicate (name, tid, nid) workers),
 * - preserving single-dump verified deadlock even when dumps are INCOMPARABLE.
 */
class ComparabilityAndDedupTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    void duplicateFileUploadIsRejectedAsIncomparable() throws Exception {
        Path dump1 = Path.of("fixtures/jstack/bt03_unchanged_no_progress/dump1.txt");
        JstackReport report = analyzer.analyze(List.of(dump1, dump1), JstackAnalyzer.Options.defaults());

        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "UNIQUE_INDEPENDENT_SAMPLES".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
    }

    @Test
    void reverseTimestampOrderIsRejectedAsIncomparable() throws Exception {
        Path dump1 = Path.of("fixtures/jstack/bt03_unchanged_no_progress/dump1.txt");
        Path dump2 = Path.of("fixtures/jstack/bt03_unchanged_no_progress/dump2.txt");
        JstackReport report = analyzer.analyze(List.of(dump2, dump1), JstackAnalyzer.Options.defaults());

        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "TIMESTAMP_MONOTONIC".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
    }

    @Test
    void missingResidentThreadIdentityIsRejected(@TempDir Path tempDir) throws Exception {
        String minimalDump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "worker-1" #10 prio=5 os_prio=0 tid=0x0001 nid=0x10 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                """;
        String minimalDump2 = minimalDump1.replace("05:30:00", "05:30:05");
        Path f1 = tempDir.resolve("d1.txt");
        Path f2 = tempDir.resolve("d2.txt");
        Files.writeString(f1, minimalDump1, StandardCharsets.UTF_8);
        Files.writeString(f2, minimalDump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.signals().isEmpty());
    }

    @Test
    void fewerThanThreeCoreResidentDaemonsIsRejected(@TempDir Path tempDir) throws Exception {
        String dump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                """;
        String dump2 = dump1.replace("05:30:00", "05:30:05");
        Path f1 = tempDir.resolve("two_daemons_1.txt");
        Path f2 = tempDir.resolve("two_daemons_2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.signals().isEmpty());
    }

    @Test
    void duplicateTidOrNidAcrossResidentThreadsIsRejectedAsIncomparable(@TempDir Path tempDir) throws Exception {
        // Two distinct resident threads sharing the same nid (0x10) must fail RESIDENT_THREAD_CONTINUITY.
        String dump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x10 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                """;
        String dump2 = dump1.replace("05:30:00", "05:30:05");
        Path f1 = tempDir.resolve("dup_res_id_1.txt");
        Path f2 = tempDir.resolve("dup_res_id_2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.signals().isEmpty());
    }

    @Test
    void containerPidReuseWithDifferentTidIsRejectedAsIncomparable(@TempDir Path tempDir) throws Exception {
        String dump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                """;
        String dump2 = """
                2026-12-28 05:30:05
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f99aa022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f99aa024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f99aa026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "worker-1" #12 prio=5 os_prio=0 tid=0x00007f99aa099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                """;
        Path f1 = tempDir.resolve("container_a.txt");
        Path f2 = tempDir.resolve("container_b.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
    }

    @Test
    void mismatchedCaptureSessionHeaderIsRejectedAsIncomparable(@TempDir Path tempDir) throws Exception {
        String base = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                """;
        Path f1 = tempDir.resolve("sess_a.txt");
        Path f2 = tempDir.resolve("sess_b.txt");
        Files.writeString(f1, "# jvm_instance_id=pod-a:pid-1\n" + base, StandardCharsets.UTF_8);
        Files.writeString(f2, "# jvm_instance_id=pod-b:pid-1\n" + base.replace("05:30:00", "05:30:05"),
                StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
    }

    @Test
    void distinguishesExplicitCaptureIdentityFromInferredResidentContinuity(@TempDir Path tempDir) throws Exception {
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "sync-worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.SyncJob.run(SyncJob.java:42)
                """;
        // Case A: no explicit capture header -> INFERRED_RESIDENT_CONTINUITY
        Path inf1 = tempDir.resolve("inf_1.txt");
        Path inf2 = tempDir.resolve("inf_2.txt");
        Files.writeString(inf1, body, StandardCharsets.UTF_8);
        Files.writeString(inf2, body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport inferredReport = analyzer.analyze(List.of(inf1, inf2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(inferredReport, 12_288).isEmpty());
        assertEquals("COMPARABLE", inferredReport.comparability().status());
        assertEquals("INFERRED_RESIDENT_CONTINUITY", inferredReport.comparability().identityProvenance());
        assertEquals(1, inferredReport.signals().size());
        assertEquals("INFERRED_RESIDENT_CONTINUITY", inferredReport.signals().get(0).details().get("identity_provenance"));
        assertEquals(Boolean.FALSE, inferredReport.signals().get(0).details().get("same_jvm_provenance_certain"));

        // Case B: matching # jvm_instance_id -> EXPLICIT_CAPTURE_IDENTITY
        Path exp1 = tempDir.resolve("exp_1.txt");
        Path exp2 = tempDir.resolve("exp_2.txt");
        Files.writeString(exp1, "# jvm_instance_id=svc-alpha:pid-42\n" + body, StandardCharsets.UTF_8);
        Files.writeString(exp2, "# jvm_instance_id=svc-alpha:pid-42\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport explicitReport = analyzer.analyze(List.of(exp1, exp2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(explicitReport, 12_288).isEmpty());
        assertEquals("COMPARABLE", explicitReport.comparability().status());
        assertEquals("EXPLICIT_CAPTURE_IDENTITY", explicitReport.comparability().identityProvenance());
        assertEquals(1, explicitReport.signals().size());
        assertEquals("EXPLICIT_CAPTURE_IDENTITY", explicitReport.signals().get(0).details().get("identity_provenance"));
        assertEquals(Boolean.TRUE, explicitReport.signals().get(0).details().get("same_jvm_provenance_certain"));
    }

    @Test
    void missingTidOrNidOnWorkerDoesNotFallbackToNameOnlyMatching(@TempDir Path tempDir) throws Exception {
        String dump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "anon-worker-1" #12 prio=5 os_prio=0 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.Job.run(Job.java:42)
                """;
        String dump2 = dump1.replace("05:30:00", "05:30:10");
        Path f1 = tempDir.resolve("missing_id_1.txt");
        Path f2 = tempDir.resolve("missing_id_2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertTrue(report.signals().isEmpty(),
                "Worker threads without both tid and nid must NOT produce cross-dump UNCHANGED_STACK_ACROSS_SAMPLES via name-only fallback");
    }

    @Test
    void duplicateWorkerNameTidNidInDumpRefusesAmbiguousCrossDumpSignal(@TempDir Path tempDir) throws Exception {
        // Two workers sharing the exact same (name, tid, nid) inside one dump are ambiguous and must be skipped.
        String dump1 = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "dup-worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.Job.run(Job.java:42)

                "dup-worker-1" #13 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.Job.run(Job.java:42)
                """;
        String dump2 = dump1.replace("05:30:00", "05:30:10");
        Path f1 = tempDir.resolve("dup_worker_1.txt");
        Path f2 = tempDir.resolve("dup_worker_2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertTrue(report.signals().isEmpty(),
                "Ambiguous duplicate (name, tid, nid) workers must NOT emit cross-dump signals");
    }

    @Test
    void singleDumpDeadlockStillReportedEvenWhenPairedWithIncomparableDump() throws Exception {
        Path deadlockDump = Path.of("fixtures/jstack/bt01_deadlock/dump1.txt");
        Path otherJvmDump = Path.of("fixtures/jstack/bt04_incomparable/jvm_b_dump1.txt");
        JstackReport report = analyzer.analyze(List.of(deadlockDump, otherJvmDump), JstackAnalyzer.Options.defaults());

        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
        assertFalse(report.confirmedFacts().isEmpty(), "Single-dump verified deadlock must still be reported");
        assertTrue(report.confirmedFacts().stream().anyMatch(f -> "JVM_REPORTED_DEADLOCK".equals(f.code())));
    }

    @Test
    void captureSessionAloneDoesNotPromoteToExplicitCaptureIdentity(@TempDir Path tempDir) throws Exception {
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "batch-worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.BatchJob.run(BatchJob.java:42)
                """;
        Path f1 = tempDir.resolve("batch_only_1.txt");
        Path f2 = tempDir.resolve("batch_only_2.txt");
        Files.writeString(f1, "# capture_session=batch-20261228\n" + body, StandardCharsets.UTF_8);
        Files.writeString(f2, "# capture_session=batch-20261228\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertEquals("INFERRED_RESIDENT_CONTINUITY", report.comparability().identityProvenance(),
                "# capture_session alone is batch metadata and must NOT promote provenance to EXPLICIT_CAPTURE_IDENTITY");
        assertEquals(1, report.signals().size());
        assertEquals("INFERRED_RESIDENT_CONTINUITY", report.signals().get(0).details().get("identity_provenance"));
        assertEquals(Boolean.FALSE, report.signals().get(0).details().get("same_jvm_provenance_certain"));
    }

    @Test
    void bothHeadersInDifferentOrderAcrossDumpsVerifyExplicitCaptureIdentity(@TempDir Path tempDir) throws Exception {
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "sync-worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.SyncJob.run(SyncJob.java:42)
                """;
        Path f1 = tempDir.resolve("order_1.txt");
        Path f2 = tempDir.resolve("order_2.txt");
        Files.writeString(f1, "# capture_session=batch-1\n# jvm_instance_id=svc-alpha:pid-42\n" + body, StandardCharsets.UTF_8);
        Files.writeString(f2, "# jvm_instance_id=svc-alpha:pid-42\n# capture_session=batch-1\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertEquals("EXPLICIT_CAPTURE_IDENTITY", report.comparability().identityProvenance());
        assertEquals(1, report.signals().size());
        assertEquals("EXPLICIT_CAPTURE_IDENTITY", report.signals().get(0).details().get("identity_provenance"));
        assertEquals(Boolean.TRUE, report.signals().get(0).details().get("same_jvm_provenance_certain"));
    }

    @Test
    void sameCaptureSessionWithDifferentJvmInstanceIdIsRejected(@TempDir Path tempDir) throws Exception {
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                """;
        Path f1 = tempDir.resolve("same_batch_diff_jvm_1.txt");
        Path f2 = tempDir.resolve("same_batch_diff_jvm_2.txt");
        // # capture_session appears first in both dumps; parser must still read # jvm_instance_id and detect mismatch
        Files.writeString(f1, "# capture_session=batch-1\n# jvm_instance_id=pod-a:pid-1\n" + body, StandardCharsets.UTF_8);
        Files.writeString(f2, "# capture_session=batch-1\n# jvm_instance_id=pod-b:pid-1\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals("UNVERIFIED", report.comparability().identityProvenance());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
    }

    @Test
    void intraDumpConflictingJvmInstanceOrCaptureSessionHeadersAreRejected(@TempDir Path tempDir) throws Exception {
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                """;
        // Case A: conflicting # jvm_instance_id inside dump1
        Path a1 = tempDir.resolve("conflict_jvm_1.txt");
        Path a2 = tempDir.resolve("conflict_jvm_2.txt");
        Files.writeString(a1, "# jvm_instance_id=pod-a:pid-1\n# jvm_instance_id=pod-b:pid-1\n" + body, StandardCharsets.UTF_8);
        Files.writeString(a2, "# jvm_instance_id=pod-a:pid-1\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport repA = analyzer.analyze(List.of(a1, a2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(repA, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", repA.comparability().status());
        assertEquals("UNVERIFIED", repA.comparability().identityProvenance());
        assertTrue(repA.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));

        // Case B: conflicting # capture_session inside dump1
        Path b1 = tempDir.resolve("conflict_sess_1.txt");
        Path b2 = tempDir.resolve("conflict_sess_2.txt");
        Files.writeString(b1, "# capture_session=batch-1\n# capture_session=batch-2\n# jvm_instance_id=pod-a:pid-1\n" + body, StandardCharsets.UTF_8);
        Files.writeString(b2, "# capture_session=batch-1\n# jvm_instance_id=pod-a:pid-1\n" + body.replace("05:30:00", "05:30:10"), StandardCharsets.UTF_8);

        JstackReport repB = analyzer.analyze(List.of(b1, b2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(repB, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", repB.comparability().status());
        assertEquals("UNVERIFIED", repB.comparability().identityProvenance());
        assertTrue(repB.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));
    }

    @Test
    void longPreThreadHeaderCollectsAllDeclarationsBeyondLine20(@TempDir Path tempDir) throws Exception {
        StringBuilder padding = new StringBuilder();
        for (int i = 1; i <= 24; i++) {
            padding.append("# metadata-note-").append(i).append("=ok\n");
        }
        String body = """
                2026-12-28 05:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f1100022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f1100024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f1100026000 nid=0x12 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "sync-worker-1" #12 prio=5 os_prio=0 tid=0x00007f1100099000 nid=0x20 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (sleeping)
                \tat java.lang.Thread.sleep(Native Method)
                \tat com.example.SyncJob.run(SyncJob.java:42)
                """;

        // Case A: duplicate IDENTICAL # jvm_instance_id on line 1 and line 26 (beyond old 20-line cutoff) -> COMPARABLE + EXPLICIT
        Path same1 = tempDir.resolve("long_same_1.txt");
        Path same2 = tempDir.resolve("long_same_2.txt");
        Files.writeString(same1,
                "# jvm_instance_id=svc-alpha:pid-42\n" + padding + "# jvm_instance_id=svc-alpha:pid-42\n" + body,
                StandardCharsets.UTF_8);
        Files.writeString(same2,
                "# jvm_instance_id=svc-alpha:pid-42\n" + padding + "# jvm_instance_id=svc-alpha:pid-42\n"
                        + body.replace("05:30:00", "05:30:10"),
                StandardCharsets.UTF_8);

        JstackReport sameReport = analyzer.analyze(List.of(same1, same2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(sameReport, 12_288).isEmpty());
        assertEquals("COMPARABLE", sameReport.comparability().status());
        assertEquals("EXPLICIT_CAPTURE_IDENTITY", sameReport.comparability().identityProvenance());
        assertEquals(1, sameReport.signals().size());

        // Case B: CONFLICTING # jvm_instance_id on line 26 -> must NOT be ignored; rejected as INCOMPARABLE / UNVERIFIED
        Path confJvm1 = tempDir.resolve("long_conf_jvm_1.txt");
        Path confJvm2 = tempDir.resolve("long_conf_jvm_2.txt");
        Files.writeString(confJvm1,
                "# jvm_instance_id=svc-alpha:pid-42\n" + padding + "# jvm_instance_id=svc-beta:pid-99\n" + body,
                StandardCharsets.UTF_8);
        Files.writeString(confJvm2,
                "# jvm_instance_id=svc-alpha:pid-42\n" + body.replace("05:30:00", "05:30:10"),
                StandardCharsets.UTF_8);

        JstackReport confJvmReport = analyzer.analyze(List.of(confJvm1, confJvm2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(confJvmReport, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", confJvmReport.comparability().status());
        assertEquals("UNVERIFIED", confJvmReport.comparability().identityProvenance());
        assertTrue(confJvmReport.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));

        // Case C: CONFLICTING # capture_session on line 26 -> rejected as INCOMPARABLE / UNVERIFIED
        Path confSess1 = tempDir.resolve("long_conf_sess_1.txt");
        Path confSess2 = tempDir.resolve("long_conf_sess_2.txt");
        Files.writeString(confSess1,
                "# capture_session=batch-1\n# jvm_instance_id=svc-alpha:pid-42\n" + padding + "# capture_session=batch-2\n" + body,
                StandardCharsets.UTF_8);
        Files.writeString(confSess2,
                "# capture_session=batch-1\n# jvm_instance_id=svc-alpha:pid-42\n" + body.replace("05:30:00", "05:30:10"),
                StandardCharsets.UTF_8);

        JstackReport confSessReport = analyzer.analyze(List.of(confSess1, confSess2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(confSessReport, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", confSessReport.comparability().status());
        assertEquals("UNVERIFIED", confSessReport.comparability().identityProvenance());
        assertTrue(confSessReport.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));
    }
}
