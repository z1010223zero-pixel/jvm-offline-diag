package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.node.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import static io.github.zero.jvmdiag.bundle.BundleBlindTest.*;
import static org.junit.jupiter.api.Assertions.*;

class BundlePrunerAndValidatorEdgeMatrixTest {
    @TempDir Path tmp;

    static IntStream subsets() { return IntStream.range(1, 16); }

    @ParameterizedTest
    @MethodSource("subsets")
    void onlySuppliedKindsContribute(int mask) throws Exception {
        var args = new StringBuilder("bundle");
        if ((mask & 1) != 0) args.append(" --jstack fixtures/bundle/threads.txt");
        if ((mask & 2) != 0) args.append(" --gc fixtures/bundle/incident.log");
        if ((mask & 4) != 0) args.append(" --flame fixtures/bundle/profile.folded --flame-event cpu --flame-unit samples");
        if ((mask & 8) != 0) args.append(" --histo fixtures/bundle/classes.txt");
        var root = report(args.toString());
        int count = Integer.bitCount(mask);
        assertEquals(count, root.get("reports").size());
        assertEquals(count == 1 ? "SINGLE_TYPE" : "COMPARABLE", root.at("/comparability/status").asText());
        assertTrue(root.get("refusals").isEmpty());
        assertTrue(root.get("confirmed_facts").isEmpty());
        assertFalse(root.get("leak_confirmed").asBoolean());
        if (count == 1) {
            assertTrue(root.get("signals").isEmpty());
            return;
        }
        assertEquals((mask & 12) == 12 ? "SHARED_PROFILE_CLASS" : "ARTIFACT_SET",
                root.at("/signals/0/basis").asText());
        var links = root.at("/signals/0/evidence_ids");
        assertEquals(count, links.size());
        for (var child : root.get("reports")) {
            int hits = 0;
            for (var link : links) if (child.get("evidence").has(link.asText())) hits++;
            assertEquals(1, hits);
        }
    }

    private ObjectNode profiles(String time, String frame, String name) throws Exception {
        String headers = "# host=node\n# jvm_instance_id=test\n# capture_timestamp=2026-01-01T";
        Path flame = Files.writeString(tmp.resolve("a.folded"), headers + time + "\n" + frame + " 9\n");
        Path histo = Files.writeString(tmp.resolve("h.txt"), headers + "10:00:00Z\n"
                + "num #instances #bytes class name\n----\n1: 2 32 " + name + "\nTotal 2 32\n");
        return (ObjectNode) JSON.readTree(run(0, "bundle", "--flame", flame.toString(),
                "--flame-event", "cpu", "--flame-unit", "samples", "--histo", histo.toString()));
    }

    @ParameterizedTest
    @CsvSource({"09:29:59.999Z,false", "09:30:00Z,true", "18:00:00+08:00,true", "10:30:00.001Z,false"})
    void skewOverridesSharedClass(String time, boolean allowed) throws Exception {
        var root = profiles(time, "app.Widget.run", "app.Widget");
        assertEquals(allowed ? "COMPARABLE" : "INCOMPARABLE", root.at("/comparability/status").asText());
        assertEquals(allowed ? 1 : 0, root.get("signals").size());
        assertEquals(2, root.get("reports").size());
        if (!allowed) assertEquals("CROSS_ARTIFACT_INCOMPARABLE", root.at("/refusals/0/code").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "app.Widget.run", "app/Widget.run", "app.Widget.<init>", "app.Widget.<clinit>",
            "app.Widget.lambda$run$0", "app.Widget.run_[j]", "app.Widget.<init>_[i]"
    })
    void supportedJavaLeafFormatsUpgradeToSharedProfileClass(String frame) throws Exception {
        var root = profiles("10:00:00Z", frame, "app.Widget");
        assertEquals("COMPARABLE", root.at("/comparability/status").asText());
        assertEquals("SHARED_PROFILE_CLASS", root.at("/signals/0/basis").asText());
        assertTrue(root.get("confirmed_facts").isEmpty());
        assertFalse(root.get("leak_confirmed").asBoolean());
        BundleSemanticValidator.validate(JSON, root, 12288);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "app.Other.run", "app.Widget.", "app.Widget/", "app.Widget/run",
            "app.Widget.[unknown]", "app.Widget.[jitted]", "app.Widget.run_[k]",
            "app.Widget.run_[1]", "app.Widget.123", "app.Widget.<bad>", "app.Widget.run extra"
    })
    void unrelatedOrUnsupportedLeafFallsBackToArtifactSet(String frame) throws Exception {
        var root = profiles("10:00:00Z", frame, "app.Widget");
        assertEquals("COMPARABLE", root.at("/comparability/status").asText());
        assertEquals(frame, root.at("/reports/0/summary/top_self/0/frame").asText());
        assertEquals("ARTIFACT_SET", root.at("/signals/0/basis").asText());
        assertTrue(root.get("confirmed_facts").isEmpty());
        assertEquals("RETENTION_UNSUPPORTED", root.at("/reports/1/refusals/0/code").asText());
        BundleSemanticValidator.validate(JSON, root, 12288);

        // Forging SHARED_PROFILE_CLASS on an unsupported leaf must fail semantic validation.
        ObjectNode forged = root.deepCopy();
        ((ObjectNode) forged.at("/signals/0")).put("basis", "SHARED_PROFILE_CLASS");
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, forged, 12288));
    }

    @Test void deadlockAndHealthyYoungCollectionDoNotImplyCauseOrLeak() throws Exception {
        Path gc = Files.writeString(tmp.resolve("young.log"),
                "# host=fixture-host\n# pid=777\n# capture_timestamp=2026-01-01T10:00:00Z\n"
                + "[0.010s][info][gc] Using G1\n"
                + "[1.000s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms\n");
        var root = JSON.readTree(run(0, "bundle", "--jstack", "fixtures/bundle/threads.txt", "--gc", gc.toString()));
        assertEquals("VERIFIED_LOCK_CYCLE", root.at("/reports/0/confirmed_facts/0/code").asText());
        assertEquals(1, root.at("/reports/1/summary/complete_events").asInt());
        assertTrue(root.at("/reports/1/signals").isEmpty());
        assertEquals("UNVERIFIED_CORRELATION", root.at("/signals/0/code").asText());
        assertTrue(root.get("confirmed_facts").isEmpty());
        assertFalse(root.get("leak_confirmed").asBoolean());
    }

    @Test void correlatedEvidenceIsRedactedThroughout() throws Exception {
        String marker = UUID.randomUUID().toString();
        var root = profiles("10:00:00Z", "password=" + marker + ";app.Widget.run", "app.Widget");
        assertEquals("SHARED_PROFILE_CLASS", root.at("/signals/0/basis").asText());
        assertTrue(root.at("/reports/0/summary/top_inclusive").toString().contains("[REDACTED_SECRET]"));
        assertFalse(JSON.writeValueAsString(root).contains(marker));
    }

    static List<String> budgets() {
        return List.of(INCIDENT, MISMATCH, "bundle --histo fixtures/bundle/classes.txt");
    }

    @ParameterizedTest
    @MethodSource("budgets")
    void smallestCompactReportIsAtomicAndRepeatable(String args) throws Exception {
        String option = args + " --max-bytes ";
        int min = run(0, (option + 999).split(" ")).length;
        assertTrue(min >= 100 && min <= 999);
        for (int cap : List.of(1, min - 1)) run(2, (option + cap).split(" "));
        for (int cap : List.of(min, 999, 1000)) {
            String[] command = (option + cap).split(" ");
            byte[] bytes = run(0, command);
            assertArrayEquals(bytes, run(0, command));
            var root = JSON.readTree(bytes);
            assertEquals(bytes.length, root.at("/truncation_summary/actual_bytes").asInt());
            assertEquals(List.of("reports", "signals"), JSON.convertValue(root.at("/truncation_summary/pruned_sections"), List.class));
            assertTrue(root.get("reports").isEmpty() && root.get("signals").isEmpty());
            assertEquals(report(args).get("comparability"), root.get("comparability"));
            BundleSemanticValidator.validate(JSON, root, cap);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sections", "reports", "signals", "status", "links"})
    void sameSizeCompactForgeriesFail(String field) throws Exception {
        var root = report(INCIDENT + " --max-bytes 800");
        switch (field) {
            case "sections" -> ((ArrayNode) root.at("/truncation_summary/pruned_sections")).set(0, TextNode.valueOf("signals"));
            case "reports", "signals" -> root.putObject(field);
            case "status" -> ((ObjectNode) root.get("comparability")).put("status", "XXXXXXXXXX");
            case "links" -> ((ObjectNode) root.at("/refusals/0")).putObject("evidence_ids");
        }
        assertEquals(root.at("/truncation_summary/actual_bytes").asInt(), BundleBudgetPruner.length(JSON, root));
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 800));
    }

    @Test void refusedSiblingCannotSupplyAnotherProfilesLink() throws Exception {
        var root = report("bundle --flame fixtures/bundle/profile.folded fixtures/bundle/profile.folded"
                + " --flame-event cpu --flame-unit samples --gc fixtures/bundle/incident.log --max-bytes 100000");
        ((ArrayNode) root.at("/reports/1/refusals")).addObject().put("code", "INPUT_LIMIT_EXCEEDED");
        ((ArrayNode) root.at("/signals/0/evidence_ids")).set(0, root.at("/reports/1/summary/top_self/0/evidence_id"));
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 100000));
    }
}
