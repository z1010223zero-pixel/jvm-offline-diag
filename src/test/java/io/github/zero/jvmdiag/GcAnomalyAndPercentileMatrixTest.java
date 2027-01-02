package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.gc.GcAnalyzer;
import io.github.zero.jvmdiag.gc.GcLogParser;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GcAnomalyAndPercentileMatrixTest {
    private static final String HEADER = "[0s][info][gc] Using G1\n";
    private final ObjectMapper mapper = new ObjectMapper();
    private final GcAnalyzer analyzer = new GcAnalyzer(mapper);
    private final GcAnalyzer.Options options = GcAnalyzer.Options.defaults();
    @TempDir Path dir;

    private Path log(String text) throws IOException {
        return Files.writeString(Files.createTempFile(dir, "gc", ".log"), text);
    }

    private GcReport analyze(Path... files) throws IOException {
        return analyzer.analyze(List.of(files), options);
    }

    private JsonNode runGcCli(Path... files) throws Exception {
        String[] args = new String[files.length + 1];
        args[0] = "gc";
        for (int i = 0; i < files.length; i++) args[i + 1] = files[i].toString();
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, exit, err.toString(StandardCharsets.UTF_8));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        return mapper.readTree(out.toByteArray());
    }

    private static String young(String time, int id, int after, int duration) {
        return "[" + time + "][info][gc] GC(" + id + ") Pause Young (Normal) 64M->"
                + after + "M(256M) " + duration + "ms\n";
    }

    private static String youngRaw(String time, int id, int after, String durationMs) {
        return "[" + time + "][info][gc] GC(" + id + ") Pause Young (Normal) 64M->"
                + after + "M(256M) " + durationMs + "ms\n";
    }

    @ParameterizedTest
    @CsvSource({"99,50,95,60000", "100,50,95,99", "101,51,96,100"})
    void nearestRanksAroundOneHundred(int n, int p50, int p95, int p99) throws IOException {
        // Descending durations, with the largest sample replaced by a one-minute outlier.
        var input = new StringBuilder(HEADER);
        for (int i = 0; i < n; i++)
            input.append(young((60000 + i * 100) + "ms", i, 32, i == 0 ? 60000 : n - i));
        var file = log(input.toString());
        var summary = analyze(file).summary();
        assertEquals(1, summary.series().size());
        var series = summary.series().get(0);
        assertEquals(n, series.eventCount());
        assertEquals(1, series.pauseMsMin());
        assertEquals(p50, series.pauseMsP50());
        assertEquals(p95, series.pauseMsP95());
        assertEquals(60000, series.pauseMsMax());
        assertEquals(60000 + n * (n - 1) / 2, series.pauseMsTotal());
        assertEquals(series.pauseMsTotal(), summary.stwPauseTotalMs());

        // Frozen v1 has no p99 field. Check the nearest rank against actual parsed samples.
        assertFalse(mapper.valueToTree(series).has("pause_ms_p99"));
        var parsed = new GcLogParser().parse(file, "g1", options.maxFileBytes(), options.maxLines());
        var sorted = parsed.events().stream().mapToDouble(ParsedGcLog.Event::duration).sorted().toArray();
        assertEquals(n, sorted.length);
        assertEquals(p99, sorted[(99 * n - 1) / 100]);
    }

    @Test void zeroPausesStillHaveAnObservationWindow() throws IOException {
        var input = new StringBuilder(HEADER);
        for (int i = 1; i <= 20; i++) input.append(young(i + "ms", i, 32, 0));
        var summary = analyze(log(input.toString())).summary();
        assertEquals(19, summary.observationWindowMs());
        assertEquals(1, summary.nonGcPauseTimeRatio());
        assertEquals(0, summary.stwPauseTotalMs());
        var s = summary.series().get(0);
        assertEquals(20, s.eventCount());
        assertEquals(0, s.pauseMsMin());
        assertEquals(0, s.pauseMsP50());
        assertEquals(0, s.pauseMsP95());
        assertEquals(0, s.pauseMsMax());
        assertEquals(0, s.pauseMsTotal());
        assertEquals(0, s.pauseShareOfWindow());
    }

    @Test void backToBackMillisecondPausesAcrossSecondBoundary() throws IOException {
        var input = new StringBuilder(HEADER);
        for (int i = 1; i <= 1100; i++)
            input.append(young(java.math.BigDecimal.valueOf(i, 3) + "s", i, 32, 1));
        var report = analyze(log(input.toString()));
        assertTrue(report.refusals().isEmpty(), report.refusals().toString());
        var summary = report.summary();
        assertEquals(1100, summary.completeEvents());
        assertEquals(1100, summary.observationWindowMs());
        assertEquals(1100, summary.stwPauseTotalMs());
        assertEquals(0, summary.nonGcPauseTimeRatio());
        var s = summary.series().get(0);
        assertEquals(1100, s.eventCount());
        assertEquals(1, s.pauseMsP95());
        assertEquals(1, s.pauseShareOfWindow());
        assertEquals(2, s.sampleEvidenceIds().size());
    }

    @Test void fractionalAbuttingPausesAvoidBinaryFloatWindowOverflowViaCli() throws Exception {
        // DOT-027 exact counterexample: 60.000s (0.100ms) and 60.001s (1.000ms) abut exactly at 60000.000ms.
        // In IEEE-754 double, 60001.0 - (60000.0 - 0.1) == 1.0999999999985448 < 1.1, which falsely overflowed.
        Path file = log(HEADER
                + youngRaw("60.000s", 1, 32, "0.100")
                + youngRaw("60.001s", 2, 32, "1.000"));
        JsonNode root = runGcCli(file);
        assertEquals("SINGLE_FILE", root.at("/comparability/status").asText());
        assertTrue(root.at("/comparability/checks").toString().contains("\"NO_OVERLAPPING_STW_EVENTS\",\"passed\":true"));
        assertEquals("VALID", root.at("/summary/window_status").asText());
        assertEquals("UPTIME", root.at("/summary/window_source").asText());
        assertEquals(1.1, root.at("/summary/observation_window_ms").asDouble(), 1e-12);
        assertEquals(1.1, root.at("/summary/stw_pause_total_ms").asDouble(), 1e-12);
        assertEquals(0.0, root.at("/summary/non_gc_pause_time_ratio").asDouble(), 1e-12);
        assertEquals(1, root.at("/summary/series").size());
        assertEquals(1.0, root.at("/summary/series/0/pause_share_of_window").asDouble(), 1e-12);
        // Only the growth-eligibility insufficiency refusal (<4 samples) may appear; never window overflow or overlap.
        for (JsonNode r : root.path("refusals")) {
            assertNotEquals("INCOMPARABLE_LOGS", r.path("code").asText());
            assertFalse(r.path("missing_inputs").toString().contains("INVALID_WINDOW_OVERFLOW"), r.toString());
        }
    }

    @Test void fractionalPositiveGapComputesExactNonGcRatioViaCli() throws Exception {
        // Pause 1: [59999.900, 60000.000] (0.100ms), Pause 2: [60000.100, 60001.000] (0.900ms) -> 0.100ms gap.
        Path file = log(HEADER
                + youngRaw("60.000s", 1, 32, "0.100")
                + youngRaw("60.001s", 2, 32, "0.900"));
        JsonNode root = runGcCli(file);
        assertEquals("SINGLE_FILE", root.at("/comparability/status").asText());
        assertEquals("VALID", root.at("/summary/window_status").asText());
        assertEquals(1.1, root.at("/summary/observation_window_ms").asDouble(), 1e-12);
        assertEquals(1.0, root.at("/summary/stw_pause_total_ms").asDouble(), 1e-12);
        assertEquals(0.1 / 1.1, root.at("/summary/non_gc_pause_time_ratio").asDouble(), 1e-12);
        assertEquals(1.0 / 1.1, root.at("/summary/series/0/pause_share_of_window").asDouble(), 1e-12);
    }

    @Test void fractionalTrueMicroOverlapIsRejectedWithoutLooseToleranceViaCli() throws Exception {
        // Pause 1: [59999.900, 60000.000] (0.100ms), Pause 2: [59999.999, 60001.000] (1.001ms) -> true 0.001ms overlap.
        Path file = log(HEADER
                + youngRaw("60.000s", 1, 32, "0.100")
                + youngRaw("60.001s", 2, 32, "1.001"));
        JsonNode root = runGcCli(file);
        assertEquals("INCOMPARABLE", root.at("/comparability/status").asText());
        assertTrue(root.at("/comparability/checks").toString().contains("\"NO_OVERLAPPING_STW_EVENTS\",\"passed\":false"));
        assertTrue(root.path("refusals").toString().contains("INCOMPARABLE_LOGS"), root.path("refusals").toString());
        assertTrue(root.at("/summary/non_gc_pause_time_ratio").isNull());
        assertTrue(root.at("/summary/series").isEmpty());
    }

    @Test void phasesStaySeparateEvenWhenRemarkAndCleanupShareAnId() throws IOException {
        var report = analyze(log(HEADER + """
                [1s][gc] GC(1) Pause Young (Normal) 64M->32M(256M) 1ms
                [2s][gc] GC(2) Pause Young (Mixed) 64M->24M(256M) 2ms
                [3s][gc] GC(3) Concurrent Mark Cycle
                [4s][gc] GC(3) Pause Remark 64M->36M(256M) 4ms
                [5s][gc] GC(3) Pause Cleanup 36M->35M(256M) 8ms
                [6s][gc] GC(3) Concurrent Mark Cycle 3000ms
                [7s][gc] GC(4) Pause Full (G1 Compaction Pause) 64M->16M(256M) 16ms
                """));
        var expected = Map.of("G1_YOUNG_NORMAL", 1, "G1_YOUNG_MIXED", 2, "G1_REMARK", 4,
                "G1_CLEANUP", 8, "G1_FULL", 16);
        assertEquals(31, report.summary().stwPauseTotalMs());
        assertEquals(6, report.summary().series().size());
        for (var s : report.summary().series()) {
            assertEquals(1, s.eventCount());
            if (s.gcEventType().equals("G1_CONCURRENT_MARK_CYCLE")) {
                assertFalse(s.isStwPause());
                assertNull(s.pauseMsTotal());
                assertNull(s.pauseMsP95());
            } else {
                assertTrue(s.isStwPause());
                assertEquals(expected.get(s.gcEventType()).doubleValue(), s.pauseMsTotal());
                assertEquals(s.pauseMsTotal(), s.pauseMsP50());
            }
        }
        assertEquals(List.of("JVM_REPORTED_FULL_GC"),
                report.confirmedFacts().stream().map(GcReport.Finding::code).toList());
        assertTrue(report.signals().isEmpty());
    }

    @Test void postGcHeapAboveBeforeIsPreservedWithoutInferringSustainedGrowth() throws IOException {
        var report = analyze(log(HEADER + young("1s", 1, 32, 1) + young("2s", 2, 96, 1)
                + young("3s", 3, 32, 1) + young("4s", 4, 32, 1)));
        var s = report.summary().series().get(0);
        assertEquals(4, s.eventCount());
        assertEquals(32, s.heapAfterMbFirst());
        assertEquals(96, s.heapAfterMbMax());
        assertEquals(32, s.heapAfterMbLast());
        assertEquals(256, s.heapCapacityMbMax());
        assertTrue(report.signals().isEmpty());
        assertTrue(report.confirmedFacts().isEmpty());
    }

    @Test void overlappingFileWindowsFailEvenWithDisjointPauses() throws IOException {
        var early = log("""
                [2026-12-30T00:00:00.000+0000][91][92][info][gc] Using G1
                [2026-12-30T00:00:02.000+0000][91][92][info][gc] GC(1) Pause Young (Normal) 64M->32M(256M) 5ms
                """);
        var late = log("""
                [2026-12-30T00:00:01.000+0000][91][92][info][gc] Using G1
                [2026-12-30T00:00:03.000+0000][91][92][info][gc] GC(2) Pause Full 64M->16M(256M) 10ms
                """);
        var report = analyze(late, early);
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertEquals(List.of("TIMESTAMP_OR_UPTIME_MONOTONIC"), report.comparability().checks().stream()
                .filter(c -> !c.passed()).map(GcReport.Check::check).toList());
        assertTrue(report.summary().series().isEmpty());
        assertNull(report.summary().nonGcPauseTimeRatio());
    }

    @ParameterizedTest
    @CsvSource({"009,false", "010,true"})
    void rotatedWallClockIntervalsPermitTouchingButRejectOverlap(String millis, boolean touching)
            throws IOException {
        var early = log("""
                [2026-12-30T00:00:00.000+0000][91][92][info][gc] Using G1
                [2026-12-30T00:00:01.000+0000][91][92][info][gc] GC(1) Pause Young (Normal) 64M->32M(256M) 5ms
                """);
        var late = log("""
                [2026-12-30T00:00:01.001+0000][91][92][info][gc] Using G1
                [2026-12-30T00:00:01.%s+0000][91][92][info][gc] GC(2) Pause Full 64M->16M(256M) 10ms
                """.formatted(millis));
        var report = analyze(late, early);
        var checks = report.comparability().checks();
        assertEquals(touching, checks.stream().filter(c -> c.check().equals("NO_OVERLAPPING_STW_EVENTS"))
                .findFirst().orElseThrow().passed());
        assertTrue(checks.stream().filter(c -> !c.check().equals("NO_OVERLAPPING_STW_EVENTS"))
                .allMatch(GcReport.Check::passed), checks.toString());
        if (touching) {
            assertEquals("COMPARABLE", report.comparability().status());
            assertEquals("WALL_CLOCK", report.summary().windowSource());
            assertEquals(15, report.summary().stwPauseTotalMs());
        } else {
            assertEquals("INCOMPARABLE", report.comparability().status());
            assertTrue(report.refusals().stream().anyMatch(r -> r.code().equals("INCOMPARABLE_LOGS")));
            assertNull(report.summary().nonGcPauseTimeRatio());
            assertTrue(report.summary().series().isEmpty());
            assertTrue(report.confirmedFacts().isEmpty());
            assertTrue(report.signals().isEmpty());
        }
    }
}
