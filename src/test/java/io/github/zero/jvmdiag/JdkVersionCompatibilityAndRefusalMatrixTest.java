package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JdkVersionCompatibilityAndRefusalMatrixTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    private String input(String text) throws Exception {
        return Files.writeString(temp.resolve("private-capture.log"), text).toString();
    }

    private record Result(int exit, String stdout, String stderr) {}

    private Result invoke(String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = Main.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
        return new Result(exit, out.toString(UTF_8), err.toString(UTF_8).stripTrailing());
    }

    private JsonNode run(int exit, String... args) throws Exception {
        var result = invoke(args);
        assertEquals(result, invoke(args));
        assertEquals(exit, result.exit(), result.stderr());
        if (exit != 0) {
            assertEquals("", result.stdout());
            assertTrue(result.stderr().matches(exit == 1
                    ? "Error: I/O failure \\((MalformedInputException|IOException)\\)"
                    : "Unknown option|Argument error: (Invalid integer for --max-(file-)?bytes|Invalid input path)"), result.stderr());
            return null;
        }
        assertEquals("", result.stderr());
        var report = JSON.readTree(result.stdout());
        assertEquals(args[0], report.path("source_type").asText());
        return report;
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "0.123: [GC (Allocation Failure) [PSYoungGen: 4096K->512K(4608K)] 4096K->520K(8192K), 0.002 secs]",
        "0.456: [Full GC (System.gc()) 0.456: [CMS: 2048K->512K(4096K), 0.004 secs] 3072K->512K(8192K), 0.005 secs]"
    })
    void jdk8PrintGcDetails(String line) throws Exception {
        var report = run(0, "gc", input(line + "\n"));
        assertEquals("LEGACY_NON_UNIFIED", report.at("/inputs/0/detected_log_format").asText());
        assertNotEquals("G1", report.at("/inputs/0/detected_collector").asText());
        assertEquals(0, report.at("/summary/complete_events").asInt(-1));
        unsupported(report);
    }

    private void unsupported(JsonNode report) {
        assertTrue(report.path("refusals").findValuesAsText("code").contains("UNSUPPORTED_LOG_FORMAT"));
        assertTrue(report.at("/summary/series").isEmpty());
        assertTrue(report.path("confirmed_facts").isEmpty());
        assertTrue(report.path("signals").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"11.0.22, false", "11.0.22, true", "17.0.10, false", "17.0.10, true"})
    void unifiedG1(String version, boolean wall) throws Exception {
        String clock = wall ? "[2024-01-01T00:00:0%s+0000]" : "";
        String pause = "GC(7) Pause Young (Concurrent Start) (G1 Humongous Allocation)";
        var report = run(0, "gc", input(clock.formatted("1.000") + "[1.000s][info][gc] Using G1\n"
                + clock.formatted("1.000") + "[1.000s][info][gc,init] Version: " + version + "\n"
                + clock.formatted("1.995") + "[1.995s][info][gc,start] " + pause + "\n"
                + clock.formatted("1.998") + "[1.998s][info][gc      ] GC(7) To-space exhausted\n"
                + clock.formatted("1.999") + "[1.999s][info][gc,phases] GC(7) Evacuation Failure\n"
                + clock.formatted("2.000") + "[2.000s][info][gc      ] " + pause + " 64M->48M(128M) 5.000ms\n"));
        assertEquals("UNIFIED_XLOG_GC", report.at("/inputs/0/detected_log_format").asText());
        assertEquals("G1", report.at("/inputs/0/detected_collector").asText());
        assertEquals(wall ? "WALL_CLOCK" : "UPTIME", report.at("/summary/window_source").asText());
        assertEquals(1, report.at("/summary/complete_events").asInt());
        assertEquals(5, report.at("/summary/stw_pause_total_ms").asDouble());
        assertEquals("G1_YOUNG_CONCURRENT_START", report.at("/summary/series/0/gc_event_type").asText());
        assertTrue(report.at("/summary/gc_causes_top/0/cause").asText().contains("G1 Humongous Allocation"));
        assertEquals(List.of("JVM_REPORTED_TO_SPACE_EXHAUSTED", "JVM_REPORTED_EVACUATION_FAILURE"),
                report.path("confirmed_facts").findValuesAsText("code"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"malformed", "truncated", "binary"})
    void badBytes(String kind) throws Exception {
        byte[] bytes = switch (kind) {
            case "malformed" -> new byte[]{(byte) 0xc3, 0x28};
            case "truncated" -> new byte[]{'a', '\n', (byte) 0xe2, (byte) 0x82};
            default -> new byte[]{0, 1, 2, 0, 127};
        };
        String path = Files.write(temp.resolve("private-capture.bin"), bytes).toString();
        run(1, "jstack", path);
        unsupported(run(0, "gc", path));
        invalid(run(0, "flame", path, "--event", "cpu", "--unit", "samples"));
        invalid(run(0, "histo", path));
        run(1, "bundle", "--jstack", path);
        unsupported(run(0, "bundle", "--gc", path).at("/reports/0"));

        invalid(run(0, "bundle", "--histo", path).at("/reports/0"));
        invalid(run(0, "bundle", "--flame", path, "--flame-event", "cpu",
                "--flame-unit", "samples").at("/reports/0"));
    }

    private void invalid(JsonNode report) {
        assertTrue(report.path("refusals").findValuesAsText("code").contains("INVALID_INPUT"));
        assertTrue(report.path("summary").isNull());
        assertTrue(report.path("evidence").isEmpty());
    }

    @Test void invalidPathDoesNotEchoArgument() throws Exception {
        run(2, "gc", input("private") + "\0");
    }

    @Test void embeddedBinaryInProfileNames() throws Exception {
        invalid(run(0, "flame", input("app;bad\0frame 1\n"), "--event", "cpu", "--unit", "samples"));
        invalid(run(0, "histo", input("num #instances #bytes class name\n1: 1 16 app.Bad\0Name\nTotal 1 16\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jstack", "gc", "flame", "histo", "bundle"})
    void argumentErrorsMustNotEchoInputPath(String command) throws Exception {
        String path = input("private");
        run(2, command, "--bad=" + path);
        run(2, command, "--max-bytes", path);
        run(2, command, "--max-file-bytes", path);
    }
}
