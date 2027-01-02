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
        assertEquals(
                ((ProfileReport.Flame) r1.summary()).top_self().stream().map(f -> f.frame() + ":" + f.samples()).toList(),
                ((ProfileReport.Flame) r2.summary()).top_self().stream().map(f -> f.frame() + ":" + f.samples()).toList());
        assertFalse(MAPPER.writeValueAsString(r1).contains("10.0.0."));
        assertEquals(2, ((ProfileReport.Flame) r1.summary()).top_self().size());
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
