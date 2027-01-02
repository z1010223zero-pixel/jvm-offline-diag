package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.profile.ProfileReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CrossDomainComparabilityAndValidatorFuzzTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;

    private String file(String text) throws Exception {
        return Files.writeString(Files.createTempFile(dir, "input", ".txt"), text).toString();
    }

    private static ObjectNode run(String... args) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(0, Main.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8)),
                () -> err.toString(UTF_8));
        return (ObjectNode) JSON.readTree(out.toByteArray());
    }

    private static void refused(String code, String... args) throws Exception {
        var first = run(args);
        var repeat = run(args);
        assertEquals("INCOMPARABLE", first.at("/comparability/status").asText());
        assertTrue(first.path("signals").isEmpty());
        assertEquals(first.path("comparability"), repeat.path("comparability"));
        assertEquals(first.path("refusals"), repeat.path("refusals"));
        for (var refusal : first.path("refusals")) {
            if (code.equals(refusal.path("code").asText())) {
                if (!args[0].equals("bundle")) assertFalse(refusal.path("reason").asText().isBlank());
                return;
            }
        }
        fail("Missing " + code);
    }

    private static String dump(int second) {
        return """
                # pid=42
                2026-01-01 10:00:0%d
                Full thread dump OpenJDK 64-Bit Server VM (17.0.9):
                "Reference Handler" #1 prio=5 tid=0xa nid=0x10
                "Finalizer" #2 prio=5 tid=0xb nid=0x11
                "Signal Dispatcher" #3 prio=5 tid=0xc nid=0x12
                "pool-1-thread-1" #4 prio=5 tid=0xd nid=0x13
                   java.lang.Thread.State: RUNNABLE
                    at demo.Work.run(Work.java:8)
                """.formatted(second);
    }

    @ParameterizedTest
    @CsvSource({"10:00:02,10:00:00", "17.0.9,21.0.2", "pid=42,pid=43"})
    void dumpConflict(String from, String to) throws Exception {
        refused("INCOMPARABLE_DUMPS", "jstack", file(dump(1)), file(dump(2).replace(from, to)));
    }

    @ParameterizedTest
    @CsvSource({"tid=0xb,tid=0x00A", "nid=0x11,nid=16"})
    void duplicateResidentInBothDumps(String from, String to) throws Exception {
        refused("INCOMPARABLE_DUMPS", "jstack", file(dump(1).replace(from, to)), file(dump(2).replace(from, to)));
    }

    private static String gc(int start) {
        return """
                [%ds][42][7][info][gc] Using G1
                [%ds][42][7][info][gc,init] Version: 17.0.9
                [%ds][42][7][info][gc] GC(%d) Pause Full (System.gc()) 20M->5M(64M) 2ms
                """.formatted(start, start, start + 1, start);
    }

    @ParameterizedTest
    @CsvSource({"17.0.9,21.0.2,PID_MATCH,Conflicting", "42,43,PID_MATCH,Conflicting",
            "5s,3s,TIMESTAMP_OR_UPTIME_MONOTONIC,regressed"})
    void gcConflict(String from, String to, String check, String detail) throws Exception {
        String[] args = {"gc", file(gc(1)), file(gc(4).replace(from, to))};
        refused("INCOMPARABLE_LOGS", args);
        for (var entry : run(args).at("/comparability/checks")) {
            if (check.equals(entry.path("check").asText())) {
                assertFalse(entry.get("passed").asBoolean());
                assertTrue(entry.get("detail").asText().contains(detail));
                return;
            }
        }
        fail(check);
    }

    @ParameterizedTest
    @ValueSource(strings = {"host", "hostname", "host_id"})
    void bundleHostConflict(String key) throws Exception {
        String meta = "# jvm_instance_id=vm1\n# timestamp=2026-01-01T10:00:00Z\n";
        String flame = file(meta + "# host=node1\nroot;demo/Work.run 8\n");
        String histo = file(meta + "# " + key + "=node2\nnum #instances #bytes class name\n----\n"
                + "1: 2 32 demo.Work\nTotal 2 32\n");
        refused("CROSS_ARTIFACT_INCOMPARABLE", "bundle", "--flame", flame,
                "--flame-event", "cpu", "--flame-unit", "samples", "--histo", histo);
    }

    private static List<String> validate(ObjectNode tree, boolean gc) throws Exception {
        return gc ? new GcSemanticValidator(JSON).validate(JSON.treeToValue(tree, GcReport.class), 100000)
                : new SemanticValidator(JSON).validate(JSON.treeToValue(tree, JstackReport.class), 100000);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mutateValidReports(boolean gc) throws Exception {
        var base = gc ? run("gc", file(gc(1)), file(gc(4)))
                : run("jstack", file(dump(1)), file(dump(2)), file(dump(3)));
        if (gc) ((ObjectNode) base.get("summary")).remove("overall_stw"); // derived property
        assertEquals("COMPARABLE", base.at("/comparability/status").asText());
        assertEquals(List.of(), validate(base, gc));
        for (String key : List.of("inputs", "evidence", "confirmed_facts", "signals", "refusals",
                "summary", "comparability", "parse_warnings")) {
            var copy = base.deepCopy();
            copy.remove(key);
            assertFalse(validate(copy, gc).isEmpty(), key);
        }
        for (String path : List.of("/inputs", "/confirmed_facts", "/signals", "/refusals",
                "/comparability/checks", gc ? "/summary/series" : "/summary/lock_contention_top")) {
            var copy = base.deepCopy();
            ((ArrayNode) copy.at(path)).addNull();
            var errors = validate(copy, gc);
            assertFalse(errors.isEmpty(), path);
            assertEquals(errors, validate(copy, gc));
        }
        for (String key : List.of("status", "identity_provenance", "checks")) {
            var copy = base.deepCopy();
            ((ObjectNode) copy.get("comparability")).putNull(key);
            assertFalse(validate(copy, gc).isEmpty(), key);
        }
        var partial = base.deepCopy();
        ((ArrayNode) partial.at("/comparability/checks")).remove(0);
        assertFalse(validate(partial, gc).isEmpty());
        var failed = base.deepCopy();
        ((ObjectNode) failed.at("/comparability/checks/0")).put("passed", false);
        assertFalse(validate(failed, gc).isEmpty());
        if (gc) {
            var emptySeries = base.deepCopy();
            ((ArrayNode) emptySeries.at("/summary/series")).removeAll();
            assertFalse(validate(emptySeries, true).isEmpty(), "empty series on analyzable G1 report");
            ((ObjectNode) base.at("/summary/series/0")).put("event_count", Integer.MAX_VALUE);
            assertFalse(validate(base, true).isEmpty());
        } else {
            var details = (ObjectNode) base.at("/signals/0/details");
            assertEquals(3, details.get("sample_count").asInt());
            details.put("sample_count", 4294967299L);
            assertFalse(validate(base, false).isEmpty());
        }
    }

    @Test void extremeFlameCountsAndPartialRows() throws Exception {
        var valid = run("flame", file("root;leaf " + Long.MAX_VALUE + "\n"), "--event", "cpu", "--unit", "samples");
        assertEquals(Long.MAX_VALUE, valid.at("/summary/total_samples").longValue());
        var overflow = run("flame", file("root;leaf " + Long.MAX_VALUE + "\nroot 1\n"),
                "--event", "cpu", "--unit", "samples");
        assertEquals("INVALID_INPUT", overflow.at("/refusals/0/code").asText());

        // Exercise malformed typed reports without widening the package-private validator API.
        var method = Class.forName("io.github.zero.jvmdiag.profile.ProfileSemanticValidator")
                .getDeclaredMethod("validate", ProfileReport.class, int.class, int.class);
        method.setAccessible(true);
        var summary = (ObjectNode) valid.remove("summary");
        var base = JSON.treeToValue(valid, ProfileReport.class);
        for (String key : List.of("top_inclusive", "top_self")) {
            var copy = summary.deepCopy();
            ((ArrayNode) copy.get(key)).addNull();
            var bad = new ProfileReport(base.schema_version(), base.tool_version(), base.source_type(),
                    base.redacted(), false, base.inputs(), base.refusals(), JSON.treeToValue(copy, ProfileReport.Flame.class),
                    base.evidence(), null, null, List.of(), List.of(), List.of());
            var error = assertThrows(InvocationTargetException.class, () -> method.invoke(null, bad, 100000, 1000));
            assertInstanceOf(IllegalStateException.class, error.getCause());
        }
    }
}

