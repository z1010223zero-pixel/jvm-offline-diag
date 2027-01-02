package io.github.zero.jvmdiag.model;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import io.github.zero.jvmdiag.model.GcReport.*;

public record ParsedGcLog(InputFileMeta input, List<Event> events, List<EvidenceItem> incomplete,
                          List<String> warnings, Time first, Time last, boolean reversed,
                          boolean identityConflict, String version, EvidenceItem banner,
                          Double minBootEpochMs, Double maxBootEpochMs) {
    public record Time(Double wall, Double uptime, String raw, BigDecimal wallExact, BigDecimal uptimeExact) {
        public Time(Double wall, Double uptime, String raw) {
            this(wall, uptime, raw,
                    wall == null ? null : BigDecimal.valueOf(wall),
                    uptime == null ? null : BigDecimal.valueOf(uptime));
        }

        public Double value(boolean wallClock) { return wallClock ? wall : uptime; }

        public BigDecimal valueExact(boolean wallClock) { return wallClock ? wallExact : uptimeExact; }
    }

    public enum Type {
        G1_YOUNG_NORMAL, G1_YOUNG_CONCURRENT_START, G1_YOUNG_PREPARE_MIXED, G1_YOUNG_MIXED,
        G1_REMARK, G1_CLEANUP, G1_FULL, G1_CONCURRENT_MARK_CYCLE, G1_OTHER;
        public boolean stw() { return this != G1_CONCURRENT_MARK_CYCLE; }
    }

    public enum MarkerKind {
        TO_SPACE_EXHAUSTED, EVACUATION_FAILURE
    }

    public record Marker(MarkerKind kind, EvidenceItem evidence) {}

    public record Delta(double before, double after) {}

    public record Event(Type type, Time start, Time end, double duration, BigDecimal durationExact,
                        Double before, Double after, Double capacity,
                        BigDecimal beforeBytesExact, BigDecimal afterBytesExact, BigDecimal capacityBytesExact,
                        String cause, Map<String, Delta> deltas, List<Marker> markers, EvidenceItem evidence) {
        private static final BigDecimal BYTES_PER_MIB = BigDecimal.valueOf(1024L * 1024L);

        public Event(Type type, Time start, Time end, double duration, Double before, Double after,
                     Double capacity, String cause, Map<String, Delta> deltas, List<Marker> markers,
                     EvidenceItem evidence) {
            this(type, start, end, duration, BigDecimal.valueOf(duration), before, after, capacity,
                    toBytes(before), toBytes(after), toBytes(capacity),
                    cause, deltas, markers, evidence);
        }

        private static BigDecimal toBytes(Double mb) {
            return mb == null || !Double.isFinite(mb) ? null : BigDecimal.valueOf(mb).multiply(BYTES_PER_MIB);
        }

        public BigDecimal startMsExact(boolean wallClock) {
            if (start != null) return start.valueExact(wallClock);
            BigDecimal finish = end.valueExact(wallClock);
            if (finish == null) return null;
            return finish.subtract(durationExact);
        }

        public Double startMs(boolean wallClock) {
            BigDecimal exact = startMsExact(wallClock);
            return exact == null ? null : exact.doubleValue();
        }
    }
}
