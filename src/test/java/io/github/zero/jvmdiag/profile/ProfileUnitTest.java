package io.github.zero.jvmdiag.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.util.*;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;
import static org.junit.jupiter.api.Assertions.*;

class ProfileUnitTest {
    @Test void checkedSumAndTies() {
        var stacks = new FoldedStacks();
        stacks.accept("z\t3", 1);
        stacks.accept("a 3", 2);
        var s = stacks.summarize("alloc", "bytes", 1, true, new EvidenceIndex("f0"));
        assertEquals("a", s.top_self().get(0).frame());
        assertEquals(6, s.total_samples());
        assertThrows(ArithmeticException.class, () -> stacks.accept("z " + Long.MAX_VALUE, 3));
    }

    @ParameterizedTest @ValueSource(strings = {"a; 5", "a 0", "a -1", "a 1.0", "a", "<svg>"})
    void invalidStack(String line) {
        assertThrows(IllegalArgumentException.class, () -> new FoldedStacks().accept(line, 1));
    }

    @Test void missingTotalAndByteMismatch() {
        var h = new Histogram();
        var index = new EvidenceIndex("h0");
        h.accept("num #instances #bytes class name", 1, 1, true, index);
        h.accept("1: 3 96 [I", 2, 1, true, index);
        assertThrows(IllegalArgumentException.class, () -> h.summarize(index));
        h.accept("Total 3 97", 3, 1, true, index);
        assertFalse(h.summarize(index).totals_reconciled());
    }

    @Test void enforcesNonIncreasingBytesOrderAcrossAllRows() {
        // Equal-bytes tie is valid.
        var tie = new Histogram();
        var tieIdx = new EvidenceIndex("h0");
        tie.accept("num #instances #bytes class name", 1, 1, true, tieIdx);
        tie.accept("1: 2 64 [B", 2, 1, true, tieIdx);
        tie.accept("2: 1 64 java.lang.String", 3, 1, true, tieIdx);
        tie.accept("Total 3 128", 4, 1, true, tieIdx);
        assertTrue(tie.summarize(tieIdx).totals_reconciled());

        // Inverted bytes order (16B then 1600B) even with --top 1 must be rejected.
        var inv = new Histogram();
        var invIdx = new EvidenceIndex("h0");
        inv.accept("num #instances #bytes class name", 1, 1, true, invIdx);
        inv.accept("1: 1 16 app.Small", 2, 1, true, invIdx);
        assertThrows(IllegalArgumentException.class,
                () -> inv.accept("2: 1 1600 app.Big", 3, 1, true, invIdx));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void rejectsBrokenEvidenceAndWrongByteCounts(boolean flame) throws Exception {
        var r = new ProfileAnalyzer(new ObjectMapper()).analyze(
                Path.of(flame ? "fixtures/flame/recursive.folded" : "fixtures/histo/arrays.txt"),
                flame ? "wall" : null, flame ? "ns" : null, 10, true, 1100, 10000, 100);
        int bytes = r.truncation_summary().actual_bytes();
        assertThrows(IllegalStateException.class, () -> ProfileSemanticValidator.validate(r, 1100, bytes - 1));
        var id = r.evidence().keySet().iterator().next();
        var old = r.evidence().remove(id);
        assertThrows(IllegalStateException.class, () -> ProfileSemanticValidator.validate(r, 1100, bytes));
        r.evidence().put(id, new Evidence(id, old.source_file_id(), List.of(1, 999)));
        assertThrows(IllegalStateException.class, () -> ProfileSemanticValidator.validate(r, 1100, bytes));
        r.evidence().put(id, new Evidence(id, "g0", old.raw_line_range()));
        assertThrows(IllegalStateException.class, () -> ProfileSemanticValidator.validate(r, 1100, bytes));
        r.evidence().put(id, old);
        if (!flame) {
            r.refusals().clear();
            assertThrows(IllegalStateException.class, () -> ProfileSemanticValidator.validate(r, 1100, bytes));
        }
    }
}
