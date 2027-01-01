package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

class ProfileAndGcAdversarialMatrixTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String HEADER = " num     #instances         #bytes  class name";
    private static final String G1 = "[0s][info][gc] Using G1\n";
    @TempDir Path dir;

    private Path input(String data) throws Exception {
        return Files.writeString(Files.createTempFile(dir, "privateCapture", ".txt"), data);
    }

    private byte[] run(int expected, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = Main.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
        assertEquals(expected, status, err.toString(UTF_8));
        if (expected == 0) assertEquals("", err.toString(UTF_8));
        else {
            assertEquals(0, out.size());
            assertTrue(err.toString(UTF_8).contains("--max-bytes"));
        }
        return out.toByteArray();
    }

    private JsonNode report(String command, String data, String... options) throws Exception {
        var args = new ArrayList<>(List.of(command, input(data).toString()));
        if (command.equals("flame")) args.addAll(List.of("--event", "cpu", "--unit", "samples"));
        args.addAll(List.of(options));
        var result = JSON.readTree(run(0, args.toArray(String[]::new)));
        assertEquals(command, result.get("source_type").asText());
        return result;
    }

    private static void refusal(JsonNode report, String code) {
        assertTrue(report.get("refusals").findValuesAsText("code").contains(code), report::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {" \t\n  ", "noCount", "a abc", "a 0", "a -1", "a +1",
            "a 9223372036854775808", "a 9223372036854775807\nb 1", ";a 1", "a; 1", "ok 1\na;;b 2"})
    void invalidStacksDiscardPartialResults(String data) throws Exception {
        var r = report("flame", data);
        refusal(r, "INVALID_INPUT");
        assertTrue(r.get("summary").isNull());
        assertTrue(r.get("evidence").isEmpty());
    }

    @Test void recursionCountsOncePerStackAndPreservesJvmNames() throws Exception {
        String lambda = "服务.Work$$Lambda$42/0x000001.run";
        String proxy = "jdk.proxy2.$Proxy9.invoke";
        var s = report("flame", "root;".repeat(10000) + lambda + " ; " + proxy
                + "\t2147483648\nroot;" + lambda + " 1").get("summary");
        assertEquals(2147483649L, s.get("total_samples").longValue());
        assertEquals(List.of("root", lambda, proxy), s.get("top_inclusive").findValuesAsText("frame"));
        assertEquals(2147483649L, s.at("/top_inclusive/0/samples").longValue());
        assertEquals(List.of(proxy, lambda), s.get("top_self").findValuesAsText("frame"));
        assertEquals(2147483648L, s.at("/top_self/0/samples").longValue());
    }

    @Test void redactsBothRankingsAndOmitsInputPaths() throws Exception {
        var r = report("flame", "safe;token=privateValue;/home/privateUser/code 5\n"
                + "C:\\Users\\privateOwner\\file;ghp_0123456789abcdef 7");
        String json = r.toString();
        for (String raw : List.of("privateValue", "privateUser", "privateOwner", "privateCapture",
                "ghp_0123456789abcdef", "/home/", "C:\\"))
            assertFalse(json.contains(raw), raw);
        for (String key : List.of("top_self", "top_inclusive")) {
            String frames = r.get("summary").get(key).toString();
            assertTrue(frames.contains("[REDACTED_SECRET]"));
            assertTrue(frames.contains("[REDACTED_PATH]"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " (module)", "jcmd"})
    void histogramHeadersAndDescriptors(String variant) throws Exception {
        boolean jcmd = variant.equals("jcmd");
        String header = jcmd ? "4281:\n" + HEADER + " (module)" : HEADER + variant;
        String suffix = variant.isEmpty() ? "" : " (java.base@21.0.2)";
        var r = report("histo", header + "\n-------------------\n 1:  2  64 [B" + suffix
                + "\n 2: 1 24 [Ljava.lang.String;" + suffix + "\nTotal 3 88");
        var s = r.get("summary");
        assertTrue(s.isObject(), r::toString);
        assertTrue(s.get("totals_reconciled").booleanValue());
        assertEquals(List.of("[B", "[Ljava.lang.String;"), s.get("top_classes").findValuesAsText("class_name"));
        String id = s.at("/top_classes/0/evidence_id").asText();
        assertEquals(jcmd ? 4 : 3, r.get("evidence").get(id).get("raw_line_range").get(0).intValue());
        refusal(r, "RETENTION_UNSUPPORTED");
    }

    @Test void totalsRemainExactBeyondDoublePrecision() throws Exception {
        var r = report("histo", HEADER + "\n1: 1 9007199254740992 [B\n2: 1 1 C\nTotal 2 9007199254740992",
                "--top", "1");
        refusal(r, "TOTAL_MISMATCH");
        assertFalse(r.at("/summary/totals_reconciled").booleanValue());
        assertEquals(9007199254740993L, r.at("/summary/total_bytes").longValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1: -1 8 C\nTotal 1 8", "1: 1 -8 C\nTotal 1 8", "1: bad 8 C\nTotal 1 8",
            "1: 1 8 C\nTotal 1 8.0", "1: 1 8 C\nTotal 1 9223372036854775808",
            "1: 1 9223372036854775807 C\n2: 1 1 D\nTotal 2 0",
            "1: 9223372036854775807 8 C\n2: 1 1 D\nTotal 0 9"})
    void malformedHistogram(String body) throws Exception {
        var r = report("histo", HEADER + "\n" + body);
        refusal(r, "INVALID_INPUT");
        assertTrue(r.get("summary").isNull());
        assertTrue(r.get("evidence").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"123:\n456:", "bad:", "0:", "123: trailing"})
    void rejectsSpuriousPreambles(String prefix) throws Exception {
        refusal(report("histo", prefix + "\n" + HEADER + "\n1: 1 8 C\nTotal 1 8"), "INVALID_INPUT");
    }

    private static String pause(int id, int after, String duration) {
        return "[" + (id + 1) + "s][info][gc] GC(" + id + ") Pause Young (Normal) (G1 Evacuation Pause) "
                + "200M->" + after + "M(256M) " + duration;
    }

    private static String log(int... heaps) {
        var data = new StringBuilder(G1);
        for (int i = 0; i < heaps.length; i++) data.append(pause(i, heaps[i], "1ms")).append('\n');
        return data.toString();
    }

    @Test void budgetBoundaryUsesActualUtf8Bytes() throws Exception {
        String file = input(log(80, 86, 90, 96)).toString();
        byte[] full = run(0, "gc", file);
        assertArrayEquals(full, run(0, "gc", file, "--max-bytes", Integer.toString(full.length)));
        byte[] compact = run(0, "gc", file, "--max-bytes", "600");
        var r = JSON.readTree(compact);
        assertTrue(compact.length <= 600);
        assertTrue(r.get("inputs").isEmpty());
        assertEquals(compact.length, r.at("/truncation_summary/actual_bytes").intValue());
        assertTrue(r.get("budget_exceeded").booleanValue());
        assertTrue(r.get("summary").isNull());
        refusal(r, "BUDGET_EXCEEDED");
        // The minimal refusal and both neighboring budgets have three-digit byte counts.
        var exact = JSON.readTree(run(0, "gc", file, "--max-bytes", Integer.toString(compact.length)));
        refusal(exact, "BUDGET_EXCEEDED");
        run(2, "gc", file, "--max-bytes", Integer.toString(compact.length - 1));
        run(2, "gc", file, "--max-bytes", "1");
    }

    @Test void singleEventHasNoRatioOrTrend() throws Exception {
        var r = report("gc", log(80));
        assertEquals("INSUFFICIENT_WINDOW", r.at("/summary/window_status").asText());
        assertTrue(r.at("/summary/non_gc_pause_time_ratio").isNull());
        assertTrue(r.get("signals").isEmpty());
        refusal(r, "INSUFFICIENT_EVIDENCE");
    }

    @Test void growthRequiresAllThresholds() throws Exception {
        for (int[] heaps : List.of(new int[]{80, 88, 96}, new int[]{70, 75, 80, 85},
                new int[]{81, 86, 90, 97}, new int[]{80, 80, 80, 96}, new int[]{80, 90, 85, 96})) {
            var r = report("gc", log(heaps));
            assertEquals("VALID", r.at("/summary/window_status").asText());
            assertTrue(r.get("signals").isEmpty(), r::toString);
        }
        assertEquals(1, report("gc", log(80, 85, 90, 96)).get("signals").size());
    }

    @Test void rotationsAtExactlyThreeQuartersMonotonic() throws Exception {
        var first = input(log(80, 88));
        var last = input(pause(2, 84, "1ms") + "\n" + pause(3, 90, "1ms") + "\n" + pause(4, 96, "1ms"));
        var r = JSON.readTree(run(0, "gc", last.toString(), first.toString()));
        var signal = r.at("/signals/0");
        assertEquals("SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION", signal.path("code").asText(), r::toString);
        assertEquals(0.75, signal.at("/details/monotonic_step_ratio").doubleValue());
        assertEquals(5, signal.at("/details/sample_count").intValue());
        for (var id : signal.get("evidence_ids")) assertTrue(r.get("evidence").has(id.asText()));
    }

    @Test void sharedUptimeHandlesMixedDecoratorsAndZeroDuration() throws Exception {
        var r = report("gc", G1 + "[2026-12-30T00:00:01.000+0000]" + pause(0, 80, "0ms")
                + "\n" + pause(1, 90, "0.000ms"));
        assertEquals("UPTIME", r.at("/summary/window_source").asText());
        assertEquals(1000, r.at("/summary/observation_window_ms").doubleValue());
        assertEquals(2, r.at("/summary/complete_events").intValue());
        assertEquals(1, r.at("/summary/non_gc_pause_time_ratio").doubleValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1ms", "NaNms", "1.2", ""})
    void incompleteTrailingPauseSuppressesTrend(String duration) throws Exception {
        var r = report("gc", log(80, 85, 90, 96) + pause(4, 99, duration));
        refusal(r, "TRUNCATED_LOG");
        assertEquals(4, r.at("/summary/complete_events").intValue());
        assertEquals(1, r.at("/summary/incomplete_events").intValue());
        assertTrue(r.at("/summary/non_gc_pause_time_ratio").isNull());
        assertTrue(r.get("signals").isEmpty());
    }

    @Test void mixedCollectorsWithholdSeries() throws Exception {
        var r = report("gc", log(80, 85, 90, 96) + "[5s][gc] Using Parallel");
        refusal(r, "MIXED_COLLECTORS");
        assertTrue(r.at("/summary/series").isEmpty());
        assertTrue(r.at("/summary/non_gc_pause_time_ratio").isNull());
        assertTrue(r.get("signals").isEmpty());
    }
}
