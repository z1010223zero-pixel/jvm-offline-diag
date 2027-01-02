package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.JstackReport.Comparability;
import io.github.zero.jvmdiag.model.JstackReport.ComparabilityCheck;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;

import java.time.Duration;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Enforces DOT-002 cross-dump comparability and independent-sampling rules.
 * Refuses cross-dump comparison on duplicate files, non-strictly-increasing timestamps,
 * header mismatches, excessive windows, intra-dump conflicting or cross-dump mismatched
 * # jvm_instance_id / # capture_session headers, or missing/mismatched/ambiguous resident
 * JVM thread (tid + nid) identity.
 * Explicitly distinguishes EXPLICIT_CAPTURE_IDENTITY (non-conflicting matching # jvm_instance_id
 * across all dumps corroborated by resident daemon continuity, with no conflicting # capture_session)
 * from INFERRED_RESIDENT_CONTINUITY (heuristic continuity inferred from >= 3 unique core/resident
 * system threads when # jvm_instance_id is absent, including when only # capture_session is declared)
 * and UNVERIFIED (INCOMPARABLE).
 */
public final class ComparabilityChecker {

    public static final int DEFAULT_MAX_WINDOW_MINUTES = 30;
    public static final String PROVENANCE_SINGLE_DUMP = "SINGLE_DUMP";
    public static final String PROVENANCE_EXPLICIT = "EXPLICIT_CAPTURE_IDENTITY";
    public static final String PROVENANCE_INFERRED = "INFERRED_RESIDENT_CONTINUITY";
    public static final String PROVENANCE_UNVERIFIED = "UNVERIFIED";

    private static final int MIN_RESIDENT_THREADS = 3;

    private static final Set<String> CORE_RESIDENT_THREADS = Set.of(
            "Reference Handler",
            "Finalizer",
            "Signal Dispatcher"
    );

    private static final Set<String> RESIDENT_SYSTEM_THREADS = Set.of(
            "Reference Handler",
            "Finalizer",
            "Signal Dispatcher",
            "Notification Thread",
            "Common-Cleaner",
            "Service Thread",
            "Monitor Deflation Thread",
            "C1 CompilerThread0",
            "C2 CompilerThread0"
    );

    public Comparability check(List<ParsedDump> dumps, int maxWindowMinutes) {
        if (dumps.size() <= 1) {
            return new Comparability("SINGLE_DUMP", PROVENANCE_SINGLE_DUMP, List.of(), null);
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

        // 5. CAPTURE_SESSION_IDENTITY
        // Separately validate ALL # jvm_instance_id= and # capture_session= header declarations.
        // Only non-conflicting, matching # jvm_instance_id= across all dumps (with no # capture_session= conflict)
        // upgrades identity_provenance to EXPLICIT_CAPTURE_IDENTITY; # capture_session= alone is batch metadata
        // and does not independently prove same JVM instance.
        boolean anyJvmInstanceDeclared = dumps.stream().anyMatch(d -> !d.jvmInstanceIds().isEmpty());
        boolean anyCaptureSessionDeclared = dumps.stream().anyMatch(d -> !d.captureSessionIds().isEmpty());
        boolean anyPidDeclared = dumps.stream().anyMatch(d -> !d.pids().isEmpty());
        boolean explicitInstanceVerified = false;
        if (anyJvmInstanceDeclared || anyCaptureSessionDeclared || anyPidDeclared) {
            List<String> identityErrors = new ArrayList<>();

            if (anyJvmInstanceDeclared) {
                validateHeaderIdentity(dumps, "# jvm_instance_id", ParsedDump::jvmInstanceIds, identityErrors);
            }
            if (anyCaptureSessionDeclared) {
                validateHeaderIdentity(dumps, "# capture_session", ParsedDump::captureSessionIds, identityErrors);
            }
            if (anyPidDeclared) {
                validateHeaderIdentity(dumps, "# pid", ParsedDump::pids, identityErrors);
            }

            boolean sessionPassed = identityErrors.isEmpty();
            String sessionDetail;
            if (!sessionPassed) {
                sessionDetail = String.join("; ", identityErrors);
            } else if (anyPidDeclared) {
                sessionDetail = "PID and other declared identity headers match across all dumps";
            } else if (anyJvmInstanceDeclared && anyCaptureSessionDeclared) {
                sessionDetail = "Explicit # jvm_instance_id and # capture_session headers match across all dumps without conflicts";
            } else if (anyJvmInstanceDeclared) {
                sessionDetail = "Explicit # jvm_instance_id header matches across all dumps without conflicts";
            } else {
                sessionDetail = "Matching # capture_session batch header across all dumps, but no # jvm_instance_id declared (batch ID alone does not prove same JVM instance; provenance remains INFERRED_RESIDENT_CONTINUITY)";
            }

            explicitInstanceVerified = sessionPassed && anyJvmInstanceDeclared;
            checks.add(new ComparabilityCheck("CAPTURE_SESSION_IDENTITY", sessionPassed, sessionDetail));
            if (!sessionPassed) {
                failureReasons.add(sessionDetail);
            }
        }

        // 6. RESIDENT_THREAD_CONTINUITY (strictly requires >= 3 resident system threads including
        //    all core HotSpot daemons with non-empty, unique tid and unique nid, and 100% match)
        boolean continuityPassed = true;
        String continuityDetail = explicitInstanceVerified
                ? "All core and resident system thread (tid, nid) pairs match across all dumps (corroborated by explicit # jvm_instance_id identity)"
                : "Heuristic same-JVM continuity inferred from matching core/resident system thread (tid, nid) pairs across all dumps (no explicit # jvm_instance_id header; same-JVM provenance is inferred, not independently proven)";
        ResidentIdentity baseResident = extractResidentTidNidPairs(dumps.get(0));
        if (!baseResident.valid()) {
            continuityPassed = false;
            continuityDetail = baseResident.errorReason(dumps.get(0).sourceFileId());
        } else {
            for (int i = 1; i < dumps.size(); i++) {
                ResidentIdentity curResident = extractResidentTidNidPairs(dumps.get(i));
                if (!curResident.valid()) {
                    continuityPassed = false;
                    continuityDetail = curResident.errorReason(dumps.get(i).sourceFileId());
                    break;
                }
                int shared = 0;
                int matched = 0;
                for (Map.Entry<String, String> e : baseResident.pairs().entrySet()) {
                    if (curResident.pairs().containsKey(e.getKey())) {
                        shared++;
                        if (e.getValue().equals(curResident.pairs().get(e.getKey()))) {
                            matched++;
                        }
                    }
                }
                if (shared < MIN_RESIDENT_THREADS || matched != shared) {
                    continuityPassed = false;
                    continuityDetail = "Resident system thread (tid, nid) mismatch between "
                            + dumps.get(0).sourceFileId() + " and " + dumps.get(i).sourceFileId()
                            + " (matched " + matched + "/" + shared + "; likely different JVM process, container namespace, or restart)";
                    break;
                }
            }
        }
        checks.add(new ComparabilityCheck("RESIDENT_THREAD_CONTINUITY", continuityPassed, continuityDetail));
        if (!continuityPassed) {
            failureReasons.add(continuityDetail);
        }

        if (failureReasons.isEmpty()) {
            String provenance = explicitInstanceVerified ? PROVENANCE_EXPLICIT : PROVENANCE_INFERRED;
            return new Comparability("COMPARABLE", provenance, checks, null);
        }
        return new Comparability("INCOMPARABLE", PROVENANCE_UNVERIFIED, checks, String.join("; ", failureReasons));
    }

    private static void validateHeaderIdentity(List<ParsedDump> dumps, String headerName,
            Function<ParsedDump, List<String>> declarations, List<String> errors) {
        List<String> resolvedPerDump = new ArrayList<>(dumps.size());
        boolean intraDumpConflict = false;
        for (ParsedDump d : dumps) {
            List<String> values = declarations.apply(d);
            Set<String> distinct = new LinkedHashSet<>();
            for (String v : values) {
                if (v != null && !v.isBlank()) {
                    distinct.add(v);
                }
            }
            if (distinct.size() > 1) {
                errors.add("Intra-dump conflicting " + headerName + " declarations in " + d.sourceFileId());
                intraDumpConflict = true;
                resolvedPerDump.add(null);
            } else if (distinct.isEmpty()) {
                resolvedPerDump.add(null);
            } else {
                resolvedPerDump.add(distinct.iterator().next());
            }
        }
        if (intraDumpConflict) {
            return;
        }
        String base = resolvedPerDump.get(0);
        if (base == null) {
            errors.add("Missing " + headerName + " header in " + dumps.get(0).sourceFileId());
            return;
        }
        for (int i = 1; i < dumps.size(); i++) {
            String cur = resolvedPerDump.get(i);
            if (cur == null) {
                errors.add("Missing " + headerName + " header in " + dumps.get(i).sourceFileId());
                return;
            }
            if (!base.equals(cur)) {
                errors.add(headerName + " mismatch between " + dumps.get(0).sourceFileId()
                        + " and " + dumps.get(i).sourceFileId());
                return;
            }
        }
    }

    private record ResidentIdentity(
            Map<String, String> pairs,
            boolean hasMissingIdOnResident,
            boolean hasDuplicateResidentName,
            boolean hasDuplicateResidentTidOrNid,
            boolean hasAllCoreDaemons
    ) {
        boolean valid() {
            return !hasMissingIdOnResident
                    && !hasDuplicateResidentName
                    && !hasDuplicateResidentTidOrNid
                    && hasAllCoreDaemons
                    && pairs.size() >= MIN_RESIDENT_THREADS;
        }

        String errorReason(String sourceFileId) {
            if (hasMissingIdOnResident) {
                return "Resident system thread missing tid or nid in " + sourceFileId;
            }
            if (hasDuplicateResidentName) {
                return "Duplicate resident system thread name in " + sourceFileId;
            }
            if (hasDuplicateResidentTidOrNid) {
                return "Duplicate or ambiguous tid/nid shared across resident system threads in " + sourceFileId;
            }
            if (!hasAllCoreDaemons) {
                return "Missing required core HotSpot resident daemon thread(s) (Reference Handler / Finalizer / Signal Dispatcher) in " + sourceFileId;
            }
            return "Insufficient resident system thread (tid, nid) identity in " + sourceFileId
                    + " (found " + pairs.size() + ", need >= " + MIN_RESIDENT_THREADS + ")";
        }
    }

    // HotSpot prints hexadecimal IDs with varying padding, and nids can also be decimal.
    private static String canonicalId(String id) {
        boolean hex = id.startsWith("0x");
        int start = hex ? 2 : 0;
        while (start + 1 < id.length() && id.charAt(start) == '0') start++;
        String digits = id.substring(start);
        if (hex) return digits.toLowerCase(Locale.ROOT);
        try {
            return Long.toHexString(Long.parseUnsignedLong(digits));
        } catch (NumberFormatException invalid) {
            return "decimal:" + digits;
        }
    }

    private static ResidentIdentity extractResidentTidNidPairs(ParsedDump dump) {
        Map<String, String> map = new HashMap<>();
        Set<String> seenTids = new HashSet<>();
        Set<String> seenNids = new HashSet<>();
        boolean missingId = false;
        boolean duplicateName = false;
        boolean duplicateTidOrNid = false;
        for (ParsedThread t : dump.threads()) {
            if (RESIDENT_SYSTEM_THREADS.contains(t.name())) {
                if (t.tid() == null || t.tid().isBlank() || t.nid() == null || t.nid().isBlank()) {
                    missingId = true;
                    continue;
                }
                String tid = canonicalId(t.tid());
                String nid = canonicalId(t.nid());
                if (!seenTids.add(tid) || !seenNids.add(nid)) {
                    duplicateTidOrNid = true;
                }
                if (map.put(t.name(), tid + "|" + nid) != null) {
                    duplicateName = true;
                }
            }
        }
        boolean hasCore = map.keySet().containsAll(CORE_RESIDENT_THREADS);
        return new ResidentIdentity(map, missingId, duplicateName, duplicateTidOrNid, hasCore);
    }
}
