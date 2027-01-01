package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.redact.Redactor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class LargeInputAndEdgeCaseTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRIVATE = "host=db-17.corp.internal 192.0.2.44 /srv/private-store token=canaryValue";
    private static final String LAMBDA = "示例.处理器$$Lambda$7/0x000001";
    @TempDir Path temp;

    private static void checkRedaction(String text) {
        for (String marker : List.of("db-17", "192.0.2.44", "private-store", "canaryValue"))
            assertFalse(text.contains(marker), marker);
    }

    private static byte[] run(int expected, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = Main.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
        assertEquals(expected, exit, err.toString(UTF_8));
        assertEquals(expected == 0, err.size() == 0);
        assertEquals(expected != 0, out.size() == 0);
        checkRedaction(err.toString(UTF_8));
        checkRedaction(out.toString(UTF_8));
        return out.toByteArray();
    }

    // Save only bounded reports for scripts/validate_schema.py in CI.
    private JsonNode report(String name, int cap, String... command) throws Exception {
        String[] args = Arrays.copyOf(command, command.length + 2);
        args[command.length] = "--max-bytes";
        args[command.length + 1] = Integer.toString(cap);
        byte[] bytes = run(0, args);
        assertTrue(bytes.length <= cap);
        assertArrayEquals(bytes, run(0, args));
        var root = JSON.readTree(bytes);
        assertTrue(root.path("redacted").asBoolean());
        assertEquals(command[0], root.path("source_type").asText());
        if (root.hasNonNull("truncation_summary"))
            assertEquals(bytes.length, root.at("/truncation_summary/actual_bytes").asInt());
        Path dir = Files.createDirectories(Path.of("target", "stress", command[0]));
        Files.write(dir.resolve(name + ".json"), bytes);
        return root;
    }

    @Test void rotationsAndReplay() throws Exception {
        var log = new StringBuilder("[0ms][info][gc] Using G1 " + PRIVATE + "\n");
        for (int i = 1; i <= 5000; i++) {
            log.append('[').append(i * 10).append("ms][info][gc] GC(").append(i).append(") ")
                    .append(i % 5 == 0 ? "Concurrent Mark Cycle 8ms\n"
                            : "Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms\n");
        }
        String first = Files.writeString(temp.resolve("gc.log.1"), log).toString();
        String last = Files.writeString(temp.resolve("gc.log"),
                "[60000ms][info][gc] GC(6000) Pause Young (Mixed) 70M->12M(128M) 3ms\n").toString();
        var valid = report("gap", 12288, "gc", first, last);
        assertEquals(5001, valid.at("/summary/complete_events").asInt());
        assertEquals(8003, valid.at("/summary/stw_pause_total_ms").asDouble());
        assertTrue(valid.path("parse_warnings").toString().contains("Timestamp gap"));
        assertTrue(valid.path("evidence").toString().contains("REDACTED_HOST"));
        String replay = Files.writeString(temp.resolve("replay.log"),
                "[50000ms][info][gc] GC(5000) Concurrent Mark Cycle 8ms\n").toString();
        var duplicate = report("duplicate", 12288, "gc", first, replay, last);
        assertEquals("INCOMPARABLE", duplicate.at("/comparability/status").asText());
        assertTrue(duplicate.path("comparability").toString().contains("Duplicate GC summary"));
        assertTrue(duplicate.at("/summary/series").isEmpty());
        assertTrue(report("compact", 900, "gc", first, last).path("budget_exceeded").asBoolean());
    }

    @Test void recursiveFoldedStacksAndBadTail() throws Exception {
        var stacks = new StringBuilder();
        for (int i = 0; i < 2048; i++)
            stacks.append("root;worker").append(i).append(';').append(LAMBDA).append(" 2\n");
        stacks.append("root;").append("recursive;".repeat(1024)).append(LAMBDA).append(" 3\n");
        Path file = Files.writeString(temp.resolve("stacks.folded"), stacks);
        String[] args = {"flame", file.toString(), "--event", "cpu", "--unit", "samples", "--top", "100"};
        var r = report("deep", 3000, args);
        assertEquals(4099, r.at("/summary/total_samples").asInt());
        assertEquals(LAMBDA, r.at("/summary/top_self/0/frame").asText());
        assertEquals("recursive", r.at("/summary/top_inclusive/2/frame").asText());
        assertEquals(3, r.at("/summary/top_inclusive/2/samples").asInt());
        assertTrue(r.hasNonNull("truncation_summary"));
        for (String tail : List.of("root;;leaf 4", "leaf overflow")) {
            Files.writeString(file, stacks.toString() + tail);
            invalid(report(tail.startsWith("root") ? "empty-frame" : "bad-count", 3000, args));
        }
    }

    private static void invalid(JsonNode report) {
        assertTrue(report.path("summary").isNull());
        assertTrue(report.path("evidence").isEmpty());
        assertTrue(report.path("refusals").findValuesAsText("code").contains("INVALID_INPUT"));
    }

    @Test void histogramTailAndDescriptors() throws Exception {
        var rows = new StringBuilder("num #instances #bytes class name (module)\n----\n");
        var names = List.of("[B", LAMBDA, "示例.监听器$1");
        for (int i = 1; i <= 5000; i++)
            rows.append(i).append(": 2 64 ").append(i <= 3 ? names.get(i - 1) : "app.C" + i).append('\n');
        Path file = Files.writeString(temp.resolve("classes.txt"), rows + "Total 10000 320000\n");
        var r = report("complete", 3000, "histo", file.toString(), "--top", "100");
        assertTrue(r.at("/summary/totals_reconciled").asBoolean());
        assertEquals(320000, r.at("/summary/total_bytes").asInt());
        assertTrue(r.hasNonNull("truncation_summary"));
        for (int i = 0; i < names.size(); i++)
            assertEquals(names.get(i), r.at("/summary/top_classes/" + i + "/class_name").asText());
        Files.writeString(file, rows + "Total 10000 ");
        invalid(report("truncated", 3000, "histo", file.toString()));
    }

    @Test void partialBundle() throws Exception {
        Path flame = Files.writeString(temp.resolve("cpu"), "root;" + PRIVATE + " 10\n");
        Path histo = Files.writeString(temp.resolve("cut"), "num #instances #bytes class name\n1: 2 64 [B\n");
        String[] args = {"bundle", "--flame", flame.toString(), "--flame-event", "cpu",
                "--flame-unit", "samples", "--histo", histo.toString()};
        var r = report("partial", 4096, args);
        assertEquals(10, r.at("/reports/0/summary/total_samples").asInt());
        assertTrue(r.at("/reports/0/summary/top_self/0/frame").asText().contains("REDACTED_HOST"));
        invalid(r.at("/reports/1"));
        assertEquals("INSUFFICIENT_EVIDENCE", r.at("/refusals/0/code").asText());
        assertTrue(r.path("signals").isEmpty());
        var compact = report("compact", 700, args);
        assertTrue(compact.path("budget_exceeded").asBoolean());
        assertTrue(compact.path("reports").isEmpty());
        assertTrue(compact.path("signals").isEmpty());
        run(2, "bundle", "--histo", histo.toString(), "--max-bytes", "1");
        run(2, "bundle", "--gc");
    }

    @Test void missingFileDoesNotExposePathOnStderr() {
        run(1, "bundle", "--jstack", "fixtures/bundle/threads.txt",
                "--gc", temp.resolve("private-store-db-17.log").toString());
    }

    @Test void explicitHostFieldsPreserveJavaSymbols() {
        assertEquals("host=[REDACTED_IP] \"host_id\":\"[REDACTED_HOST]\" app.Host:42",
                Redactor.redact("host=2001:db8::1 \"host_id\":\"node42\" app.Host:42", true));
        assertEquals("host=[REDACTED_HOST] hostname: [REDACTED_HOST] app.Host.run",
                Redactor.redact("host=db-17.corp.internal hostname: node42 app.Host.run", true));
    }

    @Test void impossibleJstackBudgetIsAnArgumentError() {
        run(2, "jstack", "fixtures/bundle/threads.txt", "--max-bytes", "1");
    }

    @Test void argumentAndInvalidPathErrorsDoNotLeakRawTokensOnStderr() {
        // Cross-platform invalid path containing NUL byte and private markers must exit 2 without echoing raw input.
        run(2, "jstack", "/srv/private-store/db-17/canaryValue\0bad.txt");
        run(2, "gc", "/srv/private-store/db-17/canaryValue\0bad.log");
        run(2, "bundle", "--histo", "/srv/private-store/db-17/canaryValue\0bad.txt");
        // Unknown option and invalid numeric/layout option values must also stay sanitized on stderr.
        run(2, "gc", "--secret-flag-canaryValue-192.0.2.44");
        run(2, "jstack", "fixtures/bundle/threads.txt", "--max-bytes", "canaryValue-db-17");
        run(2, "gc", "fixtures/bundle/incident.log", "--numeric-decorator-layout", "canaryValue-db-17");
    }
}
