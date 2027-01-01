package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.bundle.BundleSemanticValidator;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class BundleAndGcTrendEdgeMatrixTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String META = "# host=node\n# jvm_instance_id=vm\n# capture_timestamp=2026-01-01T10:00:00Z\n";
    private static final String HEADER = "num #instances #bytes class name\n-------------------------------\n";
    private static final String G1 = "[0s][info][gc] Using G1\n";
    private static final String FLAME = META + "root;app.Widget.run 8\n";
    private static final String HISTO = META + "42424:\n" + HEADER + "1: 1 16 app.Widget\nTotal 1 16\n";
    private static final String STACK = META + "# pid=42424\n" + """
            2026-01-01 10:00:00
            Full thread dump OpenJDK 64-Bit Server VM (17 mixed mode):

            "worker" #1 prio=5 tid=0x01 nid=0x10 waiting for monitor entry
               java.lang.Thread.State: BLOCKED (on object monitor)
                    at app.Widget.run(Widget.java:12)
                    - waiting to lock <0x22> (a java.lang.Object)
                    - locked <0x11> (a java.lang.Object)

            "other" #2 prio=5 tid=0x02 nid=0x20 waiting for monitor entry
               java.lang.Thread.State: BLOCKED (on object monitor)
                    at app.Widget.run(Widget.java:15)
                    - waiting to lock <0x11> (a java.lang.Object)
                    - locked <0x22> (a java.lang.Object)
            """;
    @TempDir Path dir;

    private String file(String data) throws Exception {
        return Files.writeString(Files.createTempFile(dir, "capture", ".txt"), data).toString();
    }

    private byte[] run(int expected, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(expected, Main.run(args, new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8)), err.toString(UTF_8));
        if (expected == 0) assertEquals("", err.toString(UTF_8));
        else {
            assertEquals(0, out.size());
            assertTrue(err.toString(UTF_8).contains("--max-bytes"));
        }
        return out.toByteArray();
    }

    private JsonNode report(String... args) throws Exception {
        return JSON.readTree(run(0, args));
    }

    private static String pause(int i) {
        return "[" + (i + 1) + "s][info][gc] GC(" + i + ") Pause Young (Normal) (G1 Evacuation Pause) 200M->"
                + (20 + 10 * i) + "M(256M) 2ms\n";
    }

    private JsonNode incident(String kinds, String newline) throws Exception {
        var args = new ArrayList<>(List.of("bundle", "--jstack", file(STACK.replace("\n", newline))));
        for (String kind : kinds.split(",")) {
            String text = switch (kind) {
                case "gc" -> META + G1 + pause(0);
                case "flame" -> FLAME;
                case "histo" -> HISTO;
                default -> throw new AssertionError(kind);
            };
            args.addAll(List.of("--" + kind, file(text.replace("\n", newline))));
            if (kind.equals("flame")) args.addAll(List.of("--flame-event", "cpu", "--flame-unit", "samples"));
        }
        return report(args.toArray(String[]::new));
    }

    @ParameterizedTest @ValueSource(strings = {"gc", "flame", "histo", "gc,flame,histo"})
    void artifactSetsKeepLinksAcrossLineEndings(String kinds) throws Exception {
        var lf = incident(kinds, "\n");
        var crlf = incident(kinds, "\r\n");
        var expected = List.of(("jstack," + kinds).split(","));
        for (var r : List.of(lf, crlf)) {
            assertEquals(expected, r.path("reports").findValuesAsText("source_type"));
            assertEquals("COMPARABLE", r.at("/comparability/status").asText());
            assertEquals("CO_OBSERVED_ARTIFACTS", r.at("/signals/0/code").asText());
            assertEquals(expected.size(), r.at("/signals/0/evidence_ids").size());
            assertEquals(expected.size() == 4 ? "SHARED_PROFILE_CLASS" : "ARTIFACT_SET",
                    r.at("/signals/0/basis").asText());
        }
        assertEquals(lf.path("signals"), crlf.path("signals"));
        assertNotEquals(lf.at("/reports/0/inputs/0/file_hash_sha256"), crlf.at("/reports/0/inputs/0/file_hash_sha256"));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void nativePidConflictSurvivesMinimalBudget(boolean histoFirst) throws Exception {
        String histo = file(HISTO.replace("42424:", "98989:"));
        String gc = file((META + G1 + pause(0)).replace("[info]", "[42424][77][info]"));
        String[] args = {"bundle", histoFirst ? "--histo" : "--gc", histoFirst ? histo : gc,
                histoFirst ? "--gc" : "--histo", histoFirst ? gc : histo, "--max-bytes", "65536"};
        var full = report(args);
        assertEquals(2, full.path("reports").size());
        assertFalse(full.toString().contains("98989"));
        assertEquals("INCOMPARABLE", full.at("/comparability/status").asText());
        assertTrue(full.path("signals").isEmpty());
        args[6] = "512";
        int min = run(0, args).length;
        args[6] = Integer.toString(min);
        byte[] bytes = run(0, args);
        assertEquals(min, bytes.length);
        var compact = JSON.readTree(bytes);
        BundleSemanticValidator.validate(JSON, compact, min);
        assertEquals(List.of("CROSS_ARTIFACT_INCOMPARABLE", "BUDGET_EXCEEDED"),
                compact.path("refusals").findValuesAsText("code"));
        args[6] = Integer.toString(min - 1);
        run(2, args);
    }

    @Test void duplicateGcCannotCorroborateStack() throws Exception {
        String gc = file(META + G1 + pause(0));
        var r = report("bundle", "--jstack", file(STACK), "--gc", gc, gc);
        assertEquals(2, r.at("/reports/1/inputs").size());
        assertEquals("INCOMPARABLE", r.at("/reports/1/comparability/status").asText());
        assertEquals("CROSS_ARTIFACT_INCOMPARABLE", r.at("/refusals/0/code").asText());
        assertTrue(r.path("signals").isEmpty());
    }

    @Test void sixtySharedClassesProduceOneEvidencePair() throws Exception {
        var args = new ArrayList<>(List.of("bundle", "--max-bytes", "1000000",
                "--flame-event", "cpu", "--flame-unit", "samples"));
        // Bundle ranks ten rows per profile. Keep all sixty matches visible to the linker.
        for (int batch = 0; batch < 6; batch++) {
            var flame = new StringBuilder(META);
            var histo = new StringBuilder(META + HEADER);
            for (int i = 0; i < 10; i++) {
                String name = "app.Widget" + (10 * batch + i);
                flame.append("root;").append(name).append(".run 1\n");
                histo.append(i + 1).append(": 1 16 ").append(name).append('\n');
            }
            args.addAll(List.of("--flame", file(flame.toString()), "--histo", file(histo + "Total 10 160\n")));
        }
        var r = report(args.toArray(String[]::new));
        assertEquals(60, r.findValues("top_self").stream().mapToInt(JsonNode::size).sum());
        assertEquals(60, r.findValues("top_classes").stream().mapToInt(JsonNode::size).sum());
        assertEquals(1, r.path("signals").size());
        assertEquals("SHARED_PROFILE_CLASS", r.at("/signals/0/basis").asText());
        assertEquals(2, r.at("/signals/0/evidence_ids").size());
    }

    @ParameterizedTest @ValueSource(strings = {"ZGC", "The Z Garbage Collector", "Shenandoah", "Serial", "Parallel", "CMS"})
    void unsupportedCollectorIsNotMixedOrTruncated(String collector) throws Exception {
        var r = report("gc", file("[0s][info][gc] Using " + collector + "\n"
                + "[1s][info][gc] GC(0) Pause Full (System.gc()) 80M->10M(128M) 2ms\n"));
        assertEquals("NON_G1", r.at("/comparability/collector_status").asText());
        assertEquals(List.of("UNSUPPORTED_COLLECTOR"), r.path("refusals").findValuesAsText("code"));
        assertTrue(r.path("confirmed_facts").isEmpty());
        assertTrue(r.path("signals").isEmpty());
        assertTrue(r.at("/summary/series").isEmpty());
    }

    @Test void humongousStormIsNotNormalYoungGrowth() throws Exception {
        var log = new StringBuilder(G1);
        for (int i = 0; i < 16; i++) log.append(pause(i).replace("(Normal) (G1 Evacuation Pause)",
                "(Concurrent Start) (G1 Humongous Allocation)"));
        var r = report("gc", file(log.toString()));
        assertEquals("G1_YOUNG_CONCURRENT_START", r.at("/summary/series/0/gc_event_type").asText());
        assertEquals(16, r.at("/summary/gc_causes_top/0/count").asInt());
        assertTrue(r.at("/summary/gc_causes_top/0/cause").asText().contains("Humongous Allocation"));
        assertTrue(r.path("signals").isEmpty());
        assertEquals("INSUFFICIENT_EVIDENCE", r.at("/refusals/0/code").asText());
    }

    @Test void evacuationMarkersBelongToTheClosingPause() throws Exception {
        var r = report("gc", file(G1 + """
                [0.8s][info][gc,start] GC(0) Pause Young (Normal) (G1 Evacuation Pause)
                [0.9s][info][gc] GC(0) To-space exhausted
                [0.9s][info][gc,phases] GC(0) Evacuation Failure
                """ + pause(0)));
        assertEquals(List.of("JVM_REPORTED_TO_SPACE_EXHAUSTED", "JVM_REPORTED_EVACUATION_FAILURE"),
                r.path("confirmed_facts").findValuesAsText("code"));
        for (var fact : r.path("confirmed_facts")) {
            var ev = r.path("evidence").required(fact.at("/evidence_ids/0").asText());
            assertEquals(0, ev.required("gc_id").asInt());
        }
        assertEquals(1, r.at("/summary/complete_events").asInt());
    }

    @Test void markAbortAloneCannotCloseCycleOrCountAsPause() throws Exception {
        String log = G1 + "[1s][info][gc] GC(1) Concurrent Mark Cycle\n"
                + "[2s][info][gc,marking] GC(1) Concurrent Mark Abort\n";
        var open = report("gc", file(log));
        assertTrue(open.path("refusals").findValuesAsText("code").contains("TRUNCATED_LOG"));
        var closed = report("gc", file(log + "[2s][info][gc] GC(1) Concurrent Mark Cycle 1000ms\n"));
        assertEquals(1, closed.at("/summary/complete_events").asInt());
        assertFalse(closed.at("/summary/series/0/is_stw_pause").asBoolean(true));
        assertEquals(0, closed.at("/summary/stw_pause_total_ms").doubleValue());
        assertTrue(closed.path("signals").isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"-1s", "-500ms", "0.5s", "30s"})
    void badUptimeCannotHideBehindMonotonicWallClock(String bad) throws Exception {
        var log = new StringBuilder(G1);
        for (int i = 0; i < 4; i++) log.append("[2026-01-01T00:00:0").append(i + 1).append("Z]").append(pause(i));
        assertEquals(1, report("gc", file(log.toString())).path("signals").size());
        var r = report("gc", file(log.toString().replace("[2s]", "[" + bad + "]")));
        assertEquals("INCOMPARABLE", r.at("/comparability/status").asText());
        assertEquals("INCOMPARABLE_LOGS", r.at("/refusals/0/code").asText());
        assertTrue(r.path("signals").isEmpty());
    }

    @Test void forwardWallClockJumpInvalidatesSteadyUptime() throws Exception {
        var log = new StringBuilder(G1);
        for (int i = 0; i < 4; i++) {
            int second = i + 1 + (i >= 2 ? 4 : 0);
            log.append("[2026-01-01T00:00:0").append(second).append("Z]").append(pause(i));
        }
        var r = report("gc", file(log.toString()));
        assertEquals("INCOMPARABLE", r.at("/comparability/status").asText());
        assertEquals("INCOMPARABLE_LOGS", r.at("/refusals/0/code").asText());
        assertTrue(r.path("signals").isEmpty());
    }

    @Test void rotationsSortByTimeButEvidenceUsesCliIds() throws Exception {
        var args = new ArrayList<>(List.of("gc"));
        for (int i : List.of(5, 9, 2, 0, 7, 6, 4, 3, 8, 1)) {
            args.add(Files.writeString(dir.resolve("gc.log." + i), pause(i)).toString());
        }
        var r = report(args.toArray(String[]::new));
        assertEquals("COMPARABLE", r.at("/comparability/status").asText());
        assertEquals(10, r.at("/summary/complete_events").asInt());
        assertEquals("SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION", r.at("/signals/0/code").asText());
        assertEquals(20, r.at("/summary/series/0/heap_after_mb_first").asInt());
        assertEquals(110, r.at("/summary/series/0/heap_after_mb_last").asInt());
        assertEquals(List.of("ev-g4-1", "ev-g1-1", "ev-g2-1"),
                JSON.convertValue(r.at("/signals/0/evidence_ids"), List.class));
    }
}
