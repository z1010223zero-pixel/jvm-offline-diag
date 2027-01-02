package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.model.ParsedDump;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JstackAndHistogramAdversarialEdgeTest {
    private static final String HEADER = "2026-12-31 12:00:00\nFull thread dump OpenJDK (21):\n";
    private static final String HISTO = "num #instances #bytes class name (module)\n----\n";
    @TempDir Path dir;

    private byte[] run(String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(0, Main.run(args, new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8)), () -> err.toString(UTF_8));
        assertEquals(0, err.size());
        return out.toByteArray();
    }

    private JsonNode report(String... args) throws Exception {
        byte[] bytes = run(args);
        assertArrayEquals(bytes, run(args));
        var json = new ObjectMapper().readTree(bytes);
        assertEquals(args[0], json.path("source_type").asText());
        assertEquals(args[0].equals("jstack") ? "1.1.0" : "1.0.0", json.path("schema_version").asText());
        // Keep CLI samples for scripts/validate_schema.py without a build-time Python dependency.
        Path samples = Files.createDirectories(Path.of("target", "edge-reports", args[0]));
        Files.write(Files.createTempFile(samples, "report-", ".json"), bytes);
        return json;
    }

    private ParsedDump parse(Path file) throws Exception {
        return new JstackParser().parse(file, "d1", JstackParser.DEFAULT_MAX_FILE_BYTES,
                JstackParser.DEFAULT_MAX_LINES);
    }

    @Test void truncatedFrameDoesNotBecomeStackEvidence() throws Exception {
        Path file = Files.writeString(dir.resolve("dump"), HEADER + "\"worker\" tid=0x1 nid=1\n"
                + "    at app.Task.run(Task.java:9)\n    - locked <0xab>\n    at app.Task.next(Task.java:");
        var thread = parse(file).threads().get(0);
        assertEquals(List.of("app.Task.run(Task.java:9)"), thread.stackFrames());
        assertEquals(List.of("0xab"), thread.lockedIds());
        var json = report("jstack", file.toString());
        assertTrue(json.path("parse_warnings").toString().contains("line 6"));
        assertTrue(json.required("confirmed_facts").isEmpty());
    }

    @Test void deepMonitorsSurviveTruncatedWaitWithoutInventingAnEdge() throws Exception {
        var body = new StringBuilder(HEADER).append("\"nested\" tid=0x1 nid=1\n");
        for (int i = 1; i <= 2048; i++) {
            body.append("    at app.Task.run(Task.java:2)\n    - locked <0x")
                    .append(Integer.toHexString(i)).append(">\n");
        }
        Path file = Files.writeString(dir.resolve("dump"), body.append("    - waiting to lock <0x1"));
        var thread = parse(file).threads().get(0);
        assertEquals(2048, thread.lockedIds().size());
        assertEquals("0x800", thread.lockedIds().get(2047));
        assertTrue(thread.waitingToLockIds().isEmpty());
        assertTrue(report("jstack", file.toString()).required("confirmed_facts").isEmpty());
    }

    @Test void virtualStackCannotContaminateQuotedPlatformNames() throws Exception {
        String name = "服务 \\\" virtual tid=0xBAD \\\" 🚀";
        Path file = Files.writeString(dir.resolve("dump"), HEADER + "\"" + name + "\" tid=0x1 nid=1\n"
                + "    - locked <0xa>\n#12 \"v\\\"task\" virtual\n    - waiting to lock <0xa>\n"
                + "\"\" tid=0x2 nid=2\n    - locked <0xb>");
        var dump = parse(file);
        assertTrue(dump.virtualThreadMarkers());
        assertEquals(List.of(name, ""), dump.threads().stream().map(ParsedDump.ParsedThread::name).toList());
        assertEquals("0x1", dump.threads().get(0).tid());
        assertTrue(dump.threads().get(0).waitingToLockIds().isEmpty());
        assertEquals(List.of("0xb"), dump.threads().get(1).lockedIds());
        var json = report("jstack", file.toString());
        assertEquals(2, json.at("/summary/total_threads_per_dump/d1").asInt());
        assertTrue(json.required("refusals").findValuesAsText("code").contains("INSUFFICIENT_EVIDENCE"));
    }

    @Test void duplicateSamplesRemainIncomparableAfterPruning() throws Exception {
        var body = new StringBuilder(HEADER);
        for (int i = 1; i <= 100; i++) {
            body.append("\"workerGroup").append(i).append("-thread-1\" tid=0x")
                    .append(i).append(" nid=").append(i).append('\n');
        }
        String file = Files.writeString(dir.resolve("dump"), body).toString();
        var json = report("jstack", file, file, "--max-bytes", "4096");
        assertEquals("INCOMPARABLE", json.at("/comparability/status").asText());
        assertEquals(4096, json.at("/truncation_summary/max_bytes").asInt());
        assertTrue(json.required("signals").isEmpty());
    }

    private JsonNode histogram(String rows) throws Exception {
        return report("histo", Files.writeString(dir.resolve("histo"), HISTO + rows).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1: 1 8 [I\n2: 1 8 [[V\nTotal 2 16",
            "1: 1 8 [Lpkg.Widget;\n2: 1 8 [Lpkg..Widget;\nTotal 2 16"})
    void invalidDescriptorBeyondRankingStillInvalidatesTable(String table) throws Exception {
        Path file = Files.writeString(dir.resolve("histo"), HISTO + table);
        var json = report("histo", file.toString(), "--top", "1");
        assertTrue(json.required("refusals").findValuesAsText("code").contains("INVALID_INPUT"));
        assertTrue(json.required("summary").isNull());
        assertTrue(json.required("evidence").isEmpty());
    }

    @Test void validReferenceArrayDescriptorsIncludingHiddenClassesAndSlashFormsPass() throws Exception {
        String hiddenArr = "[[Lpkg.Work$$Lambda$13/0x0000000800ab1234;";
        var summary = histogram("1: 4 64 [Lpkg.Widget;\n2: 3 48 [Lpkg/Widget;\n3: 2 32 " + hiddenArr
                + "\n4: 1 16 [LWidget;\nTotal 10 160").required("summary");
        assertTrue(summary.required("totals_reconciled").asBoolean());
        assertEquals(List.of("[Lpkg.Widget;", "[Lpkg/Widget;", hiddenArr, "[LWidget;"),
                summary.findValuesAsText("class_name"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1: 1 1 A\n1: 1 1 A", "2: 1 1 A\n1: 1 1 B", "1: 1 1 A\n2: 1 2 B",
            "1: 9223372036854775807 2 A\n2: 1 1 B", "1: 1 9223372036854775807 A\n2: 1 1 B",
            "1: 9223372036854775808 1 A", "1: 1 1 [V", "1: 1 1 [[", "1: 1 1 [L;",
            "1: 1 1 [Lbroken", "1: 1 1 [Iextra", "1: 1 1 [[Lpkg.Foo;;"})
    void invalidRowsDiscardPartialResults(String rows) throws Exception {
        var json = histogram(rows + "\nTotal 2 2");
        assertTrue(json.required("refusals").findValuesAsText("code").contains("INVALID_INPUT"));
        assertTrue(json.required("summary").isNull());
        assertTrue(json.required("evidence").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[Lpkg..Widget;", "[L.pkg.Widget;", "[Lpkg.Widget.;",
            "[Lpkg//Widget;", "[L/pkg/Widget;", "[Lpkg/Widget/;",
            "[Lpkg./Widget;", "[Lpkg/.Widget;", "[L.;", "[L/;"})
    void emptySegmentArrayDescriptorsWithBalancedTotalsFailAsInvalidInput(String descriptor) throws Exception {
        var json = histogram("1: 1 8 " + descriptor + "\nTotal 1 8");
        assertTrue(json.required("refusals").findValuesAsText("code").contains("INVALID_INPUT"));
        assertTrue(json.required("summary").isNull());
        assertTrue(json.required("evidence").isEmpty());
    }

    @Test void exactLongBoundaryPreservesHiddenClassesAndArrays() throws Exception {
        String lambda = "pkg.Work$$Lambda$13/0x0000000800ab1234";
        var summary = histogram("1: 9223372036854775806 9223372036854775806 " + lambda
                + " (app)\n2: 1 1 [[Lpkg.Widget;\nTotal 9223372036854775807 9223372036854775807")
                .required("summary");
        assertTrue(summary.required("totals_reconciled").asBoolean());
        assertEquals(Long.MAX_VALUE, summary.required("total_instances").longValue());
        assertEquals(Long.MAX_VALUE, summary.required("total_bytes").longValue());
        assertEquals(List.of(lambda, "[[Lpkg.Widget;"), summary.findValuesAsText("class_name"));
    }
}
