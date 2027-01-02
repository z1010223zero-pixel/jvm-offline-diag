package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import io.github.zero.jvmdiag.model.ParsedGcLog.Event;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

final class GcComparabilityChecker {
    /** Maximum allowed drift between paired wall-clock and uptime boot-epoch (wall - uptime) estimates. */
    static final double BOOT_EPOCH_TOLERANCE_MS = 2_000.0;

    record Window(Double ms, BigDecimal exactMs, String source, String status, Double ratio, boolean overlap) {}
    record Result(Comparability comparison, Window window, List<Refusal> refusals, double total) {}

    Result check(List<ParsedGcLog> logs, List<Event> events, int minutes) {
        boolean multi = logs.size() > 1;
        boolean ordered = true, complete = true, unified = true, identity = true;
        Set<String> hashes = new HashSet<>(), collectors = new HashSet<>(), pids = new HashSet<>(),
                versions = new HashSet<>();
        int pidCount = 0;
        BigDecimal wall = null, up = null;
        Double minBootEpoch = null, maxBootEpoch = null;
        boolean missing = false;
        for (var log : logs) {
            var input = log.input();
            hashes.add(input.fileHashSha256());
            if (input.detectedCollector() != null) collectors.add(input.detectedCollector());
            else missing = true;
            if (input.pid() != null) {
                pids.add(input.pid());
                pidCount++;
            }
            if (log.version() != null) versions.add(log.version());
            identity &= !log.identityConflict();
            unified &= input.detectedLogFormat().equals("UNIFIED_XLOG_GC");
            complete &= log.incomplete().isEmpty();
            ordered &= !log.reversed();
            if (log.first().wallExact() != null) {
                if (wall != null && wall.compareTo(log.first().wallExact()) > 0) ordered = false;
                wall = log.last().wallExact();
            }
            if (log.first().uptimeExact() != null) {
                if (up != null && up.compareTo(log.first().uptimeExact()) > 0) ordered = false;
                up = log.last().uptimeExact();
            }
            if (log.minBootEpochMs() != null && log.maxBootEpochMs() != null) {
                minBootEpoch = minBootEpoch == null ? log.minBootEpochMs() : Math.min(minBootEpoch, log.minBootEpochMs());
                maxBootEpoch = maxBootEpoch == null ? log.maxBootEpochMs() : Math.max(maxBootEpoch, log.maxBootEpochMs());
            }
        }
        double bootEpochDriftMs = (minBootEpoch != null && maxBootEpoch != null) ? (maxBootEpoch - minBootEpoch) : 0.0;
        boolean bootEpochConsistent = bootEpochDriftMs <= BOOT_EPOCH_TOLERANCE_MS;
        boolean mixed = collectors.size() > 1 || collectors.contains("MIXED");
        boolean nonG1 = !mixed && !collectors.isEmpty() && !collectors.contains("G1");
        boolean g1 = !mixed && !nonG1 && !missing;
        String collector = mixed ? "MIXED_COLLECTORS" : nonG1 ? "NON_G1" : g1 ? "G1_ONLY" : "UNKNOWN";
        boolean pid = pidCount == logs.size() && pids.size() == 1;
        boolean continuity = logs.stream().allMatch(l -> l.first().uptimeExact() != null);
        identity &= versions.size() <= 1 && bootEpochConsistent && (pid || pidCount == 0 && (!multi || continuity));
        BigDecimal sumExact = events.stream()
                .filter(e -> e.type().stw())
                .map(Event::durationExact)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Window window = measure(logs, events, true, sumExact);
        if (window.exactMs() == null || window.status().equals("INVALID_WINDOW_OVERFLOW")
                || window.exactMs().signum() == 0 && sumExact.signum() > 0) {
            Window fallback = measure(logs, events, false, sumExact);
            if (fallback.exactMs() != null && (window.exactMs() == null || fallback.ratio() != null)) window = fallback;
        }
        boolean duplicate = multi && window.exactMs() != null && duplicateSummary(events, window.source().equals("WALL_CLOCK"));
        BigDecimal maxWindowMs = BigDecimal.valueOf(minutes * 60_000L);
        boolean within = !multi || window.exactMs() == null || window.exactMs().compareTo(maxWindowMs) <= 0;
        String identityDetail = !bootEpochConsistent
                ? "Paired wall-clock vs uptime boot-epoch drift " + Math.round(bootEpochDriftMs)
                  + "ms exceeds 2000ms tolerance (possible JVM restart, PID reuse, or wall-clock jump; conservatively refused)"
                : !identity ? "Conflicting or incomplete PID, JVM version, or identity metadata"
                : (multi && !pid)
                  ? "Inferred uptime continuity only (not confirmed JVM identity)"
                  : "Consistent PID or uptime continuity and JVM version";
        String clockDetail = !bootEpochConsistent
                ? "Paired wall-clock vs uptime boot-epoch drift " + Math.round(bootEpochDriftMs)
                  + "ms exceeds 2000ms tolerance (conservatively refused without claiming separate physical JVM proof)"
                : !ordered ? "Timestamp or uptime regressed within or across GC files"
                : window.exactMs() == null ? "No shared clock for the GC window"
                : "Chronological file order on available clocks and paired clock consistency within 2000ms tolerance";
        if (duplicate) clockDetail += ". Duplicate GC summary across rotations";
        var checks = List.of(
                new Check("UNIQUE_INDEPENDENT_FILES", hashes.size() == logs.size(), "Distinct SHA-256 digests"),
                new Check("UNIFIED_LOG_FORMAT", unified, "Unified GC decorators"),
                new Check("SINGLE_G1_COLLECTOR", g1, collector),
                new Check("PID_MATCH", identity, identityDetail),
                new Check("TIMESTAMP_OR_UPTIME_MONOTONIC", ordered && bootEpochConsistent && !duplicate && window.exactMs() != null,
                        clockDetail),
                new Check("NO_OVERLAPPING_STW_EVENTS", !window.overlap(), "Disjoint STW intervals"),
                new Check("TIME_WINDOW_WITHIN_LIMIT", within, "Rotation limit in minutes " + minutes),
                new Check("COMPLETE_GC_CYCLES", complete, "All starts closed"));
        boolean incomparable = !identity || !ordered || !bootEpochConsistent || duplicate || window.overlap() || !within ||
                multi && (hashes.size() != logs.size() || !unified || !g1 || !complete || window.exactMs() == null);
        var refusals = new ArrayList<Refusal>();
        if (!unified) refusals.add(new Refusal("UNSUPPORTED_LOG_FORMAT", "Expected Unified GC logging"));
        if (mixed) refusals.add(new Refusal("MIXED_COLLECTORS", "Conflicting collectors"));
        if (nonG1) refusals.add(new Refusal("UNSUPPORTED_COLLECTOR", "Only G1 can be analyzed"));
        if (!complete) refusals.add(new Refusal("TRUNCATED_LOG", "Incomplete GC events",
                List.of("closing_summary"), logs.stream().flatMap(l -> l.incomplete().stream())
                .limit(3).map(EvidenceItem::evidenceId).toList()));
        String reason = incomparable ? "Failed checks " + checks.stream().filter(c -> !c.passed())
                .map(Check::check).toList() : null;
        if (incomparable) refusals.add(new Refusal("INCOMPARABLE_LOGS", reason));
        if (!incomparable && unified && !nonG1 && !mixed && (!g1 || events.isEmpty() || window.ratio() == null))
            refusals.add(new Refusal("INSUFFICIENT_EVIDENCE", "Need G1 events and a valid window",
                    List.of(!g1 ? "collector" : events.isEmpty() ? "events" : window.status()), List.of()));
        var comparison = new Comparability(incomparable ? "INCOMPARABLE" : multi ? "COMPARABLE" : "SINGLE_FILE",
                collector, checksIdentity(incomparable, multi, pid), checks, reason);
        if (incomparable || !complete || !unified || !g1) {
            window = new Window(null, null, "NONE", !incomparable && window.exactMs() == null
                    ? "MISSING_TIMESTAMPS" : "INCOMPARABLE", null, window.overlap());
        }
        return new Result(comparison, window, refusals, sumExact.doubleValue());
    }

    private record EventKey(int id, ParsedGcLog.Type type) {}

    private boolean duplicateSummary(List<Event> events, boolean wall) {
        // Equal boundary timestamps are legal, but replayed summaries (including
        // concurrent cycles and zero-duration pauses) need not overlap in STW time.
        Map<EventKey, String> sources = new HashMap<>();
        BigDecimal previous = null;
        for (Event event : events) {
            BigDecimal end = event.end().valueExact(wall);
            if (previous == null || end == null || end.compareTo(previous) != 0) sources.clear();
            previous = end;
            var key = new EventKey(event.evidence().gcId(), event.type());
            String source = event.evidence().sourceFileId();
            String seen = sources.putIfAbsent(key, source);
            if (seen != null && !seen.equals(source)) return true;
        }
        return false;
    }

    private String checksIdentity(boolean failed, boolean multi, boolean pid) {
        if (failed) return "UNVERIFIED";
        if (!multi) return "SINGLE_FILE";
        return pid ? "EXPLICIT_PID_MATCH" : "INFERRED_UPTIME_CONTINUITY";
    }

    private Window measure(List<ParsedGcLog> logs, List<Event> events, boolean wall, BigDecimal sumExact) {
        Window missing = new Window(null, null, "NONE", "MISSING_TIMESTAMPS", null, false);
        BigDecimal first = null, last = null;
        BigDecimal previousEnd = null;
        boolean overlap = false;
        for (var log : logs) {
            BigDecimal logFirst = log.first().valueExact(wall);
            BigDecimal logLast = log.last().valueExact(wall);
            if (logFirst == null || logLast == null) return missing;
            if (events.isEmpty()) {
                if (first == null || logFirst.compareTo(first) < 0) first = logFirst;
                if (last == null || logLast.compareTo(last) > 0) last = logLast;
            }
        }
        for (var e : events) {
            BigDecimal start = e.startMsExact(wall), end = e.end().valueExact(wall);
            if (start == null || end == null) return missing;
            if (first == null || start.compareTo(first) < 0) first = start;
            if (last == null || end.compareTo(last) > 0) last = end;
            if (e.type().stw()) {
                if (previousEnd != null && start.compareTo(previousEnd) < 0) overlap = true;
                previousEnd = end;
            }
        }
        BigDecimal spanExact = (first != null && last != null && last.compareTo(first) > 0)
                ? last.subtract(first)
                : BigDecimal.ZERO;
        double spanMs = spanExact.doubleValue();
        String source = wall ? "WALL_CLOCK" : "UPTIME";
        if (events.size() == 1 || spanExact.signum() <= 0)
            return new Window(spanMs, spanExact, source, "INSUFFICIENT_WINDOW", null, overlap);
        if (sumExact.compareTo(spanExact) > 0)
            return new Window(spanMs, spanExact, source, "INVALID_WINDOW_OVERFLOW", null, overlap);
        BigDecimal ratioExact = spanExact.subtract(sumExact).divide(spanExact, MathContext.DECIMAL128);
        return new Window(spanMs, spanExact, source, "VALID", ratioExact.doubleValue(), overlap);
    }
}
