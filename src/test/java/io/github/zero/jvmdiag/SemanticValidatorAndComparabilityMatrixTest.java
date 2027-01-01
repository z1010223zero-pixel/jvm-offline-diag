package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zero.jvmdiag.bundle.BundleSemanticValidator;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SemanticValidatorAndComparabilityMatrixTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ID = "# host=node\n# jvm_instance_id=vm1\n# pid=42\n";
    private static final String CLOCK = "# capture_timestamp=2026-02-28T10:00:00Z\n";
    @TempDir Path dir;

    private String file(String text) throws Exception {
        return Files.writeString(Files.createTempFile(dir, "capture", ".txt"), text).toString();
    }

    private static JsonNode run(int cap, String... args) throws Exception {
        var command = new ArrayList<>(List.of(args));
        command.addAll(List.of("--max-bytes", Integer.toString(cap)));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        // Main runs each analyzer's post-pruning validator, including the package-private profile validator.
        assertEquals(0, Main.run(command.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8)), () -> err.toString(UTF_8));
        assertTrue(out.size() <= cap);
        var root = JSON.readTree(out.toByteArray());
        assertEquals(args[0], root.path("source_type").asText());
        if (root.hasNonNull("truncation_summary")) {
            assertEquals(cap, root.at("/truncation_summary/max_bytes").asInt());
            assertEquals(out.size(), root.at("/truncation_summary/actual_bytes").asInt());
            assertFalse(root.at("/truncation_summary/pruned_sections").isEmpty());
        }
        switch (args[0]) {
            case "jstack" -> assertEquals(List.of(), new SemanticValidator(JSON)
                    .validate(JSON.treeToValue(root, JstackReport.class), cap));
            case "gc" -> {
                // overall_stw is a derived getter, not a constructor argument.
                var copy = root.deepCopy();
                if (copy.hasNonNull("summary")) {
                    ((ObjectNode) copy.get("summary")).remove("overall_stw");
                }
                var report = JSON.treeToValue(copy, GcReport.class);
                assertEquals(root, JSON.readTree(JSON.writeValueAsString(report)));
                assertEquals(List.of(), new GcSemanticValidator(JSON).validate(report, cap));
            }
            case "bundle" -> BundleSemanticValidator.validate(JSON, root, cap);
        }
        if (args[0].equals("bundle")) {
            for (var child : root.get("reports")) checkLinks(child);
            for (var signal : root.get("signals")) {
                for (var id : signal.get("evidence_ids")) {
                    int owners = 0;
                    for (var child : root.get("reports")) if (child.get("evidence").has(id.asText())) owners++;
                    assertEquals(1, owners);
                }
            }
        } else checkLinks(root);
        return root;
    }

    private static void checkLinks(JsonNode report) {
        var index = report.get("evidence");
        for (String field : List.of("evidence_ids", "sample_evidence_ids", "intermediate_change_evidence_ids")) {
            for (var ids : report.findValues(field)) {
                assertTrue(ids.isArray());
                for (var id : ids) assertTrue(index.has(id.asText()), id::toString);
            }
        }
        for (String field : List.of("evidence_id", "total_evidence_id")) {
            for (var id : report.findValues(field)) assertTrue(index.has(id.asText()), id::toString);
        }
    }

    private static String dump(int second) {
        var text = new StringBuilder(ID + "2026-02-28 10:00:0" + second
                + "\nFull thread dump OpenJDK 64-Bit Server VM (17.0.9):\n");
        var names = List.of("Reference Handler", "Finalizer", "Signal Dispatcher");
        for (int i = 0; i < 23; i++) {
            String name = i < 3 ? names.get(i) : "pool-" + i + "-thread-1";
            text.append("\"%s\" #%d prio=5 tid=0x%x nid=0x%x\n".formatted(name, i+1, i+1, i+100))
                    .append("   java.lang.Thread.State: BLOCKED (on object monitor)\n")
                    .append("    at demo.Work.run(Work.java:8)\n    - waiting to lock <0xabc> (a demo.Lock)\n\n");
        }
        return text.toString();
    }

    private static void refused(JsonNode r, String code, String check) {
        assertEquals("INCOMPARABLE", r.at("/comparability/status").asText(), check);
        assertEquals("UNVERIFIED", r.at("/comparability/identity_provenance").asText());
        assertTrue(r.get("refusals").findValuesAsText("code").contains(code));
        assertFalse(r.get("signals").findValuesAsText("code").contains("UNCHANGED_STACK_ACROSS_SAMPLES"));
        for (var entry : r.at("/comparability/checks")) {
            if (entry.get("check").asText().equals(check)) {
                assertTrue(entry.get("passed").isBoolean() && !entry.get("passed").asBoolean());
                return;
            }
        }
        fail("Missing check " + check);
    }

    @ParameterizedTest
    @CsvSource({"pid=42,pid=43,CAPTURE_SESSION_IDENTITY", "17.0.9,21.0.1,JVM_HEADER_MATCH",
            "10:00:02,10:00:01,TIMESTAMP_MONOTONIC", "2026-02-28,2026-02-30,TIMESTAMP_MONOTONIC",
            "10:00:02,10:31:02,TIME_WINDOW_WITHIN_LIMIT"})
    void dumpMismatch(String from, String to, String check) throws Exception {
        String second = dump(2).replace(from, to);
        if (check.equals("TIMESTAMP_MONOTONIC")) second += "\n"; // keep digests distinct
        refused(run(100000, "jstack", file(dump(1)), file(second)), "INCOMPARABLE_DUMPS", check);
    }

    @Test void checkEveryAdjacentPairAndNonAdjacentDuplicate() throws Exception {
        String a = file(dump(1)), b = file(dump(2)), c = file(dump(3));
        var control = run(100000, "jstack", a, b, c);
        assertEquals("COMPARABLE", control.at("/comparability/status").asText());
        assertTrue(control.get("signals").findValuesAsText("code").contains("UNCHANGED_STACK_ACROSS_SAMPLES"));
        refused(run(100000, "jstack", a, c, b), "INCOMPARABLE_DUMPS", "TIMESTAMP_MONOTONIC");
        refused(run(100000, "jstack", a, b, file(dump(1))), "INCOMPARABLE_DUMPS", "UNIQUE_INDEPENDENT_SAMPLES");
    }

    private static String gc(int start) {
        String prefix = "[" + start + "s][42][7][info]";
        var log = new StringBuilder(prefix + "[gc] Using G1\n" + prefix + "[gc,init] Version: 17.0.9\n");
        for (int i = 1; i <= 6; i++) {
            log.append("[").append(start+i).append("s][42][7][info][gc] GC(").append(start+i)
                    .append(i == 1 ? ") Pause Full (System.gc())" : ") Pause Young (Normal) (G1 Evacuation Pause)")
                    .append(" 20M->5M(64M) 2.000ms\n");
        }
        return log.toString();
    }

    @ParameterizedTest
    @CsvSource({"pid,PID_MATCH", "version,PID_MATCH", "reverse,TIMESTAMP_OR_UPTIME_MONOTONIC",
            "duplicate,UNIQUE_INDEPENDENT_FILES"})
    void rotationMismatch(String change, String check) throws Exception {
        String a = file(gc(10)), b = file(gc(20));
        assertEquals("COMPARABLE", run(30000, "gc", a, b).at("/comparability/status").asText());
        String bad = switch (change) {
            case "pid" -> gc(20).replace("[42]", "[43]");
            case "version" -> gc(20).replace("17.0.9", "21.0.1");
            // Whole rotations can be sorted, but a clock reversal inside one cannot.
            case "reverse" -> gc(20).replace("[24s]", "[22s]");
            case "duplicate" -> gc(10);
            default -> throw new AssertionError(change);
        };
        var r = run(30000, "gc", a, file(bad));
        refused(r, "INCOMPARABLE_LOGS", check);
        assertTrue(r.get("signals").isEmpty());
        assertTrue(r.at("/summary/non_gc_pause_time_ratio").isNull());
    }

    private static String profile(String kind) {
        boolean flame = kind.equals("flame");
        var text = new StringBuilder(flame ? "" : " num #instances #bytes class name\n");
        for (int i = 1; i <= 10; i++) {
            text.append(flame ? "root;demo.服务" + i + ".run 8\n" : i + ": 1 8 demo.服务" + i + "\n");
        }
        if (!flame) text.append("Total 10 80\n");
        return text.toString();
    }

    private String[] bundle(String headers) throws Exception {
        return new String[]{"bundle", "--flame", file(ID + CLOCK + profile("flame")),
                "--flame-event", "cpu", "--flame-unit", "samples", "--histo", file(headers + profile("histo"))};
    }

    @ParameterizedTest
    @CsvSource({"complete,COMPARABLE", "missingHost,UNVERIFIED", "missingTime,UNVERIFIED",
            "invalidClock,UNVERIFIED", "conflictingPid,INCOMPARABLE", "late,INCOMPARABLE"})
    void bundleProvenance(String variant, String status) throws Exception {
        String headers = switch (variant) {
            case "complete" -> ID + CLOCK;
            case "missingHost" -> ID.replace("# host=node\n", "") + CLOCK;
            case "missingTime" -> ID;
            case "invalidClock" -> ID + CLOCK.replace("2026-02-28", "2026-02-30");
            case "conflictingPid" -> ID.replace("42", "43") + CLOCK;
            case "late" -> ID + CLOCK.replace("10:00", "10:31");
            default -> throw new AssertionError(variant);
        };
        var r = run(30000, bundle(headers));
        assertEquals(status, r.at("/comparability/status").asText());
        assertEquals(2, r.get("reports").size());
        if (status.equals("INCOMPARABLE")) {
            assertTrue(r.get("signals").isEmpty());
            assertTrue(r.get("refusals").findValuesAsText("code").contains("CROSS_ARTIFACT_INCOMPARABLE"));
        } else {
            assertEquals(status.equals("COMPARABLE") ? "CO_OBSERVED_ARTIFACTS" : "UNVERIFIED_CORRELATION",
                    r.at("/signals/0/code").asText());
        }
    }

    @Test void pidAloneCannotProveInstanceIdentity() throws Exception {
        String a = file(dump(1).replace("# jvm_instance_id=vm1\n", ""));
        String b = dump(2).replace("# jvm_instance_id=vm1\n", "");
        var control = run(100000, "jstack", a, file(b));
        assertEquals("INFERRED_RESIDENT_CONTINUITY", control.at("/comparability/identity_provenance").asText());
        for (String bad : List.of(b.replace("# pid=42\n", ""), "# pid=43\n" + b)) {
            refused(run(100000, "jstack", a, file(bad)), "INCOMPARABLE_DUMPS", "CAPTURE_SESSION_IDENTITY");
        }
    }

    @Test void validatorRejectsDanglingIntermediateEvidence() throws Exception {
        String[] args = {"jstack", file(dump(1)), file(dump(2).replace("BLOCKED", "RUNNABLE")), file(dump(3))};
        var full = run(100000, args);
        var r = run(JSON.writeValueAsBytes(full).length - 1, args);
        assertFalse(r.get("budget_exceeded").asBoolean());
        assertTrue(r.hasNonNull("truncation_summary"));
        var details = (ObjectNode) r.get("signals").findParent("intermediate_change_evidence_ids");
        assertNotNull(details);
        assertFalse(details.path("intermediate_change_evidence_ids").isEmpty());
        details.putArray("intermediate_change_evidence_ids").add("ev-d2-missing");
        ((ObjectNode) r).putNull("truncation_summary");
        var errors = new SemanticValidator(JSON).validate(JSON.treeToValue(r, JstackReport.class), 100000);
        assertTrue(errors.stream().anyMatch(e -> e.contains("intermediate_change_evidence_ids")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jstack", "gc", "flame", "histo", "bundle"})
    void tightBudget(String kind) throws Exception {
        String[] args = switch (kind) {
            case "jstack" -> new String[]{kind, file(dump(1))};
            case "gc" -> new String[]{kind, file(gc(0))};
            case "flame" -> new String[]{kind, file(profile(kind)), "--event", "cpu", "--unit", "samples"};
            case "histo" -> new String[]{kind, file(profile(kind))};
            case "bundle" -> bundle(ID + CLOCK);
            default -> throw new AssertionError(kind);
        };
        var full = run(100000, args);
        assertFalse(full.get("budget_exceeded").asBoolean());
        int size = JSON.writeValueAsString(full).getBytes(UTF_8).length;
        assertEquals(full, run(size, args));
        var pruned = run(size - 1, args);
        assertTrue(pruned.hasNonNull("truncation_summary"));
        if (kind.equals("bundle")) {
            assertFalse(full.get("signals").isEmpty());
            assertTrue(pruned.get("budget_exceeded").asBoolean());
            assertTrue(pruned.get("reports").isEmpty() && pruned.get("signals").isEmpty());
        } else {
            assertFalse(pruned.get("budget_exceeded").asBoolean(), kind);
            assertFalse(pruned.get("evidence").isEmpty(), kind);
            assertNotEquals(full.get("summary"), pruned.get("summary"));
        }
        var tight = run(1200, args);
        assertTrue(tight.hasNonNull("truncation_summary"));
        if (kind.equals("flame") || kind.equals("histo")) {
            assertFalse(tight.get("budget_exceeded").asBoolean());
            assertTrue(tight.get("evidence").size() < pruned.get("evidence").size());
        } else if (tight.get("budget_exceeded").asBoolean()) {
            assertTrue(tight.get("refusals").findValuesAsText("code").contains("BUDGET_EXCEEDED"));
            assertTrue(tight.get("signals").isEmpty() && tight.get("confirmed_facts").isEmpty());
            assertTrue(tight.path("evidence").isEmpty() && tight.path("reports").isEmpty());
        }
    }
}
