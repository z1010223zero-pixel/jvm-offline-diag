package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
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
 * Covers DOT-002 independent sampling & JVM continuity negative cases:
 * duplicate file re-upload, reverse timestamp order, missing JVM identity,
 * container PID/nid reuse across different ASLR tid instances,
 * mismatched explicit capture session headers,
 * and preserving single-dump verified deadlock even when dumps are INCOMPARABLE.
 */
class ComparabilityAndDedupTest {

    private final JstackAnalyzer analyzer = new JstackAnalyzer(new ObjectMapper());

    @Test
    void duplicateFileUploadIsRejectedAsIncomparable() throws Exception {
        Path dump1 = Path.of("fixtures/jstack/bt03_unchanged_no_progress/dump1.txt");
        JstackReport report = analyzer.analyze(List.of(dump1, dump1), JstackAnalyzer.Options.defaults());

        assertEquals("INCOMPARABLE", report.comparability().status());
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
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.signals().isEmpty());
    }

    @Test
    void containerPidReuseWithDifferentTidIsRejectedAsIncomparable(@TempDir Path tempDir) throws Exception {
        // Two restarted container JVMs can reuse identical low OS nid values (e.g., 0x10, 0x11),
        // but ASLR assigns different native JavaThread* tid addresses.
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
        String dump2 = """
                2026-12-28 05:30:05
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f99aa022000 nid=0x10 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f99aa024000 nid=0x11 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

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
                """;
        Path f1 = tempDir.resolve("sess_a.txt");
        Path f2 = tempDir.resolve("sess_b.txt");
        Files.writeString(f1, "# jvm_instance_id=pod-a:pid-1\n" + base, StandardCharsets.UTF_8);
        Files.writeString(f2, "# jvm_instance_id=pod-b:pid-1\n" + base.replace("05:30:00", "05:30:05"),
                StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "CAPTURE_SESSION_IDENTITY".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
    }

    @Test
    void singleDumpDeadlockStillReportedEvenWhenPairedWithIncomparableDump() throws Exception {
        Path deadlockDump = Path.of("fixtures/jstack/bt01_deadlock/dump1.txt");
        Path otherJvmDump = Path.of("fixtures/jstack/bt04_incomparable/jvm_b_dump1.txt");
        JstackReport report = analyzer.analyze(List.of(deadlockDump, otherJvmDump), JstackAnalyzer.Options.defaults());

        assertEquals("INCOMPARABLE", report.comparability().status());
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
        assertFalse(report.confirmedFacts().isEmpty(), "Single-dump verified deadlock must still be reported");
        assertTrue(report.confirmedFacts().stream().anyMatch(f -> "JVM_REPORTED_DEADLOCK".equals(f.code())));
    }
}
