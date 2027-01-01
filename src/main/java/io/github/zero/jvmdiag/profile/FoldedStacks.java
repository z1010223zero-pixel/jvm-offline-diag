package io.github.zero.jvmdiag.profile;

import io.github.zero.jvmdiag.redact.Redactor;
import java.util.*;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;

final class FoldedStacks {
    private static final class Weight {
        long samples;
        int first, last;

        void add(long count, int line) {
            if (first == 0) first = line;
            last = line;
            samples += count; // bounded by the checked total, including recursive stacks
        }
    }

    private final Map<String, Weight> inclusive = new HashMap<>();
    private final Map<String, Weight> self = new HashMap<>();
    private long total;

    void accept(String line, int number) {
        int split = Math.max(line.lastIndexOf(' '), line.lastIndexOf('\t'));
        if (split < 1) throw new IllegalArgumentException();
        String raw = line.substring(split + 1);
        long count = Long.parseLong(raw);
        if (count <= 0 || raw.startsWith("+")) throw new IllegalArgumentException();
        total = Math.addExact(total, count);
        var seen = new HashSet<String>();
        String leaf = null;
        for (String part : line.substring(0, split).split(";", -1)) {
            leaf = part.strip();
            if (leaf.isEmpty()) throw new IllegalArgumentException();
            if (seen.add(leaf)) inclusive.computeIfAbsent(leaf, k -> new Weight()).add(count, number);
        }
        self.computeIfAbsent(leaf, k -> new Weight()).add(count, number);
    }

    Flame summarize(String event, String unit, int top, boolean redact, EvidenceIndex evidence) {
        if (total == 0) throw new IllegalArgumentException();
        return new Flame(event, Redactor.redact(unit, redact), total,
                rank(inclusive, top, redact, evidence), rank(self, top, redact, evidence));
    }

    private List<Frame> rank(Map<String, Weight> weights, int top, boolean redact, EvidenceIndex evidence) {
        return weights.entrySet().stream()
                .sorted(Map.Entry.<String, Weight>comparingByValue(Comparator.comparingLong(w -> -w.samples))
                        .thenComparing(Map.Entry::getKey))
                .limit(top).map(entry -> {
                    Weight w = entry.getValue();
                    return new Frame(Redactor.redact(entry.getKey(), redact), w.samples,
                            evidence.range(w.first, w.last));
                }).toList();
    }
}
