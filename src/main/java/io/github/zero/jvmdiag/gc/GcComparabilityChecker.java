package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import io.github.zero.jvmdiag.model.ParsedGcLog.Event;
import java.util.*;

final class GcComparabilityChecker {
    /** Maximum allowed drift between paired wall-clock and uptime boot-epoch (wall - uptime) estimates. */
    static final double BOOT_EPOCH_TOLERANCE_MS = 2_000.0;

    record Window(Double ms, String source, String status, Double ratio, boolean overlap) {}
    record Result(Comparability comparison, Window window, List<Refusal> refusals, double total) {}

    Result check(List<ParsedGcLog> logs, List<Event> events, int minutes) {
        boolean multi = logs.size() > 1;
        boolean ordered = true, complete = true, unified = true, identity = true;
        Set<String> hashes = new HashSet<>(), collectors = new HashSet<>(), pids = new HashSet<>(),
                versions = new HashSet<>();
        int pidCount = 0;
        Double wall = null, up = null;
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
            if (log.first().wall() != null) {
                if (wall != null && wall > log.first().wall()) ordered = false;
                wall = log.last().wall();
            }
            if (log.first().uptime() != null) {
                if (up != null && up > log.first().uptime()) ordered = false;
                up = log.last().uptime();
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
        boolean continuity = logs.stream().allMatch(l -> l.first().uptime() != null);
        identity &= versions.size() <= 1 && bootEpochConsistent && (pid || pidCount == 0 && (!multi || continuity));
        double sum = events.stream().filter(e -> e.type().stw()).mapToDouble(Event::duration).sum();
        Window window = measure(logs, events, true, sum);
        if (window.ms() == null || window.status().equals("INVALID_WINDOW_OVERFLOW")
                || window.ms() == 0 && sum > 0) {
            Window fallback = measure(logs, events, false, sum);
            if (fallback.ms() != null && (window.ms() == null || fallback.ratio() != null)) window = fallback;
        }
        boolean duplicate = multi && window.ms() != null && duplicateSummary(events, window.source().equals("WALL_CLOCK"));
        boolean within = !multi || window.ms() == null || window.ms() <= minutes * 60000.0;
        String identityDetail = !bootEpochConsistent
                ? "Paired wall-clock vs uptime boot-epoch drift " + Math.round(bootEpochDriftMs)
                  + "ms exceeds 2000ms tolerance (possible JVM restart, PID reuse, or wall-clock jump; conservatively refused)"
                : (multi && !pid && identity)
                  ? "Inferred uptime continuity only (not confirmed JVM identity)"
                  : "Consistent PID or uptime continuity and JVM version";
        String clockDetail = !bootEpochConsistent
                ? "Paired wall-clock vs uptime boot-epoch drift " + Math.round(bootEpochDriftMs)
                  + "ms exceeds 2000ms tolerance (conservatively refused without claiming separate physical JVM proof)"
                : "Chronological file order on available clocks and paired clock consistency within 2000ms tolerance";
        if (duplicate) clockDetail += ". Duplicate GC summary across rotations";
        var checks = List.of(
                new Check("UNIQUE_INDEPENDENT_FILES", hashes.size() == logs.size(), "Distinct SHA-256 digests"),
                new Check("UNIFIED_LOG_FORMAT", unified, "Unified GC decorators"),
                new Check("SINGLE_G1_COLLECTOR", g1, collector),
                new Check("PID_MATCH", identity, identityDetail),
                new Check("TIMESTAMP_OR_UPTIME_MONOTONIC", ordered && bootEpochConsistent && !duplicate && window.ms() != null,
                        clockDetail),
                new Check("NO_OVERLAPPING_STW_EVENTS", !window.overlap(), "Disjoint STW intervals"),
                new Check("TIME_WINDOW_WITHIN_LIMIT", within, "Rotation limit in minutes " + minutes),
                new Check("COMPLETE_GC_CYCLES", complete, "All starts closed"));
        boolean incomparable = !identity || !ordered || !bootEpochConsistent || duplicate || window.overlap() || !within ||
                multi && (hashes.size() != logs.size() || !unified || !g1 || !complete || window.ms() == null);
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
            window = new Window(null, "NONE", !incomparable && window.ms() == null
                    ? "MISSING_TIMESTAMPS" : "INCOMPARABLE", null, window.overlap());
        }
        return new Result(comparison, window, refusals, sum);
    }

    private record EventKey(int id, ParsedGcLog.Type type) {}

    private boolean duplicateSummary(List<Event> events, boolean wall) {
        // Equal boundary timestamps are legal, but replayed summaries (including
        // concurrent cycles and zero-duration pauses) need not overlap in STW time.
        Map<EventKey, String> sources = new HashMap<>();
        double previous = Double.NEGATIVE_INFINITY;
        for (Event event : events) {
            double end = event.end().value(wall);
            if (end != previous) sources.clear();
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

    private Window measure(List<ParsedGcLog> logs, List<Event> events, boolean wall, double sum) {
        Window missing = new Window(null, "NONE", "MISSING_TIMESTAMPS", null, false);
        double first = Double.POSITIVE_INFINITY, last = Double.NEGATIVE_INFINITY;
        double previousEnd = Double.NEGATIVE_INFINITY;
        boolean overlap = false;
        for (var log : logs) {
            if (log.first().value(wall) == null) return missing;
            if (events.isEmpty()) {
                first = Math.min(first, log.first().value(wall));
                last = Math.max(last, log.last().value(wall));
            }
        }
        for (var e : events) {
            Double start = e.startMs(wall), end = e.end().value(wall);
            if (start == null || end == null) return missing;
            first = Math.min(first, start);
            last = Math.max(last, end);
            if (e.type().stw()) {
                if (start < previousEnd) overlap = true;
                previousEnd = end;
            }
        }
        double span = Math.max(0, last - first);
        String source = wall ? "WALL_CLOCK" : "UPTIME";
        if (events.size() == 1 || span <= 0)
            return new Window(span, source, "INSUFFICIENT_WINDOW", null, overlap);
        if (sum > span) return new Window(span, source, "INVALID_WINDOW_OVERFLOW", null, overlap);
        return new Window(span, source, "VALID", (span - sum) / span, overlap);
    }
}
