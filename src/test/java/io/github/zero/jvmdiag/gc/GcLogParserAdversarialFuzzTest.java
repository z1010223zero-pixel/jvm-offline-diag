package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class GcLogParserAdversarialFuzzTest extends GcTestSupport {
    private static final String START = "[1s][info][gc,start] GC(7) Pause Young (Normal)\n";
    private static final String END = "[1.002s][info][gc] GC(7) Pause Young (Normal) 50M->10M(128M) 2ms\n";

    private GcReport checked(int cap, Path... files) throws Exception {
        var analyzer = new GcAnalyzer(mapper);
        var options = new GcAnalyzer.Options(true, cap, 30, 1_000_000, 5000);
        var report = analyzer.analyze(List.of(files), options);
        String json = mapper.writeValueAsString(report);
        assertEquals(json, mapper.writeValueAsString(analyzer.analyze(List.of(files), options)));
        int bytes = json.getBytes(UTF_8).length;
        assertTrue(bytes <= cap);
        if (report.truncationSummary() != null) assertEquals(bytes, report.truncationSummary().actualBytes());
        assertEquals("1.0.0", mapper.readTree(json).path("schema_version").asText());
        assertEquals(List.of(), new GcSemanticValidator(mapper).validate(report, cap));
        return report;
    }

    @Test void mixedDecoratorsAndLineEndingsPreserveSeriesAndByteCounts() throws Exception {
        for (String newline : List.of("\r\n", "\n", "\r")) {
            String text = ("\ufeff" + HEADER + START
                    + "[1001ms][42][43][info][gc,heap   ] GC(7) Humongous regions: 7->2\n"
                    + "[1001ms][42][44][gc,metaspace] GC(7) Metaspace: 2M(3M)->512K(3M) NonClass: 1M\n"
                    + "[1.001s][gc] GC(7) To-space exhausted\n" + END).replace("\n", newline);
            var file = log(text);
            var event = new GcLogParser().parse(file, "g1", 4096, 6).events().get(0);
            assertEquals(2, event.deltas().get("Humongous").after());
            assertEquals(0.5, event.deltas().get("Metaspace").after());
            var r = checked(12288, file);
            assertEquals(Files.size(file), r.inputs().get(0).byteSize());
            assertEquals(6, r.inputs().get(0).lineCount());
            assertEquals(2, r.summary().stwPauseTotalMs());
            assertEquals("JVM_REPORTED_TO_SPACE_EXHAUSTED", r.confirmedFacts().get(0).code());
        }
    }

    @Test void malformedDetailsCannotOverwriteValidDeltas() throws Exception {
        var file = log(HEADER + START + """
                [1s][gc,heap] GC(7) Humongous regions: 7->2
                [1s][gc,heap] GC(7) Humongous regions: 7->3.5
                [1s][gc,heap] GC(7) Humongous regions: 7->%s
                [1s][gc,metaspace] GC(7) Metaspace: 2M(3M)->1M(3M)
                [1s][gc,metaspace] GC(7) Metaspace: 2M(NaN)->7M(9M)
                [1s][gc,metaspace] GC(7) Metaspace: 2M->8MBroken
                [1s][gc] GC(7) To-space exhauste
                """.formatted("9".repeat(400)) + END);
        var deltas = new GcLogParser().parse(file, "g1", 4096, 20).events().get(0).deltas();
        assertAll(() -> assertEquals(2, deltas.get("Humongous").after()),
                () -> assertEquals(1, deltas.get("Metaspace").after()),
                () -> assertTrue(checked(12288, file).confirmedFacts().isEmpty()));
    }

    @Test void markerClassificationIgnoresDecoratorText() throws Exception {
        var r = checked(12288, log(HEADER + START
                + "[1s][To-space exhausted][gc] GC(7) Evacuation Failure\n" + END));
        assertEquals(List.of("JVM_REPORTED_EVACUATION_FAILURE"),
                r.confirmedFacts().stream().map(GcReport.Finding::code).toList());
    }

    @Test void markerFactCodeIsPreservedWhenRedactionCoversTrailingLine() throws Exception {
        // DOT-032 + DOT-033 + DOT-035 regression: synthetic, secret-free truncated PEM markers across decorators and
        // multi-line start/end excerpts must be redacted conservatively without narrowing full-line or
        // multi-line redaction boundaries, while preserving parsed MarkerKind, line ranges, and validator closure.
        String pemBegin = "-".repeat(5) + "BEGIN PRIVATE KEY" + "-".repeat(5);
        String pemEnd = "-".repeat(5) + "END PRIVATE KEY" + "-".repeat(5);
        String m1 = "SYNTH_PEM_ALPHA_9991";
        String m2 = "SYNTH_PEM_BETA_9992";
        String m3 = "SYNTH_PEM_MULTILINE_9993";
        String m4 = "SYNTH_PEM_PENDING_9994";
        String m5 = "SYNTH_PEM_INCOMPLETE_9995";
        String m6 = "SYNTH_SINGLE_CAUSE_9996";
        String m7 = "SYNTH_PAIRED_END_CAUSE_9997";
        var complete = log(HEADER + START
                + "[1s][" + pemBegin + "][" + m1 + "][gc] GC(7) To-space exhausted\n"
                + "[1s][" + pemBegin + "][" + m2 + "][gc] GC(7) Evacuation Failure\n"
                + END
                + "[2s][info][gc,start] GC(8) Pause Full (" + pemBegin + ")\n"
                + "[2.5s][info][gc] GC(8) Pause Full (" + m3 + " " + pemEnd + ") 90M->20M(128M) 500ms\n"
                + "[3s][" + pemBegin + "][gc] GC(10) Pause Young (Normal) (" + m6 + ") 50M->10M(128M) 2ms\n"
                + "[4s][info][gc,start] GC(11) Pause Full (System.gc())\n"
                + "[4.5s][" + pemBegin + "][gc] GC(11) Pause Full (" + m7 + ") 90M->20M(128M) 500ms\n");
        var pending = log(HEADER
                + "[1s][" + pemBegin + "][" + m4 + "][gc] GC(8) To-space exhausted\n"
                + "[1.002s][info][gc] GC(8) Pause Young (Normal) 50M->10M(128M) 2ms\n");
        var incomplete = log(HEADER
                + "[1s][" + pemBegin + "][" + m5 + "][gc] GC(9) Pause Young (Normal)\n");
        var analyzer = new GcAnalyzer(mapper);
        var validator = new GcSemanticValidator(mapper);
        var cases = List.of(
                new Object[]{complete, List.of("JVM_REPORTED_TO_SPACE_EXHAUSTED", "JVM_REPORTED_EVACUATION_FAILURE", "JVM_REPORTED_FULL_GC", "JVM_REPORTED_FULL_GC"),
                        List.of(m1, m2, m3, m6, m7), List.of(List.of(3, 3), List.of(4, 4), List.of(6, 7), List.of(9, 10))},
                new Object[]{pending, List.of("JVM_REPORTED_TO_SPACE_EXHAUSTED"),
                        List.of(m4), List.of(List.of(2, 2))},
                new Object[]{incomplete, List.of(), List.of(m5), List.of()});
        for (var c : cases) {
            Path file = (Path) c[0];
            @SuppressWarnings("unchecked") List<String> expectedFacts = (List<String>) c[1];
            @SuppressWarnings("unchecked") List<String> markers = (List<String>) c[2];
            @SuppressWarnings("unchecked") List<List<Integer>> expectedRanges = (List<List<Integer>>) c[3];

            var unredacted = analyzer.analyze(List.of(file), new GcAnalyzer.Options(false, 12288, 30, 1_000_000, 5000));
            String unredactedJson = mapper.writeValueAsString(unredacted);
            assertEquals(List.of(), validator.validate(unredacted, 12288));
            assertEquals(expectedFacts, unredacted.confirmedFacts().stream().map(GcReport.Finding::code).toList());
            for (String marker : markers) assertTrue(unredactedJson.contains(marker), "marker must reach unredacted output: " + marker);

            for (int cap : List.of(12288, 900)) {
                var redacted = analyzer.analyze(List.of(file), new GcAnalyzer.Options(true, cap, 30, 1_000_000, 5000));
                String redactedJson = mapper.writeValueAsString(redacted);
                assertTrue(redactedJson.getBytes(UTF_8).length <= cap);
                assertEquals(List.of(), validator.validate(redacted, cap));
                for (String marker : markers) assertFalse(redactedJson.contains(marker), "marker leaked in redacted output: " + marker);
                assertFalse(redactedJson.contains(pemBegin), redactedJson);
                assertFalse(redactedJson.contains(pemEnd), redactedJson);
                if (cap == 12288) {
                    assertEquals(expectedFacts, redacted.confirmedFacts().stream().map(GcReport.Finding::code).toList());
                    for (int i = 0; i < expectedRanges.size(); i++) {
                        var ev = redacted.evidence().get(redacted.confirmedFacts().get(i).evidenceIds().get(0));
                        assertEquals(expectedRanges.get(i), ev.rawLineRange());
                        assertTrue(ev.excerpt().contains("[REDACTED_SECRET]"), ev.excerpt());
                    }
                }
            }
        }
        // Same-budget partial pruning control (DOT-033): verify markers still reach unredacted output when
        // gc_causes_top is pruned under a mid-sized cap, and disappear at that exact same cap when redacted.
        var unredFull = analyzer.analyze(List.of(complete), new GcAnalyzer.Options(false, 12288, 30, 1_000_000, 5000));
        int midCap = mapper.writeValueAsString(unredFull).getBytes(UTF_8).length - 20;
        var unredMid = analyzer.analyze(List.of(complete), new GcAnalyzer.Options(false, midCap, 30, 1_000_000, 5000));
        var redMid = analyzer.analyze(List.of(complete), new GcAnalyzer.Options(true, midCap, 30, 1_000_000, 5000));
        assertFalse(unredMid.budgetExceeded());
        assertNotNull(unredMid.truncationSummary());
        String unredMidJson = mapper.writeValueAsString(unredMid);
        String redMidJson = mapper.writeValueAsString(redMid);
        assertEquals(List.of(), validator.validate(unredMid, midCap));
        assertEquals(List.of(), validator.validate(redMid, midCap));
        for (String marker : List.of(m1, m2, m3, m6, m7)) {
            assertTrue(unredMidJson.contains(marker), "marker must still reach mid-budget unredacted JSON: " + marker);
            assertFalse(redMidJson.contains(marker), "marker leaked in mid-budget redacted JSON: " + marker);
        }

        // DOT-035 regression: swapping evidence_ids between adjacent redacted TO_SPACE_EXHAUSTED and
        // EVACUATION_FAILURE facts on the same gc_id must be rejected by GcSemanticValidator.
        var redFull = analyzer.analyze(List.of(complete), new GcAnalyzer.Options(true, 12288, 30, 1_000_000, 5000));
        var toSpace = redFull.confirmedFacts().get(0);
        var evacFail = redFull.confirmedFacts().get(1);
        assertEquals("TO_SPACE_EXHAUSTED", redFull.evidence().get(toSpace.evidenceIds().get(0)).gcEventType());
        assertEquals("EVACUATION_FAILURE", redFull.evidence().get(evacFail.evidenceIds().get(0)).gcEventType());
        var swappedFacts = List.of(
                new GcReport.Finding(toSpace.code(), toSpace.summary(), toSpace.details(), evacFail.evidenceIds()),
                new GcReport.Finding(evacFail.code(), evacFail.summary(), evacFail.details(), toSpace.evidenceIds()),
                redFull.confirmedFacts().get(2),
                redFull.confirmedFacts().get(3));
        var swappedReport = new GcReport(redFull.schemaVersion(), redFull.toolVersion(), redFull.sourceType(),
                redFull.redacted(), redFull.budgetExceeded(), redFull.truncationSummary(), redFull.inputs(),
                redFull.comparability(), swappedFacts, redFull.signals(), redFull.refusals(),
                redFull.summary(), redFull.evidence(), redFull.parseWarnings());
        var swapErrors = validator.validate(swappedReport, 12288);
        assertTrue(swapErrors.stream().anyMatch(e -> e.contains("JVM_REPORTED_TO_SPACE_EXHAUSTED")), swapErrors.toString());
        assertTrue(swapErrors.stream().anyMatch(e -> e.contains("JVM_REPORTED_EVACUATION_FAILURE")), swapErrors.toString());
    }

    @Test void brokenSummaryCannotBorrowAnotherDuration() throws Exception {
        for (String bad : List.of("-1", "NaN", "Infinity", "1e999", "1.2.3", "9".repeat(400))) {
            for (String line : List.of(END.replace("10M", bad + "M"), END.replace("2ms\n", bad + "ms\n"),
                    END.replace("2ms\n", bad + "ms 3ms\n"), END.replace("2ms\n", "2ms " + bad + "ms\n"))) {
                var r = checked(12288, log(HEADER + START + line));
                refused(r, "TRUNCATED_LOG");
                assertEquals(0, r.summary().completeEvents());
            }
        }
    }

    @Test void seededTruncationsAcrossUnifiedLogLayouts() throws Exception {
        var random = new Random(93);
        for (int version : List.of(11, 17, 21)) {
            String prefix = switch (version) {
                case 11 -> "[0.001s][info]";
                case 17 -> "[2026-01-01T00:00:00.001+0000][1ms][42][43][info]";
                default -> "[1ms][debug][42]";
            };
            String header = HEADER + prefix + "[gc,init] Version: " + version + ".0.2\n";
            for (int i = 0; i < 12; i++) {
                String line = END.replace("[1.002s][info]", prefix).stripTrailing();
                String cut = line.substring(0, random.nextInt(line.length()));
                var r = checked(12288, log(header + START + cut));
                assertEquals(0, r.summary().completeEvents());
                refused(r, "TRUNCATED_LOG");
            }
        }
    }

    @Test void rotatedUnicodeFactsFitOrYieldCompactRefusal() throws Exception {
        var first = log(HEADER + pause(1, MIXED, 10));
        var second = log(pause(2, MIXED, 20) + pause(3, MIXED, 30) + pause(4, MIXED, 40));
        assertEquals(4, checked(12288, second, first).summary().series().get(0).eventCount());
        var many = new StringBuilder(HEADER);
        for (int i = 1; i <= 100; i++) many.append(pause(i, "Full (中文🔥)", 10));
        var file = log(many.toString());
        for (int cap : List.of(512, 2048, 12288)) {
            var r = checked(cap, file);
            assertTrue(r.budgetExceeded());
            refused(r, "BUDGET_EXCEEDED");
        }
    }
}
