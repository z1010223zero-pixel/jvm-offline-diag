package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class DeterminismAndBudgetSweepMatrixTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private static Stream<Arguments> cases() {
        return Stream.of(
                List.of("jstack", "fixtures/jstack/bt01_deadlock/dump1.txt"),
                List.of("gc", "fixtures/gc/gc_bt03_full_gc_g1/gc.log"),
                List.of("flame", "fixtures/flame/recursive.folded", "--event", "cpu", "--unit", "samples"),
                List.of("histo", "fixtures/histo/arrays.txt"),
                List.of("bundle", "--jstack", "fixtures/bundle/threads.txt", "--gc", "fixtures/bundle/incident.log",
                        "--flame", "fixtures/bundle/profile.folded", "--flame-event", "cpu", "--flame-unit", "samples",
                        "--histo", "fixtures/bundle/classes.txt"))
                .flatMap(args -> Stream.of(128, 256, 512, 1024, 2048, 4096, 8192, 65536)
                        .map(cap -> Arguments.of(args, cap)));
    }

    private record Result(int exit, byte[] stdout, String stderr) {}

    private static Result run(List<String> args, int cap) {
        var command = new ArrayList<>(args);
        command.addAll(List.of("--max-bytes", Integer.toString(cap)));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = Main.run(command.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8));
        return new Result(exit, out.toByteArray(), err.toString(UTF_8));
    }

    // Each analyzer runs its semantic validator after pruning, before Main writes stdout.
    private static JsonNode report(Result result, String type, int cap) throws Exception {
        assertEquals(0, result.exit(), result.stderr());
        assertEquals("", result.stderr());
        int bytes = result.stdout().length;
        assertTrue(bytes <= cap, () -> bytes + " bytes exceeds " + cap);
        JsonNode root = JSON.readTree(result.stdout());
        assertEquals(type, root.path("source_type").asText());
        if (root.hasNonNull("truncation_summary")) {
            assertEquals(cap, root.at("/truncation_summary/max_bytes").asInt());
            assertEquals(bytes, root.at("/truncation_summary/actual_bytes").asInt());
        }
        return root;
    }

    @ParameterizedTest(name = "{0} cap={1}")
    @MethodSource("cases")
    void repeatedRunsAreByteIdenticalAndClosed(List<String> args, int cap) throws Exception {
        var first = run(args, cap);
        var second = run(args, cap);
        assertEquals(first.exit(), second.exit());
        assertArrayEquals(first.stdout(), second.stdout());
        assertEquals(first.stderr(), second.stderr());
        if (first.exit() == 2) {
            assertEquals(0, first.stdout().length);
            assertTrue(first.stderr().matches("Argument error: (?:--max-bytes|max_bytes=" + cap
                    + ") .*minimal .*\\R"), first.stderr());
            assertTrue(cap < 8192, "A generous cap must allow a report");
            return;
        }
        var root = report(first, args.get(0), cap);
        if (cap == 65536) {
            assertFalse(root.path("budget_exceeded").asBoolean());
            if (args.get(0).equals("bundle")) assertEquals(4, root.path("reports").size());
            else assertFalse(root.path("evidence").isEmpty());
        }
    }

    @Test
    void duplicateStacksShareOneRangeAcrossBlankLinesAndRankings(@TempDir Path dir) throws Exception {
        String stack = "入口;工作😀 7\n";
        Path file = Files.writeString(dir.resolve("samples.folded"), "\n" + stack + " \t\n" + stack);
        var args = List.of("flame", file.toString(), "--event", "cpu", "--unit", "samples");
        var full = run(args, 8192);
        var root = report(full, "flame", 8192);
        assertEquals(14, root.at("/summary/total_samples").asInt());
        assertEquals("工作😀", root.at("/summary/top_self/0/frame").asText());
        assertEquals(1, root.path("evidence").size());
        assertEquals("[2,4]", root.at("/evidence/ev-f0-2-4/raw_line_range").toString());
        for (var id : root.path("summary").findValues("evidence_id")) assertEquals("ev-f0-2-4", id.asText());

        int exact = full.stdout().length;
        var fitted = run(args, exact);
        report(fitted, "flame", exact);
        assertArrayEquals(full.stdout(), fitted.stdout());
        var smaller = report(run(args, exact - 1), "flame", exact - 1);
        assertTrue(smaller.hasNonNull("truncation_summary"));
    }

    @Test
    void histogramKeepsPhysicalLineNumbersAtTheLineLimit(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("classes.txt"),
                "\n".repeat(499_997) + "num #instances #bytes class name\n1: 2 64 示例\nTotal 2 64\n");
        var args = List.of("histo", file.toString(), "--max-lines", "500000");
        var root = report(run(args, 8192), "histo", 8192);
        assertEquals(500_000, root.at("/inputs/0/line_count").asInt());
        assertEquals("ev-h0-499999-499999", root.at("/summary/top_classes/0/evidence_id").asText());
        assertEquals("ev-h0-500000-500000", root.at("/summary/total_evidence_id").asText());
        assertEquals(2, root.path("evidence").size());

        Files.writeString(file, "\n", java.nio.file.StandardOpenOption.APPEND);
        var limited = report(run(args, 8192), "histo", 8192);
        assertTrue(limited.findValuesAsText("code").contains("INPUT_LIMIT_EXCEEDED"));
        assertTrue(limited.path("evidence").isEmpty());
    }
}
