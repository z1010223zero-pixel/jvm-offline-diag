package io.github.zero.jvmdiag.profile;

import java.util.*;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;

final class EvidenceIndex {
    private final String source;
    private final Map<String, Evidence> ranges = new HashMap<>();

    EvidenceIndex(String source) { this.source = source; }

    String range(int first, int last) {
        first = Math.max(1, first);
        last = Math.max(first, last);
        String id = "ev-" + source + "-" + first + "-" + last;
        ranges.putIfAbsent(id, new Evidence(id, source, List.of(first, last)));
        return id;
    }

    static Set<String> references(Summary summary) {
        var ids = new LinkedHashSet<String>();
        if (summary instanceof Flame f) {
            f.top_inclusive().forEach(frame -> ids.add(frame.evidence_id()));
            f.top_self().forEach(frame -> ids.add(frame.evidence_id()));
        } else if (summary instanceof Histo h) {
            ids.add(h.total_evidence_id());
            h.top_classes().forEach(row -> ids.add(row.evidence_id()));
        }
        return ids;
    }

    Map<String, Evidence> retain(Summary summary) {
        var kept = new LinkedHashMap<String, Evidence>();
        for (String id : references(summary)) kept.put(id, ranges.get(id));
        return kept;
    }
}
