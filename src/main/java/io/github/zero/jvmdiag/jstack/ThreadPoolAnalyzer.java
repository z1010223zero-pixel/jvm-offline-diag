package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.JstackReport.Signal;
import io.github.zero.jvmdiag.model.JstackReport.ThreadPoolSummary;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;
import io.github.zero.jvmdiag.redact.Redactor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Thread pool grouping, idle-worker classification, and cross-dump unchanged-stack detection.
 * - Enforces DOT-002: requires unique, non-empty (name, tid, nid) identity across dumps (never falls
 *   back to display-name-only matching and refuses ambiguous duplicate (name, tid, nid) matches),
 *   emits no cross-dump signals unless comparability.status == COMPARABLE, and explicitly propagates
 *   comparability.identity_provenance into every cross-dump signal.
 * - Enforces Issue #5: requires idle markers across ALL matched samples before classifying
 *   a cross-sample group as likely_idle_worker=true, preserves valid identical-stack signals
 *   when thread states vary across samples, and reports observed_states / state_sequences.
 * - Enforces DOT-011 / Issue #6: for 3+ samples, registers and pins deciding intermediate-sample
 *   evidence whenever a middle sample changes thread state or idle classification relative to
 *   first/previous samples so readers can audit the decisive transition by evidence_id.
 * - Enforces DOT-005 (redacts all exported pool names, frames, and summaries).
 */
public final class ThreadPoolAnalyzer {

    private static final Pattern TRAILING_DIGITS = Pattern.compile("(?<=[-_#])\\d+$");
    private static final Pattern POOL_NUM = Pattern.compile("pool-\\d+-thread-\\d+");
    private static final int MAX_BASE_ENDPOINTS_PER_GROUP = 4;
    private static final int MAX_INTERMEDIATE_EVIDENCE_PER_GROUP = 6;

    private static final List<String> IDLE_FRAME_MARKERS = List.of(
            "java.util.concurrent.ThreadPoolExecutor.getTask",
            "java.util.concurrent.LinkedBlockingQueue.take",
            "java.util.concurrent.LinkedBlockingQueue.poll",
            "java.util.concurrent.ArrayBlockingQueue.take",
            "java.util.concurrent.SynchronousQueue.transfer",
            "java.util.concurrent.ScheduledThreadPoolExecutor$DelayedWorkQueue.take",
            "java.util.concurrent.ForkJoinPool.awaitWork",
            "java.util.concurrent.ForkJoinPool.scan",
            "sun.nio.ch.EPoll.wait",
            "sun.nio.ch.KQueue.poll"
    );

    private static final Set<String> JVM_INTERNAL_EXACT = Set.of(
            "Reference Handler",
            "Finalizer",
            "Signal Dispatcher",
            "Notification Thread",
            "Common-Cleaner",
            "Service Thread",
            "Monitor Deflation Thread",
            "Attach Listener",
            "Sweeper thread",
            "VM Thread",
            "VM Periodic Task Thread",
            "DestroyJavaVM"
    );

    public record PoolAnalysisResult(
            Map<String, Integer> totalThreadsPerDump,
            Map<String, Integer> threadStatesLatest,
            List<ThreadPoolSummary> threadPools,
            List<Signal> signals,
            List<Refusal> refusals
    ) {}

    public PoolAnalysisResult analyze(
            List<ParsedDump> dumps,
            String comparabilityStatus,
            String identityProvenance,
            boolean hasConfirmedDeadlock,
            boolean hasLockContention,
            boolean redact,
            Map<String, EvidenceItem> evidenceRegistry
    ) {
        Map<String, Integer> totalPerDump = new LinkedHashMap<>();
        for (ParsedDump d : dumps) {
            totalPerDump.put(d.sourceFileId(), d.threads().size());
        }

        Map<String, Integer> statesLatest = new LinkedHashMap<>();
        List<ThreadPoolSummary> poolSummaries = new ArrayList<>();

        if (!dumps.isEmpty()) {
            ParsedDump latest = dumps.get(dumps.size() - 1);
            Map<String, int[]> poolCounts = new LinkedHashMap<>();
            for (ParsedThread t : latest.threads()) {
                String st = t.state() != null ? t.state() : "UNKNOWN";
                statesLatest.merge(st, 1, Integer::sum);

                if (isJvmInternalThread(t.name())) {
                    continue;
                }
                String pattern = Redactor.redact(normalizePoolName(t.name()), redact);
                int[] c = poolCounts.computeIfAbsent(pattern, k -> new int[6]);
                c[0]++;
                switch (st) {
                    case "RUNNABLE" -> c[1]++;
                    case "BLOCKED" -> c[2]++;
                    case "WAITING" -> c[3]++;
                    case "TIMED_WAITING" -> c[4]++;
                    default -> {}
                }
                if (isLikelyIdleWorker(t)) {
                    c[5]++;
                }
            }

            List<Map.Entry<String, int[]>> sortedPools = new ArrayList<>(poolCounts.entrySet());
            sortedPools.sort(Comparator.<Map.Entry<String, int[]>>comparingInt(e -> e.getValue()[0])
                    .reversed()
                    .thenComparing(Map.Entry::getKey));
            for (Map.Entry<String, int[]> e : sortedPools) {
                int[] c = e.getValue();
                poolSummaries.add(new ThreadPoolSummary(
                        e.getKey(), c[0], c[1], c[2], c[3], c[4], c[5]
                ));
            }
        }

        List<Signal> signals = new ArrayList<>();
        List<Refusal> refusals = new ArrayList<>();

        if ("COMPARABLE".equals(comparabilityStatus) && dumps.size() >= 2) {
            ParsedDump first = dumps.get(0);
            ParsedDump last = dumps.get(dumps.size() - 1);
            Map<String, List<List<ParsedThread>>> unchangedSeriesBySignature = new LinkedHashMap<>();
            Map<String, List<String>> evidenceIdsBySignature = new LinkedHashMap<>();
            Map<String, Integer> baseEndpointCountBySignature = new LinkedHashMap<>();
            Map<String, Set<String>> intermediateEvsBySignature = new LinkedHashMap<>();
            Map<String, Set<String>> intermediateSamplesBySignature = new LinkedHashMap<>();
            Map<String, Boolean> intermediateEvTruncatedBySignature = new LinkedHashMap<>();
            Map<String, Boolean> idleBySignature = new LinkedHashMap<>();

            for (ParsedThread t0 : first.threads()) {
                if (isJvmInternalThread(t0.name()) || t0.stackFrames().isEmpty() || "main".equals(t0.name())) {
                    continue;
                }
                // DOT-002: Never correlate threads across dumps without unique, non-empty (name, tid, nid).
                if (t0.tid() == null || t0.tid().isBlank() || t0.nid() == null || t0.nid().isBlank()) {
                    continue;
                }
                if (findUniqueSameThread(first, t0.name(), t0.tid(), t0.nid()) == null) {
                    continue;
                }
                String topSig0 = topFramesSignature(t0.stackFrames(), 5);
                List<ParsedThread> matchedAcrossDumps = new ArrayList<>();
                matchedAcrossDumps.add(t0);
                boolean allMatch = true;

                for (int d = 1; d < dumps.size(); d++) {
                    ParsedThread found = findUniqueSameThread(dumps.get(d), t0.name(), t0.tid(), t0.nid());
                    if (found == null || !topSig0.equals(topFramesSignature(found.stackFrames(), 5))) {
                        allMatch = false;
                        break;
                    }
                    matchedAcrossDumps.add(found);
                }

                if (allMatch) {
                    boolean idleAllSamples = true;
                    for (ParsedThread pt : matchedAcrossDumps) {
                        if (!isLikelyIdleWorker(pt)) {
                            idleAllSamples = false;
                            break;
                        }
                    }
                    String safePattern = Redactor.redact(normalizePoolName(t0.name()), redact);
                    String groupKey = (idleAllSamples ? "IDLE|" : "NON_IDLE|") + safePattern + "|" + topSig0;
                    unchangedSeriesBySignature.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(matchedAcrossDumps);
                    idleBySignature.put(groupKey, idleAllSamples);

                    List<String> evs = evidenceIdsBySignature.computeIfAbsent(groupKey, k -> new ArrayList<>());
                    int baseCount = baseEndpointCountBySignature.getOrDefault(groupKey, 0);
                    Set<String> interEvs = intermediateEvsBySignature.computeIfAbsent(groupKey, k -> new LinkedHashSet<>());
                    Set<String> interSamples = intermediateSamplesBySignature.computeIfAbsent(groupKey, k -> new LinkedHashSet<>());

                    // DOT-011 / Issue #6: identify deciding intermediate samples (0 < d < N - 1) where
                    // thread state or idle classification differs from the first or preceding sample.
                    List<Integer> decidingMiddleIndices = new ArrayList<>();
                    if (dumps.size() >= 3) {
                        ParsedThread firstPt = matchedAcrossDumps.get(0);
                        String firstState = firstPt.state() != null ? firstPt.state() : "UNKNOWN";
                        boolean firstIdle = isLikelyIdleWorker(firstPt);
                        for (int d = 1; d < dumps.size() - 1; d++) {
                            ParsedThread midPt = matchedAcrossDumps.get(d);
                            ParsedThread prevPt = matchedAcrossDumps.get(d - 1);
                            String midState = midPt.state() != null ? midPt.state() : "UNKNOWN";
                            String prevState = prevPt.state() != null ? prevPt.state() : "UNKNOWN";
                            boolean midIdle = isLikelyIdleWorker(midPt);
                            boolean prevIdle = isLikelyIdleWorker(prevPt);
                            if (!Objects.equals(midState, firstState)
                                    || !Objects.equals(midState, prevState)
                                    || midIdle != firstIdle
                                    || midIdle != prevIdle) {
                                decidingMiddleIndices.add(d);
                            }
                        }
                    }

                    boolean includeEndpoints = baseCount < MAX_BASE_ENDPOINTS_PER_GROUP || !decidingMiddleIndices.isEmpty();
                    if (includeEndpoints) {
                        if (baseCount < MAX_BASE_ENDPOINTS_PER_GROUP) {
                            String firstEv = LockAnalyzer.registerThreadEvidence(first, matchedAcrossDumps.get(0), redact, evidenceRegistry);
                            if (!evs.contains(firstEv)) {
                                evs.add(firstEv);
                                baseCount++;
                            }
                        }
                        for (int midIdx : decidingMiddleIndices) {
                            if (interEvs.size() < MAX_INTERMEDIATE_EVIDENCE_PER_GROUP) {
                                ParsedDump midDump = dumps.get(midIdx);
                                String midEv = LockAnalyzer.registerThreadEvidence(midDump, matchedAcrossDumps.get(midIdx), redact, evidenceRegistry);
                                if (!evs.contains(midEv)) {
                                    evs.add(midEv);
                                }
                                interEvs.add(midEv);
                                interSamples.add(midDump.sourceFileId());
                            } else {
                                intermediateEvTruncatedBySignature.put(groupKey, true);
                            }
                        }
                        if (baseCount < MAX_BASE_ENDPOINTS_PER_GROUP) {
                            String lastEv = LockAnalyzer.registerThreadEvidence(last, matchedAcrossDumps.get(matchedAcrossDumps.size() - 1), redact, evidenceRegistry);
                            if (!evs.contains(lastEv)) {
                                evs.add(lastEv);
                                baseCount++;
                            }
                        }
                        baseEndpointCountBySignature.put(groupKey, baseCount);
                    }
                }
            }

            List<String> nonIdleEvidenceIds = new ArrayList<>();
            int nonIdleGroupCount = 0;
            boolean explicitIdentity = ComparabilityChecker.PROVENANCE_EXPLICIT.equals(identityProvenance);
            String provenanceNote = explicitIdentity
                    ? ""
                    : " (inferred resident-thread continuity; no explicit capture session ID)";

            for (Map.Entry<String, List<List<ParsedThread>>> entry : unchangedSeriesBySignature.entrySet()) {
                String groupKey = entry.getKey();
                List<List<ParsedThread>> threadSeries = entry.getValue();
                boolean idle = idleBySignature.get(groupKey);
                List<String> evIds = evidenceIdsBySignature.get(groupKey);
                Set<String> interEvs = intermediateEvsBySignature.getOrDefault(groupKey, Set.of());
                Set<String> interSamples = intermediateSamplesBySignature.getOrDefault(groupKey, Set.of());
                boolean interTruncated = intermediateEvTruncatedBySignature.getOrDefault(groupKey, false);

                ParsedThread sample = threadSeries.get(0).get(0);
                String safePoolPattern = Redactor.redact(normalizePoolName(sample.name()), redact);
                List<String> safeFrames = Redactor.redactList(
                        sample.stackFrames().subList(0, Math.min(5, sample.stackFrames().size())),
                        redact
                );

                Set<String> observedStates = new LinkedHashSet<>();
                Set<String> stateSequences = new LinkedHashSet<>();
                for (List<ParsedThread> series : threadSeries) {
                    List<String> seq = new ArrayList<>(series.size());
                    for (ParsedThread pt : series) {
                        String st = pt.state() != null ? pt.state() : "UNKNOWN";
                        observedStates.add(st);
                        seq.add(st);
                    }
                    stateSequences.add(String.join("->", seq));
                }
                boolean stateConsistent = observedStates.size() == 1;
                String groupState = stateConsistent ? observedStates.iterator().next() : "MIXED";

                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pool_pattern", safePoolPattern);
                details.put("thread_count", threadSeries.size());
                details.put("sample_count", dumps.size());
                details.put("thread_state", groupState);
                details.put("observed_states", new ArrayList<>(observedStates));
                details.put("state_sequences", new ArrayList<>(stateSequences));
                details.put("state_consistent_across_samples", stateConsistent);
                details.put("identity_provenance", identityProvenance);
                details.put("same_jvm_provenance_certain", explicitIdentity);
                details.put("evidence_scope", "top_5_frames_and_states_across_all_" + dumps.size() + "_samples");
                if (!interEvs.isEmpty()) {
                    details.put("intermediate_change_samples", new ArrayList<>(interSamples));
                    details.put("intermediate_change_evidence_ids", new ArrayList<>(interEvs));
                }
                if (interTruncated) {
                    details.put("intermediate_evidence_truncated", true);
                }
                details.put("top_frames", safeFrames);

                String summaryText = idle
                        ? "Observed " + threadSeries.size() + " likely idle pool worker(s) ("
                        + safePoolPattern + ") at normal queue-wait frames across all "
                        + dumps.size() + " samples" + provenanceNote + "; not a hang."
                        : "Observed " + threadSeries.size() + " non-idle thread(s) ("
                        + safePoolPattern + ") with unchanged top-5 stack frames across "
                        + dumps.size() + " samples (states=" + groupState
                        + ")" + provenanceNote + "; stack equality alone does not prove a hang.";

                signals.add(new Signal(
                        "UNCHANGED_STACK_ACROSS_SAMPLES",
                        summaryText,
                        idle,
                        details,
                        evIds
                ));

                if (!idle) {
                    nonIdleGroupCount++;
                    for (String eid : evIds) {
                        if (!nonIdleEvidenceIds.contains(eid)) {
                            nonIdleEvidenceIds.add(eid);
                        }
                    }
                }
            }

            if (nonIdleGroupCount > 0 && !hasConfirmedDeadlock && !hasLockContention) {
                refusals.add(new Refusal(
                        "INSUFFICIENT_EVIDENCE",
                        "Non-idle threads showed unchanged stacks across " + dumps.size()
                                + " samples, but no verified deadlock, lock contention chain, queue depth, or task-progress telemetry is present to confirm a hang.",
                        List.of("task_progress_counter_or_logs", "thread_pool_queue_depth", "external_io_timeout_or_lock_chain"),
                        nonIdleEvidenceIds
                ));
            }
        }

        return new PoolAnalysisResult(totalPerDump, statesLatest, poolSummaries, signals, refusals);
    }

    public static boolean isLikelyIdleWorker(ParsedThread thread) {
        if (thread.stackFrames().isEmpty() || "BLOCKED".equals(thread.state())) {
            return false;
        }
        int checkDepth = Math.min(8, thread.stackFrames().size());
        for (int i = 0; i < checkDepth; i++) {
            String frame = thread.stackFrames().get(i);
            for (String marker : IDLE_FRAME_MARKERS) {
                if (frame.contains(marker)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String normalizePoolName(String threadName) {
        if (POOL_NUM.matcher(threadName).find()) {
            return POOL_NUM.matcher(threadName).replaceAll("pool-*-thread-*");
        }
        return TRAILING_DIGITS.matcher(threadName).replaceAll("*");
    }

    public static boolean isJvmInternalThread(String name) {
        if (JVM_INTERNAL_EXACT.contains(name)) {
            return true;
        }
        return name.startsWith("GC Thread#")
                || name.startsWith("G1 ")
                || name.startsWith("C1 CompilerThread")
                || name.startsWith("C2 CompilerThread")
                || name.startsWith("JFR ");
    }

    /**
     * Returns the unique thread matching (name, tid, nid) in {@code dump}, or {@code null}
     * if zero OR multiple threads share that identity (refusing ambiguous correlation).
     */
    private static ParsedThread findUniqueSameThread(ParsedDump dump, String name, String tid, String nid) {
        if (tid == null || tid.isBlank() || nid == null || nid.isBlank()) {
            return null;
        }
        ParsedThread matched = null;
        for (ParsedThread t : dump.threads()) {
            if (!t.name().equals(name)) {
                continue;
            }
            if (!tid.equals(t.tid()) || !nid.equals(t.nid())) {
                continue;
            }
            if (matched != null) {
                return null; // Ambiguous duplicate (name, tid, nid) within the same dump
            }
            matched = t;
        }
        return matched;
    }

    private static String topFramesSignature(List<String> frames, int depth) {
        int n = Math.min(depth, frames.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append('|');
            sb.append(frames.get(i));
        }
        return sb.toString();
    }
}
