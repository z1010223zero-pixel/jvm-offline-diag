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
