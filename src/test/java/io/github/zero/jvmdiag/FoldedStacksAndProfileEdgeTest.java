package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.profile.ProfileAnalyzer;
import io.github.zero.jvmdiag.profile.ProfileReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FoldedStacksAndProfileEdgeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ProfileAnalyzer analyzer = new ProfileAnalyzer(MAPPER);

    @TempDir Path temp;

    private static List<List<Integer>> resolveLineRanges(ProfileReport report, List<ProfileReport.Frame> frames) {
        return frames.stream().map(frame -> {
            ProfileReport.Evidence ev = report.evidence().get(frame.evidence_id());
            assertNotNull(ev, "Missing evidence for " + frame.evidence_id());
            return ev.raw_line_range();
        }).toList();
    }

    private static void assertEvidenceLineRanges(
            ProfileReport report,
            List<ProfileReport.Frame> frames,
            List<List<Integer>> expectedRanges) {
        assertEquals(expectedRanges, resolveLineRanges(report, frames));
    }

    @Test
    void tiedFramesDoNotLeakRawSecretOrderingWhenRedacted() throws Exception {
        // Reverse the raw IPs so raw lexical order flips while redacted frame names stay identical.
        Path first = temp.resolve("a.folded");
        Path second = temp.resolve("b.folded");
        Files.writeString(first,
                "root;com.example.Call/10.0.0.1 10\nroot;com.example.Call/10.0.0.9 10\n");
        Files.writeString(second,
                "root;com.example.Call/10.0.0.9 10\nroot;com.example.Call/10.0.0.1 10\n");

        ProfileReport r1 = analyzer.analyze(first, "cpu", "samples", 10, true, 16_384, 1_048_576, 1000);
        ProfileReport r2 = analyzer.analyze(second, "cpu", "samples", 10, true, 16_384, 1_048_576, 1000);
        var f1 = (ProfileReport.Flame) r1.summary();
        var f2 = (ProfileReport.Flame) r2.summary();

        assertEquals(2, f1.top_self().size());
        assertEquals(2, f2.top_self().size());
        assertEquals(
                f1.top_self().stream().map(f -> f.frame() + ":" + f.samples()).toList(),
                f2.top_self().stream().map(f -> f.frame() + ":" + f.samples()).toList());
        assertFalse(MAPPER.writeValueAsString(r1).contains("10.0.0."));
        assertFalse(MAPPER.writeValueAsString(r2).contains("10.0.0."));

        // DOT-028: verify resolved evidence raw_line_range order on BOTH inputs for top_self and top_inclusive.
        List<List<Integer>> expectedSelfRanges = List.of(List.of(1, 1), List.of(2, 2));
        assertEvidenceLineRanges(r1, f1.top_self(), expectedSelfRanges);
        assertEvidenceLineRanges(r2, f2.top_self(), expectedSelfRanges);

        List<List<Integer>> expectedInclusiveRanges = List.of(List.of(1, 2), List.of(1, 1), List.of(2, 2));
        assertEvidenceLineRanges(r1, f1.top_inclusive(), expectedInclusiveRanges);
        assertEvidenceLineRanges(r2, f2.top_inclusive(), expectedInclusiveRanges);

        // Controlled negative check: swapping the two tied entries (as raw-secret sorting would on r2) must fail.
        List<ProfileReport.Frame> brokenOrder = List.of(f2.top_self().get(1), f2.top_self().get(0));
        assertThrows(AssertionError.class, () -> assertEvidenceLineRanges(r2, brokenOrder, expectedSelfRanges));

        // top=1 must deterministically retain line [1,1] for top_self on BOTH inputs; top=2 keeps root + [1,1] for top_inclusive.
        ProfileReport top1First = analyzer.analyze(first, "cpu", "samples", 1, true, 16_384, 1_048_576, 1000);
        ProfileReport top1Second = analyzer.analyze(second, "cpu", "samples", 1, true, 16_384, 1_048_576, 1000);
        assertEvidenceLineRanges(top1First, ((ProfileReport.Flame) top1First.summary()).top_self(), List.of(List.of(1, 1)));
        assertEvidenceLineRanges(top1Second, ((ProfileReport.Flame) top1Second.summary()).top_self(), List.of(List.of(1, 1)));

        ProfileReport top2First = analyzer.analyze(first, "cpu", "samples", 2, true, 16_384, 1_048_576, 1000);
        ProfileReport top2Second = analyzer.analyze(second, "cpu", "samples", 2, true, 16_384, 1_048_576, 1000);
        assertEvidenceLineRanges(top2First, ((ProfileReport.Flame) top2First.summary()).top_inclusive(),
                List.of(List.of(1, 2), List.of(1, 1)));
        assertEvidenceLineRanges(top2Second, ((ProfileReport.Flame) top2Second.summary()).top_inclusive(),
                List.of(List.of(1, 2), List.of(1, 1)));
    }

    @Test
    void tiedRedactedFramesWithSameFirstLineBreakTiesByLastLine() throws Exception {
        // Both frames share firstLine=1 and total inclusive samples=10, while raw lexical order (10.0.0.1 < 10.0.0.9)
        // opposes lastLine order ([1,2] < [1,3]); ranking must strictly follow lastLine ascending.
        Path input = temp.resolve("same-first-line.folded");
        Files.writeString(input, String.join("\n",
                "svc/10.0.0.9;svc/10.0.0.1 5",
                "svc/10.0.0.9;leafA 5",
                "svc/10.0.0.1;leafB 5",
                ""));
        ProfileReport report = analyzer.analyze(input, "cpu", "samples", 10, true, 16_384, 1_048_576, 1000);
        var flame = (ProfileReport.Flame) report.summary();
        var svcFrames = flame.top_inclusive().stream()
                .filter(f -> f.frame().equals("svc/[REDACTED_IP]"))
                .toList();
        assertEquals(2, svcFrames.size());
        assertEvidenceLineRanges(report, svcFrames, List.of(List.of(1, 2), List.of(1, 3)));
        assertThrows(AssertionError.class, () -> assertEvidenceLineRanges(
                report, List.of(svcFrames.get(1), svcFrames.get(0)), List.of(List.of(1, 2), List.of(1, 3))));
    }

    @Test
    void foldedStacksNearLongMaxCompareWithoutOverflowAndRejectSumOverflow() throws Exception {
        Path nearMax = temp.resolve("near-max.folded");
        long bigA = Long.MAX_VALUE - 5;
        long bigB = 3;
        Files.writeString(nearMax, "a " + bigA + "\nb " + bigB + "\n");

        ProfileReport ok = analyzer.analyze(nearMax, "cpu", "samples", 10, true, 16_384, 1_048_576, 1000);
        assertTrue(ok.refusals().isEmpty());
        var self = ((ProfileReport.Flame) ok.summary()).top_self();
        assertEquals("a", self.get(0).frame());
        assertEquals(bigA, self.get(0).samples());

        Path overflow = temp.resolve("overflow.folded");
        Files.writeString(overflow, "a " + Long.MAX_VALUE + "\nb 1\n");
        ProfileReport bad = analyzer.analyze(overflow, "cpu", "samples", 10, true, 16_384, 1_048_576, 1000);
        assertTrue(bad.refusals().stream().anyMatch(r -> "INVALID_INPUT".equals(r.code())));
    }

    @Test
    void histogramHandlesPidPrefixModulesMismatchAndMalformedInputs() throws Exception {
        Path ok = temp.resolve("histo-ok.txt");
        Files.writeString(ok, String.join("\n",
                "12345:",
                " num     #instances         #bytes  class name (module)",
                "-------------------------------------------------------",
                "   1:             2            100  [B (java.base@21)",
                "   2:             1             50  java.lang.String (java.base@21)",
                "Total             3            150",
                ""));
        var parsed = analyzer.analyzeWithMetadata(ok, null, null, 10, true, 16_384, 1_048_576, 1000, 0, l -> false);
        assertEquals("12345", parsed.observedPid());
        assertTrue(((ProfileReport.Histo) parsed.report().summary()).totals_reconciled());

        Path mismatch = temp.resolve("histo-mismatch.txt");
        Files.writeString(mismatch, String.join("\n",
                " num     #instances         #bytes  class name",
                "   1:             2            100  [B",
                "Total             9            999",
                ""));
        ProfileReport mm = analyzer.analyze(mismatch, null, null, 10, true, 16_384, 1_048_576, 1000);
        assertTrue(mm.refusals().stream().anyMatch(r -> "TOTAL_MISMATCH".equals(r.code())));

        Path nonMono = temp.resolve("histo-nonmono.txt");
        Files.writeString(nonMono, String.join("\n",
                " num     #instances         #bytes  class name",
                "   1:             1             50  [B",
                "   2:             1            100  java.lang.String",
                "Total             2            150",
                ""));
        assertTrue(analyzer.analyze(nonMono, null, null, 10, true, 16_384, 1_048_576, 1000)
                .refusals().stream().anyMatch(r -> "INVALID_INPUT".equals(r.code())));

        Path emptyTotal = temp.resolve("histo-empty.txt");
        Files.writeString(emptyTotal, " num #instances #bytes class name\nTotal 0 0\n");
        assertTrue(analyzer.analyze(emptyTotal, null, null, 10, true, 16_384, 1_048_576, 1000)
                .refusals().stream().anyMatch(r -> "INVALID_INPUT".equals(r.code())));
    }
}
