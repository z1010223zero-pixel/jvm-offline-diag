package io.github.zero.jvmdiag.gc;

import com.fasterxml.jackson.databind.DeserializationFeature;
import io.github.zero.jvmdiag.Main;
import io.github.zero.jvmdiag.fixtures.GcFixtureGenerator;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class GcFixtureBlindTest extends GcTestSupport {
    private static final Path ROOT = Path.of("fixtures/gc");
    private static final String HEALTHY = "gc_bt01_healthy_g1";

    private record Output(GcReport report, String json) {}

    private Output cli(String scenario, String... flags) throws Exception {
        var args = new ArrayList<>(List.of("gc"));
        try (var files = Files.list(ROOT.resolve(scenario))) {
            files.filter(p -> p.toString().endsWith(".log")).sorted().map(Path::toString).forEach(args::add);
        }
        args.addAll(List.of(flags));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(0, Main.run(args.toArray(String[]::new), new PrintStream(out), new PrintStream(err)),
                () -> err.toString(UTF_8));
        assertEquals(0, err.size());
        // overall_stw is a computed, serialization-only property. CI checks the full wire schema.
        var r = mapper.readerFor(GcReport.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).<GcReport>readValue(out.toByteArray());
        assertEquals("gc", r.sourceType());
        assertEquals("1.0.0", r.schemaVersion());
        int index = args.indexOf("--max-bytes");
        int cap = index < 0 ? 12_288 : Integer.parseInt(args.get(index + 1));
        assertTrue(out.size() <= cap);
        if (r.truncationSummary() != null) assertEquals(out.size(), r.truncationSummary().actualBytes());
        assertEquals(List.of(), new GcSemanticValidator(mapper).validate(r, cap));
        return new Output(r, out.toString(UTF_8));
    }

    private Map<String, GcReport.Series> series(GcReport r) {
        return r.summary().series().stream().collect(Collectors.toMap(GcReport.Series::gcEventType, s -> s));
    }

    @Test void bt01ConcurrentTimeIsExcluded() throws Exception {
        var r = cli(HEALTHY).report();
        assertEquals("G1_ONLY", r.comparability().collectorStatus());
        assertTrue(r.refusals().isEmpty() && r.confirmedFacts().isEmpty() && r.signals().isEmpty());
        var groups = series(r);
        assertEquals(6, groups.get("G1_YOUNG_NORMAL").eventCount());
        var concurrent = groups.get("G1_CONCURRENT_MARK_CYCLE");
        assertEquals(1, concurrent.eventCount());
        assertFalse(concurrent.isStwPause());
        assertNull(concurrent.pauseMsTotal());
        assertEquals("VALID", r.summary().windowStatus());
        assertEquals(7.066, r.summary().stwPauseTotalMs(), 1e-9);
        assertEquals(1 - 7.066 / 44, r.summary().nonGcPauseTimeRatio(), 1e-9);
    }

    @Test void bt02RetentionIsOnlyASignal() throws Exception {
        var r = cli("gc_bt02_growth_g1").report();
        assertTrue(r.refusals().isEmpty());
        assertEquals(5, r.confirmedFacts().size());
        assertTrue(r.confirmedFacts().stream().allMatch(f -> f.code().equals("JVM_REPORTED_FULL_GC")));
        assertEquals(1, r.signals().size());
        var growth = r.signals().get(0);
        assertEquals("SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION", growth.code());
        assertEquals(false, growth.details().get("leak_confirmed"));
        assertEquals("G1_FULL", growth.details().get("gc_event_type"));
        assertEquals(28.0, growth.details().get("delta_mb"));
        assertEquals(List.of("ev-g1-38", "ev-g1-76", "ev-g1-114"), growth.evidenceIds());
        assertEquals(List.of(0, 2, 4), growth.evidenceIds().stream().map(id -> r.evidence().get(id).gcId()).toList());
    }

    @Test void bt03FullIsSeparateFromMixedAndNormal() throws Exception {
        var r = cli("gc_bt03_full_gc_g1").report();
        refused(r, "INSUFFICIENT_EVIDENCE");
        var groups = series(r);
        assertEquals(3, groups.size());
        assertEquals(2.0, groups.get("G1_YOUNG_NORMAL").pauseMsTotal());
        assertEquals(3.0, groups.get("G1_YOUNG_MIXED").pauseMsTotal());
        assertEquals(5.0, groups.get("G1_FULL").pauseMsTotal());
        assertEquals(1, r.confirmedFacts().size());
        var fact = r.confirmedFacts().get(0);
        assertEquals("JVM_REPORTED_FULL_GC", fact.code());
        assertEquals(List.of("ev-g1-5"), fact.evidenceIds());
        assertEquals(List.of(4, 5), r.evidence().get("ev-g1-5").rawLineRange());
    }

    @Test void neg01Parallel() throws Exception {
        refused(cli("gc_neg01_parallel").report(), "UNSUPPORTED_COLLECTOR");
    }

    @Test void neg02MixedCollectors() throws Exception {
        var r = cli("gc_neg02_mixed").report();
        refused(r, "MIXED_COLLECTORS");
        assertEquals("MIXED_COLLECTORS", r.comparability().collectorStatus());
    }

    @Test void neg03Legacy() throws Exception {
        var r = cli("gc_neg03_legacy_jdk8").report();
        refused(r, "UNSUPPORTED_LOG_FORMAT");
        assertEquals("LEGACY_NON_UNIFIED", r.inputs().get(0).detectedLogFormat());
    }

    @Test void neg04UnclosedCycle() throws Exception {
        var r = cli("gc_neg04_truncated").report();
        refused(r, "TRUNCATED_LOG");
        assertEquals(1, r.summary().incompleteEvents());
    }

    @Test void neg05MissingMetadata() throws Exception {
        var r = cli("gc_neg05_missing_meta").report();
        refused(r, "INSUFFICIENT_EVIDENCE");
        assertEquals("MISSING_TIMESTAMPS", r.summary().windowStatus());
        assertNull(r.summary().nonGcPauseTimeRatio());
    }

    @Test void neg06DifferentPids() throws Exception {
        var r = cli("gc_neg06_incomparable", "--numeric-decorator-layout", "pid-only").report();
        refused(r, "INCOMPARABLE_LOGS");
        assertEquals(2, r.inputs().size());
        assertEquals("INCOMPARABLE", r.comparability().status());
        assertTrue(r.comparability().checks().stream().anyMatch(c -> c.check().equals("PID_MATCH") && !c.passed()));
    }

    @Test void neg07RedactionArrivalControl() throws Exception {
        String name = "gc_neg07_redaction";
        var raw = cli(name, "--no-redact");
        var safe = cli(name, "--redact");
        assertFalse(raw.report().redacted());
        assertTrue(safe.report().redacted());
        assertEquals(safe.json(), cli(name).json());
        for (String marker : List.of("FAKE_GC_TOKEN", "gc-secret.invalid", "192.0.2.41", "gc-private")) {
            assertTrue(raw.json().contains(marker), marker);
            assertFalse(safe.json().contains(marker), marker);
        }
        assertTrue(safe.json().contains("90M->12M(128M) 3ms"));
    }

    @Test void neg08ResourceLimits() throws Exception {
        var budget = cli(HEALTHY, "--max-bytes", "900").report();
        refused(budget, "BUDGET_EXCEEDED");
        assertNotNull(budget.truncationSummary());
        assertTrue(budget.budgetExceeded());
        var limit = cli(HEALTHY, "--max-file-bytes", "100").report();
        refused(limit, "INPUT_LIMIT_EXCEEDED");
        assertTrue(limit.evidence().isEmpty());
    }

    @Test void realJdk17DecoratorLayoutsAndRotationControls() throws Exception {
        // Real HotSpot JDK 17.0.21.1 PID-only: under default AUTO single numeric decorator is left null with warning,
        // and under explicit --numeric-decorator-layout pid-only the constant PID is extracted cleanly.
        var pidOnlyAuto = cli("gc_jdk17_pid_only").report();
        assertEquals("SINGLE_FILE", pidOnlyAuto.comparability().status());
        assertEquals("G1_ONLY", pidOnlyAuto.comparability().collectorStatus());
        assertNull(pidOnlyAuto.inputs().get(0).pid());
        assertTrue(pidOnlyAuto.parseWarnings().stream().anyMatch(w -> w.contains("Ambiguous single numeric decorator")));
        assertTrue(pidOnlyAuto.refusals().isEmpty());

        var pidOnlyDeclared = cli("gc_jdk17_pid_only", "--numeric-decorator-layout", "pid-only").report();
        assertEquals("SINGLE_FILE", pidOnlyDeclared.comparability().status());
        assertNotNull(pidOnlyDeclared.inputs().get(0).pid());
        assertTrue(pidOnlyDeclared.refusals().isEmpty());

        // DOT-015 Audit 026 negative control: constant-TID slices of real JDK 17 tid-only capture (lines 20-49 & 50-109)
        // must NEVER claim pid != null or EXPLICIT_PID_MATCH under default AUTO.
        List<String> tidLines = Files.readAllLines(ROOT.resolve("gc_jdk17_tid_only/gc.log"));
        String slice1 = String.join("\n", tidLines.subList(19, Math.min(49, tidLines.size()))) + "\n";
        String slice2 = String.join("\n", tidLines.subList(49, Math.min(109, tidLines.size()))) + "\n";
        var tidSlices = analyze(slice1, slice2);
        assertNull(tidSlices.inputs().get(0).pid());
        assertNull(tidSlices.inputs().get(1).pid());
        assertNotEquals("EXPLICIT_PID_MATCH", tidSlices.comparability().identityProvenance());

        // Real HotSpot JDK 17.0.21.1 PID+TID (multiple distinct TIDs, constant PID)
        var pidTid = cli("gc_jdk17_pid_tid").report();
        assertEquals("SINGLE_FILE", pidTid.comparability().status());
        assertEquals("G1_ONLY", pidTid.comparability().collectorStatus());
        assertNotNull(pidTid.inputs().get(0).pid());
        assertTrue(pidTid.refusals().isEmpty());

        // Real HotSpot JDK 17.0.21.1 TID-only (multiple distinct TIDs; must NOT mislabel TID as PID)
        var tidOnly = cli("gc_jdk17_tid_only").report();
        assertEquals("SINGLE_FILE", tidOnly.comparability().status());
        assertEquals("G1_ONLY", tidOnly.comparability().collectorStatus());
        assertNull(tidOnly.inputs().get(0).pid());
        assertTrue(tidOnly.parseWarnings().stream().anyMatch(w -> w.contains("tid-only")));
        assertTrue(tidOnly.refusals().isEmpty());

        // Real HotSpot JDK 17.0.21.1 same-process rotated PID+TID positive control
        var rotated = cli("gc_jdk17_rotated_pid_tid").report();
        assertEquals("COMPARABLE", rotated.comparability().status());
        assertEquals("EXPLICIT_PID_MATCH", rotated.comparability().identityProvenance());
        assertEquals("G1_ONLY", rotated.comparability().collectorStatus());
        assertEquals(2, rotated.inputs().size());
        assertTrue(rotated.refusals().isEmpty());

        // Negative rotation controls on real JDK 17 rotated fixture: PID mismatch & wall-clock boot-epoch shift.
        String rot1 = Files.readString(ROOT.resolve("gc_jdk17_rotated_pid_tid/gc_01.log"));
        String rot2 = Files.readString(ROOT.resolve("gc_jdk17_rotated_pid_tid/gc_02.log"));
        String origPid = rotated.inputs().get(0).pid();
        var pidMismatch = analyze(rot1, rot2.replace("[" + origPid + "]", "[99999]"));
        refused(pidMismatch, "INCOMPARABLE_LOGS");
        var epochShift = analyze(rot1, rot2.replace("T01:46:", "T01:56:"));
        refused(epochShift, "INCOMPARABLE_LOGS");
    }

    @Test void syntheticPackIsReproducible() throws Exception {
        GcFixtureGenerator.generate(ROOT.resolve(HEALTHY + "/gc.log"), dir);
        try (var files = Files.walk(dir)) {
            var logs = files.filter(Files::isRegularFile).toList();
            assertEquals(9, logs.size());
            for (Path file : logs) {
                String frozen = Files.readString(ROOT.resolve(dir.relativize(file))).replace("\r\n", "\n");
                assertEquals(frozen, Files.readString(file), file.toString());
            }
        }
    }
}
