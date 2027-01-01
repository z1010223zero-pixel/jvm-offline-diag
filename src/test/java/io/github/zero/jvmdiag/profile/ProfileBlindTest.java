package io.github.zero.jvmdiag.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProfileBlindTest {
    private static final String STACKS = "fixtures/flame/recursive.folded";
    private static final String TABLE = "fixtures/histo/arrays.txt";
    @TempDir Path dir;

    private JsonNode cli(String path, String... options) throws Exception {
        var args = new ArrayList<String>();
        if (path.endsWith(".folded")) args.addAll(List.of("flame", "--event", "cpu", "--unit", "samples"));
        else args.add("histo");
        args.add(path);
        args.addAll(List.of(options));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = Main.run(args.toArray(String[]::new), new PrintStream(out), new PrintStream(err));
        assertEquals(0, exit, err.toString());
        assertEquals(0, err.size());
        JsonNode report = new ObjectMapper().readTree(out.toByteArray());
        assertEquals("1.0.0", report.get("schema_version").asText());
        assertEquals(args.get(0), report.get("source_type").asText());
        if (args.get(0).equals("histo")) {
            assertTrue(report.get("confirmed_leak").isBoolean());
            assertFalse(report.get("confirmed_leak").asBoolean());
            assertEquals("RETENTION_UNSUPPORTED", report.at("/refusals/0/code").asText());
            assertTrue(report.at("/refusals/0/reason").asText().contains("Eclipse MAT or Jifa"));
        }
        if (!report.get("truncation_summary").isNull()) {
            assertEquals(out.size(), report.at("/truncation_summary/actual_bytes").asInt());
            assertTrue(out.size() <= report.at("/truncation_summary/max_bytes").asInt());
        }
        return report;
    }

    @Test void recursiveStacksAndNonAdjacentLeaves() throws Exception {
        var report = cli(STACKS);
        var s = report.get("summary");
        assertEquals(15, s.get("total_samples").asInt());
        assertEquals("app.Main", s.at("/top_inclusive/0/frame").asText());
        assertEquals(14, s.at("/top_inclusive/0/samples").asInt());
        assertEquals(11, s.at("/top_inclusive/1/samples").asInt());
        assertEquals("app.Work", s.at("/top_self/0/frame").asText());
        assertEquals(8, s.at("/top_self/0/samples").asInt());
        var ev = report.get("evidence").get(s.at("/top_self/0/evidence_id").asText());
        assertEquals("[1,4]", ev.get("raw_line_range").toString());
        assertEquals("f0", ev.get("source_file_id").asText());
        assertEquals(1, cli(STACKS, "--top", "1").at("/summary/top_self").size());
    }

    @Test void rawDescriptorsModulesAndTotals() throws Exception {
        var report = cli(TABLE);
        var s = report.get("summary");
        assertEquals(18, s.get("total_instances").asLong());
        assertEquals(448, s.get("total_bytes").asLong());
        assertTrue(s.get("totals_reconciled").asBoolean());
        assertEquals("java.lang.String", s.at("/top_classes/1/class_name").asText());
        assertEquals("[[Lapp.Widget;", s.at("/top_classes/2/class_name").asText());
        assertEquals(240, s.at("/top_classes/0/bytes").asLong());
        assertEquals(10, s.at("/top_classes/0/instances").asLong());
        assertEquals("h0", report.at("/inputs/0/source_file_id").asText());
        assertEquals("[6,6]", report.get("evidence").get(s.get("total_evidence_id").asText())
                .get("raw_line_range").toString());
        assertEquals(448, cli(TABLE, "--top", "1").at("/summary/total_bytes").asLong());
    }

    @Test void mismatchRefusesReconciliation() throws Exception {
        var report = cli("fixtures/histo/mismatch.txt");
        assertEquals("TOTAL_MISMATCH", report.at("/refusals/1/code").asText());
        assertFalse(report.at("/summary/totals_reconciled").asBoolean());
    }

    @Test void realJdk17HistogramPassesAndDisorderedBytesRefused() throws Exception {
        // Real HotSpot JDK 17.0.21.1 jcmd GC.class_histogram positive control (with equal-bytes ties).
        var real = cli("fixtures/histo/jdk17_real_histo.txt");
        assertTrue(real.at("/summary/totals_reconciled").asBoolean());
        assertEquals(1061176L, real.at("/summary/total_bytes").asLong());
        assertEquals("[B", real.at("/summary/top_classes/0/class_name").asText());

        // DOT-019 negative control: inverted bytes (16B then 1600B) with --top 1 must refuse INVALID_INPUT.
        Path inverted = Files.writeString(dir.resolve("inverted.txt"),
                "num #instances #bytes class name\n1: 1 16 app.Small\n2: 1 1600 app.Big\nTotal 2 1616\n");
        var invReport = cli(inverted.toString(), "--top", "1");
        assertTrue(invReport.get("summary").isNull());
        assertTrue(invReport.get("evidence").isEmpty());
        assertTrue(invReport.get("refusals").toString().contains("INVALID_INPUT"));

        // DOT-019 negative control: disorder beyond --top 1 (rows 1..2 ok, row 3 > row 2) must also refuse INVALID_INPUT.
        Path lateDisorder = Files.writeString(dir.resolve("late_disorder.txt"),
                "num #instances #bytes class name\n1: 1 1600 app.A\n2: 1 16 app.B\n3: 1 32 app.C\nTotal 3 1648\n");
        var lateReport = cli(lateDisorder.toString(), "--top", "1");
        assertTrue(lateReport.get("summary").isNull());
        assertTrue(lateReport.get("evidence").isEmpty());
        assertTrue(lateReport.get("refusals").toString().contains("INVALID_INPUT"));
    }

    @ParameterizedTest @ValueSource(strings = {"fixtures/flame/malformed.folded", "fixtures/histo/malformed.txt"})
    void malformedWithholdsPartialResults(String path) throws Exception {
        var report = cli(path);
        assertTrue(report.get("summary").isNull());
        assertTrue(report.get("evidence").isEmpty());
        assertTrue(report.get("refusals").toString().contains("INVALID_INPUT"));
    }

    @ParameterizedTest @ValueSource(strings = {STACKS, TABLE})
    void limitsAndExactBudget(String path) throws Exception {
        for (var flag : List.of("--max-file-bytes", "--max-lines")) {
            var limit = cli(path, flag, "1");
            assertTrue(limit.at("/inputs/0/file_hash_sha256").isNull());
            assertTrue(limit.get("refusals").toString().contains("INPUT_LIMIT_EXCEEDED"));
        }
        var pruned = cli(path, "--max-bytes", "1100");
        assertFalse(pruned.get("budget_exceeded").asBoolean());
        assertTrue(pruned.get("evidence").size() < 4);
        assertEquals("ranking_tail", pruned.at("/truncation_summary/pruned_sections/0").asText());
        var compact = cli(path, "--max-bytes", "800");
        assertTrue(compact.get("budget_exceeded").asBoolean());
        assertTrue(compact.get("summary").isNull());
        assertTrue(compact.get("evidence").isEmpty());
        assertTrue(compact.get("refusals").toString().contains("BUDGET_EXCEEDED"));
    }

    @Test void multibyteRankingFitsAcrossDecimalBoundary() throws Exception {
        Path path = dir.resolve("large.folded");
        var input = new StringBuilder();
        for (int i = 0; i < 100; i++) input.append("app.処理").append(i).append(" 1\n");
        Files.writeString(path, input);
        for (int cap : List.of(9999, 10500)) {
            var report = cli(path.toString(), "--top", "100", "--max-bytes", Integer.toString(cap));
            assertEquals(100, report.at("/summary/total_samples").asInt());
            int measured = report.at("/truncation_summary/actual_bytes").asInt();
            assertTrue(measured > cap - 300);
            assertEquals(cap >= 10000, measured >= 10000);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"s.folded", "h.txt"})
    void redactionArrivalAndPreservation(String file) throws Exception {
        Path path = dir.resolve(file);
        Files.writeString(path, file.endsWith(".folded") ? "app.Safe;token=MarkerSecret 5\n"
                : "num #instances #bytes class name\n1: 2 48 token=MarkerSecret\n2: 1 24 app.Safe\nTotal 3 72\n");
        assertTrue(cli(path.toString(), "--no-redact").toString().contains("MarkerSecret"));
        for (var report : List.of(cli(path.toString()), cli(path.toString(), "--redact"))) {
            assertTrue(report.toString().contains("app.Safe"));
            assertFalse(report.toString().contains("MarkerSecret"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"flame x", "flame x --unit samples", "flame x --event cpu",
            "flame x --event invalid --unit samples", "flame x --event cpu --unit --redact",
            "histo x y", "histo x --event alloc", "histo x --top 0",
            "histo fixtures/histo/arrays.txt --max-bytes 1",
            "flame fixtures/flame/recursive.folded --unit ns --event wall --max-bytes 1"})
    void usageHasNoJson(String command) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(2, Main.run(command.split(" "), new PrintStream(out), new PrintStream(err)));
        assertEquals(0, out.size());
        assertTrue(err.size() > 0);
    }
}
