package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.JstackReport.Comparability;
import io.github.zero.jvmdiag.model.JstackReport.ComparabilityCheck;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Enforces DOT-002 cross-dump comparability and independent-sampling rules.
 * Refuses cross-dump comparison on duplicate files, non-strictly-increasing timestamps,
 * header mismatches, excessive windows, or missing/mismatched resident JVM thread identity.
 */
public final class ComparabilityChecker {

    public static final int DEFAULT_MAX_WINDOW_MINUTES = 30;

    private static final Set<String> RESIDENT_SYSTEM_THREADS = Set.of(
            "Reference Handler",
            "Finalizer",
            "Signal Dispatcher",
            "Notification Thread",
            "Common-Cleaner",
            "Service Thread",
            "VM Thread",
            "GC Thread#0"
    );

    public Comparability check(List<ParsedDump> dumps, int maxWindowMinutes) {
        if (dumps.size() <= 1) {
            return new Comparability("SINGLE_DUMP", List.of(), null);
        }

        List<ComparabilityCheck> checks = new ArrayList<>();
        List<String> failureReasons = new ArrayList<>();

        // 1. UNIQUE_INDEPENDENT_SAMPLES (reject duplicate file re-uploads)
        Set<String> seenHashes = new HashSet<>();
        int duplicates = 0;
        for (ParsedDump d : dumps) {
            if (!seenHashes.add(d.fileHashSha256())) {
                duplicates++;
            }
        }
        boolean uniquePassed = (duplicates == 0);
        checks.add(new ComparabilityCheck(
                "UNIQUE_INDEPENDENT_SAMPLES",
                uniquePassed,
                uniquePassed
                        ? "All " + dumps.size() + " inputs have distinct SHA-256 digests"
                        : "Detected " + duplicates + " duplicate file digest(s); repeated uploads are not independent samples"
        ));
        if (!uniquePassed) {
            failureReasons.add("duplicate input files detected");
        }

        // 2. JVM_HEADER_MATCH
        String baseHeader = dumps.get(0).jvmHeader();
        boolean headerPassed = (baseHeader != null && !baseHeader.isBlank());
        String headerDetail = headerPassed ? "All dumps share identical JVM banner" : "Missing JVM header in " + dumps.get(0).sourceFileId();
        if (headerPassed) {
            for (int i = 1; i < dumps.size(); i++) {
                String h = dumps.get(i).jvmHeader();
                if (h == null || !h.equals(baseHeader)) {
                    headerPassed = false;
                    headerDetail = "JVM header mismatch between " + dumps.get(0).sourceFileId()
                            + " and " + dumps.get(i).sourceFileId();
                    break;
                }
            }
        }
        checks.add(new ComparabilityCheck("JVM_HEADER_MATCH", headerPassed, headerDetail));
        if (!headerPassed) {
            failureReasons.add(headerDetail);
        }

        // 3. TIMESTAMP_MONOTONIC (strictly increasing; rejects missing, reverse-order, or identical timestamps)
        boolean tsPassed = true;
        String tsDetail = "Timestamps are present and strictly increasing";
        for (int i = 0; i < dumps.size(); i++) {
            if (dumps.get(i).dumpTimestamp() == null) {
                tsPassed = false;
                tsDetail = "Missing timestamp in " + dumps.get(i).sourceFileId();
                break;
            }
            if (i > 0 && !dumps.get(i).dumpTimestamp().isAfter(dumps.get(i - 1).dumpTimestamp())) {
                tsPassed = false;
                tsDetail = "Non-increasing or identical timestamp between "
                        + dumps.get(i - 1).sourceFileId() + " (" + dumps.get(i - 1).dumpTimestampRaw() + ") and "
                        + dumps.get(i).sourceFileId() + " (" + dumps.get(i).dumpTimestampRaw() + ")";
                break;
            }
        }
        checks.add(new ComparabilityCheck("TIMESTAMP_MONOTONIC", tsPassed, tsDetail));
        if (!tsPassed) {
            failureReasons.add(tsDetail);
        }

        // 4. TIME_WINDOW_WITHIN_LIMIT
        boolean windowPassed = false;
        String windowDetail;
        if (!tsPassed) {
            windowDetail = "Cannot verify time window without strictly increasing timestamps";
        } else {
            Duration span = Duration.between(dumps.get(0).dumpTimestamp(), dumps.get(dumps.size() - 1).dumpTimestamp());
            long maxSeconds = (long) maxWindowMinutes * 60L;
            windowPassed = span.getSeconds() <= maxSeconds;
            windowDetail = "Observed span " + span.getSeconds() + "s (limit " + maxSeconds + "s)";
        }
        checks.add(new ComparabilityCheck("TIME_WINDOW_WITHIN_LIMIT", windowPassed, windowDetail));
        if (!windowPassed) {
            failureReasons.add(windowDetail);
        }

        // 5. RESIDENT_THREAD_CONTINUITY (verifies same OS JVM process via resident system thread nid stability)
        boolean continuityPassed = true;
        String continuityDetail = "Resident system thread nids match across all dumps";
        Map<String, String> baseResident = extractResidentNids(dumps.get(0));
        if (baseResident.size() < 2) {
            continuityPassed = false;
            continuityDetail = "Insufficient resident system thread identity in " + dumps.get(0).sourceFileId()
                    + " (found " + baseResident.size() + ", need >= 2)";
        } else {
            for (int i = 1; i < dumps.size(); i++) {
                Map<String, String> curResident = extractResidentNids(dumps.get(i));
                if (curResident.size() < 2) {
                    continuityPassed = false;
                    continuityDetail = "Insufficient resident system thread identity in " + dumps.get(i).sourceFileId();
                    break;
                }
                int shared = 0;
                int matched = 0;
                for (Map.Entry<String, String> e : baseResident.entrySet()) {
                    if (curResident.containsKey(e.getKey())) {
                        shared++;
                        if (e.getValue().equals(curResident.get(e.getKey()))) {
                            matched++;
                        }
                    }
                }
                if (shared < 2 || matched != shared) {
                    continuityPassed = false;
                    continuityDetail = "Resident system thread nid mismatch between "
                            + dumps.get(0).sourceFileId() + " and " + dumps.get(i).sourceFileId()
                            + " (matched " + matched + "/" + shared + "; likely different JVM processes or restart)";
                    break;
                }
            }
        }
        checks.add(new ComparabilityCheck("RESIDENT_THREAD_CONTINUITY", continuityPassed, continuityDetail));
        if (!continuityPassed) {
            failureReasons.add(continuityDetail);
        }

        if (failureReasons.isEmpty()) {
            return new Comparability("COMPARABLE", checks, null);
        }
        return new Comparability("INCOMPARABLE", checks, String.join("; ", failureReasons));
    }

    private static Map<String, String> extractResidentNids(ParsedDump dump) {
        Map<String, String> map = new HashMap<>();
        for (ParsedThread t : dump.threads()) {
            if (RESIDENT_SYSTEM_THREADS.contains(t.name()) && t.nid() != null && !t.nid().isBlank()) {
                map.put(t.name(), t.nid());
            }
        }
        return map;
    }
}
