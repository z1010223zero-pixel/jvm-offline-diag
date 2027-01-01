package io.github.zero.jvmdiag.model;

import java.util.List;
import java.util.Map;
import io.github.zero.jvmdiag.model.GcReport.*;

public record ParsedGcLog(InputFileMeta input, List<Event> events, List<EvidenceItem> incomplete,
                          List<String> warnings, Time first, Time last, boolean reversed,
                          boolean identityConflict, String version, EvidenceItem banner,
                          Double minBootEpochMs, Double maxBootEpochMs) {
    public record Time(Double wall, Double uptime, String raw) {
        public Double value(boolean wallClock) { return wallClock ? wall : uptime; }
    }

    public enum Type {
        G1_YOUNG_NORMAL, G1_YOUNG_CONCURRENT_START, G1_YOUNG_PREPARE_MIXED, G1_YOUNG_MIXED,
        G1_REMARK, G1_CLEANUP, G1_FULL, G1_CONCURRENT_MARK_CYCLE, G1_OTHER;
        public boolean stw() { return this != G1_CONCURRENT_MARK_CYCLE; }
    }

    public record Delta(double before, double after) {}

    public record Event(Type type, Time start, Time end, double duration, Double before, Double after,
                        Double capacity, String cause, Map<String, Delta> deltas, List<EvidenceItem> markers,
                        EvidenceItem evidence) {
        public Double startMs(boolean wallClock) {
            Double finish = end.value(wallClock);
            if (start != null) return start.value(wallClock);
            if (finish == null) return null;
            return finish - duration;
        }
    }
}
