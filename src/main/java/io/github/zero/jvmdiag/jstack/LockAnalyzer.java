package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.JstackReport.ConfirmedFact;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.LockContentionItem;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.DeadlockSection;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;
import io.github.zero.jvmdiag.redact.Redactor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic lock analyzer for single-dump verified deadlocks and lock contention hotspots.
 * - Runs independently on each dump (DOT-002).
 * - Uses guaranteed-unique per-dump thread block keys internally so map entries never overwrite
 *   one another, and conservatively refuses wait-for cycle inference / footer instance binding
 *   for threads with conflicting duplicate tid or nid within a single malformed/concatenated dump
 *   (DOT-004, DOT-012 / Issue #7).
 * - Binds JVM deadlock footer participants only when uniquely proven by display name + footer lock IDs (Issue #3).
 * - Supports wait-for cycle verification for:
 *   (a) traditional monitors (- locked / - waiting to lock), and
 *   (b) ownable synchronizers (Locked ownable synchronizers: - <0x...> + - parking to wait for <0x...>)
 *       ONLY when exclusive ownership is proven in the same dump, thread state is WAITING (not TIMED_WAITING),
 *       and stack frames prove exclusive lock acquisition (excluding diagnostic-only LockSupport.park(blocker),
 *       timed tryLock/parkNanos/parkUntil, and ConditionObject waits) (Issue #2).
 * - Traditional monitor contention Top-N (summary.lock_contention_top) tracks object monitors only;
 *   JUC ownable synchronizers are covered by confirmed_facts (JVM_REPORTED_DEADLOCK / VERIFIED_LOCK_CYCLE).
 * - Redacts all exported thread names, summaries, and excerpts when redact=true (DOT-005).
 */
public final class LockAnalyzer {
    private static final Set<String> EXCLUSIVE_ACQUIRE_METHODS = Set.of(
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.acquireInterruptibly",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.acquireQueued",
            "java.util.concurrent.locks.ReentrantLock$Sync.lock",
            "java.util.concurrent.locks.ReentrantLock$NonfairSync.lock",
            "java.util.concurrent.locks.ReentrantLock$FairSync.lock",
            "java.util.concurrent.locks.ReentrantLock.lock",
            "java.util.concurrent.locks.ReentrantLock.lockInterruptibly",
            "java.util.concurrent.locks.ReentrantReadWriteLock$WriteLock.lock",
            "java.util.concurrent.locks.ReentrantReadWriteLock$WriteLock.lockInterruptibly"
    );

    private static final Set<String> EXCLUDED_ACQUIRE_OR_WAIT_METHODS = Set.of(
            "java.util.concurrent.locks.LockSupport.parkNanos",
            "java.util.concurrent.locks.LockSupport.parkUntil",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.tryAcquireNanos",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.doAcquireNanos",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.await",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.awaitNanos",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.awaitUninterruptibly",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.awaitUntil",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer.tryAcquireNanos",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer.doAcquireNanos",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer$ConditionObject.await",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer$ConditionObject.awaitNanos",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer$ConditionObject.awaitUninterruptibly",
            "java.util.concurrent.locks.AbstractQueuedLongSynchronizer$ConditionObject.awaitUntil",
            "java.util.concurrent.locks.ReentrantLock.tryLock",
            "java.util.concurrent.locks.ReentrantReadWriteLock$WriteLock.tryLock"
    );

    public record LockAnalysisResult(
            List<ConfirmedFact> confirmedFacts,
            List<LockContentionItem> lockContentionTop,
            Map<String, EvidenceItem> evidence,
            List<Refusal> refusals
    ) {}

    public LockAnalysisResult analyze(List<ParsedDump> dumps, boolean redact) {
        List<ConfirmedFact> facts = new ArrayList<>();
        Map<String, EvidenceItem> evidence = new LinkedHashMap<>();
        List<Refusal> refusals = new ArrayList<>();

        for (ParsedDump dump : dumps) {
            Set<String> reportedDeadlockKeys = new HashSet<>();
            Map<String, ParsedThread> byBlockKey = new LinkedHashMap<>();
            Map<String, List<ParsedThread>> byDisplayName = new HashMap<>();
            Map<String, Integer> tidCounts = new HashMap<>();
            Map<String, Integer> nidCounts = new HashMap<>();

            for (ParsedThread t : dump.threads()) {
                byBlockKey.put(blockKey(t), t);
                byDisplayName.computeIfAbsent(t.name(), k -> new ArrayList<>()).add(t);
                if (t.tid() != null && !t.tid().isBlank()) {
                    tidCounts.merge(t.tid(), 1, Integer::sum);
                }
                if (t.nid() != null && !t.nid().isBlank()) {
                    nidCounts.merge(t.nid(), 1, Integer::sum);
                }
            }

            // DOT-012 / Issue #7: detect conflicting duplicate tid or nid within a single dump
            Set<Integer> conflictingThreadIndices = new LinkedHashSet<>();
            Set<String> duplicateIds = new LinkedHashSet<>();
            for (ParsedThread t : dump.threads()) {
                boolean dupTid = t.tid() != null && !t.tid().isBlank() && tidCounts.getOrDefault(t.tid(), 0) > 1;
                boolean dupNid = t.nid() != null && !t.nid().isBlank() && nidCounts.getOrDefault(t.nid(), 0) > 1;
                if (dupTid || dupNid) {
                    conflictingThreadIndices.add(t.index());
                    if (dupTid) {
                        duplicateIds.add("tid=" + t.tid());
                    }
                    if (dupNid) {
                        duplicateIds.add("nid=" + t.nid());
                    }
                }
            }

            if (!conflictingThreadIndices.isEmpty()) {
                List<String> conflictEvIds = new ArrayList<>();
                for (ParsedThread t : dump.threads()) {
                    if (conflictingThreadIndices.contains(t.index()) && conflictEvIds.size() < 4) {
                        conflictEvIds.add(registerThreadEvidence(dump, t, redact, evidence));
                    }
                }
                refusals.add(new Refusal(
                        "INSUFFICIENT_EVIDENCE",
                        "Conflicting duplicate thread identity (" + String.join(", ", duplicateIds)
                                + ") detected within single dump " + dump.sourceFileId()
                                + " (likely malformed or concatenated dump); excluded conflicting thread instances "
                                + "from wait-for lock cycle inference and footer instance binding to prevent cross-attribution.",
                        List.of("clean_single_jvm_thread_dump_with_unique_thread_ids"),
                        conflictEvIds
                ));
            }

            // 1. JVM-reported deadlock sections (highest-certainty confirmed fact; supports multiple cycles per DOT-007)
            int dlIdx = 0;
            for (DeadlockSection dl : dump.jvmDeadlockSections()) {
                dlIdx++;
                String evId = "ev-" + dump.sourceFileId() + "-dl" + dlIdx;
                String excerpt = Redactor.redact(joinBounded(dl.rawLines(), 24), redact);
                evidence.put(evId, new EvidenceItem(
                        evId,
                        dump.sourceFileId(),
                        dump.dumpTimestampRaw(),
                        List.of(dl.startLine(), dl.endLine()),
                        null,
                        null,
                        excerpt
                ));

                List<String> evIds = new ArrayList<>();
                evIds.add(evId);
                List<String> redactedInvolvedNames = Redactor.redactList(dl.involvedThreads(), redact);
                List<Map<String, Object>> cycleNodes = new ArrayList<>();
                List<String> involvedBlockKeys = new ArrayList<>();
                List<String> ambiguousBindings = new ArrayList<>();

                for (String tName : dl.involvedThreads()) {
                    List<ParsedThread> matches = byDisplayName.getOrDefault(tName, List.of());
                    ParsedThread resolved = resolveFooterThread(tName, matches, dl);
                    if (resolved != null && !conflictingThreadIndices.contains(resolved.index())) {
                        String tEvId = registerThreadEvidence(dump, resolved, redact, evidence);
                        if (!evIds.contains(tEvId)) {
                            evIds.add(tEvId);
                        }
                        involvedBlockKeys.add(blockKey(resolved));
                        Map<String, Object> node = new LinkedHashMap<>();
                        node.put("thread_name", Redactor.redact(resolved.name(), redact));
                        node.put("tid", resolved.tid());
                        node.put("nid", resolved.nid());
                        node.put("locked_ids", resolved.lockedIds());
                        node.put("locked_ownable_synchronizer_ids", resolved.lockedOwnableSynchronizerIds());
                        node.put("waiting_to_lock_ids", resolved.waitingToLockIds());
                        node.put("parking_to_wait_ids", resolved.parkingToWaitIds());
                        cycleNodes.add(node);
                    } else if (matches.size() > 1 || (resolved != null && conflictingThreadIndices.contains(resolved.index()))) {
                        ambiguousBindings.add(Redactor.redact(tName, redact));
                    }
                }

                Map<String, Object> details = new LinkedHashMap<>();
                details.put("source_file_id", dump.sourceFileId());
                details.put("involved_threads", redactedInvolvedNames);
                details.put("cycle_nodes", cycleNodes);
                if (!ambiguousBindings.isEmpty()) {
                    details.put("ambiguous_thread_bindings", ambiguousBindings);
                    details.put("binding_note",
                            "One or more footer thread names matched multiple threads or conflicting thread IDs without unique disambiguation; "
                                    + "trusted JVM footer evidence is retained without guessing thread instances.");
                }

                facts.add(new ConfirmedFact(
                        "JVM_REPORTED_DEADLOCK",
                        "JVM reported Java-level deadlock in " + dump.sourceFileId()
                                + " involving threads: " + String.join(", ", redactedInvolvedNames),
                        details,
                        evIds
                ));
                if (ambiguousBindings.isEmpty() && !involvedBlockKeys.isEmpty()) {
                    reportedDeadlockKeys.add(sortedKey(involvedBlockKeys));
                }
            }

            // 2. Verified wait-for lock cycle detection keyed by guaranteed-unique blockKey (DOT-004, DOT-012 & Issue #2).
            //    Conflicting-identity threads (duplicate tid/nid) and ambiguously held locks are conservatively excluded.
            Map<String, ParsedThread> monitorHolders = new HashMap<>();
            Set<String> ambiguousMonitorLocks = new HashSet<>();
            Map<String, ParsedThread> ownableSyncHolders = new HashMap<>();
            Set<String> ambiguousOwnableLocks = new HashSet<>();

            for (ParsedThread t : dump.threads()) {
                boolean conflicting = conflictingThreadIndices.contains(t.index());
                for (String lockId : t.lockedIds()) {
                    if (conflicting) {
                        ambiguousMonitorLocks.add(lockId);
                        continue;
                    }
                    ParsedThread existing = monitorHolders.putIfAbsent(lockId, t);
                    if (existing != null && existing.index() != t.index()) {
                        ambiguousMonitorLocks.add(lockId);
                    }
                }
                for (String syncId : t.lockedOwnableSynchronizerIds()) {
                    if (conflicting) {
                        ambiguousOwnableLocks.add(syncId);
                        continue;
                    }
                    ParsedThread existing = ownableSyncHolders.putIfAbsent(syncId, t);
                    if (existing != null && existing.index() != t.index()) {
                        ambiguousOwnableLocks.add(syncId);
                    }
                }
            }
            for (String amb : ambiguousMonitorLocks) {
                monitorHolders.remove(amb);
            }
            for (String amb : ambiguousOwnableLocks) {
                ownableSyncHolders.remove(amb);
            }

            Map<String, ParsedThread> waitNext = new HashMap<>();
            Map<String, String> waitLockId = new HashMap<>();
            Map<String, String> waitEdgeType = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                if (conflictingThreadIndices.contains(t.index())) {
                    continue;
                }
                String tKey = blockKey(t);
                // Multiple distinct targets in one block cannot prove a single wait-for edge.
                boolean monitor = !t.waitingToLockIds().isEmpty();
                if (monitor ? !t.parkingToWaitIds().isEmpty() : !isUntimedExclusiveLockAcquireWait(t)) {
                    continue;
                }
                String target = uniqueTarget(monitor ? t.waitingToLockIds() : t.parkingToWaitIds());
                if (target == null) continue;
                ParsedThread holder = (monitor ? monitorHolders : ownableSyncHolders).get(target);
                if (holder != null && !blockKey(holder).equals(tKey)) {
                    waitNext.put(tKey, holder);
                    waitLockId.put(tKey, target);
                    waitEdgeType.put(tKey, monitor ? "monitor" : "ownable_synchronizer");
                }
            }

            Set<String> visitedGlobal = new HashSet<>();
            for (ParsedThread start : dump.threads()) {
                String startKey = blockKey(start);
                if (!waitNext.containsKey(startKey) || visitedGlobal.contains(startKey)) {
                    continue;
                }
                List<String> path = new ArrayList<>();
                Map<String, Integer> pathIndex = new HashMap<>();
                ParsedThread curr = start;
                while (curr != null) {
                    String currKey = blockKey(curr);
                    if (!waitNext.containsKey(currKey)) {
                        break;
                    }
                    if (pathIndex.containsKey(currKey)) {
                        int cycleStart = pathIndex.get(currKey);
                        List<String> cycleKeys = new ArrayList<>(path.subList(cycleStart, path.size()));
                        String dedupKey = sortedKey(cycleKeys);
                        if (!reportedDeadlockKeys.contains(dedupKey)) {
                            reportedDeadlockKeys.add(dedupKey);
                            List<String> evIds = new ArrayList<>();
                            List<String> cycleDisplayNames = new ArrayList<>();
                            List<Map<String, Object>> cycleInstances = new ArrayList<>();
                            List<String> locks = new ArrayList<>();
                            Set<String> edgeTypes = new LinkedHashSet<>();
                            for (String cKey : cycleKeys) {
                                ParsedThread pt = byBlockKey.get(cKey);
                                if (pt != null) {
                                    evIds.add(registerThreadEvidence(dump, pt, redact, evidence));
                                    String safeName = Redactor.redact(pt.name(), redact);
                                    cycleDisplayNames.add(safeName);
                                    Map<String, Object> inst = new LinkedHashMap<>();
                                    inst.put("thread_name", safeName);
                                    inst.put("tid", pt.tid());
                                    inst.put("nid", pt.nid());
                                    cycleInstances.add(inst);
                                }
                                if (waitLockId.containsKey(cKey)) {
                                    locks.add(waitLockId.get(cKey));
                                }
                                if (waitEdgeType.containsKey(cKey)) {
                                    edgeTypes.add(waitEdgeType.get(cKey));
                                }
                            }
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("source_file_id", dump.sourceFileId());
                            details.put("cycle_threads", cycleDisplayNames);
                            details.put("cycle_thread_instances", cycleInstances);
                            details.put("cycle_lock_ids", locks);
                            details.put("lock_edge_types", new ArrayList<>(edgeTypes));
                            facts.add(new ConfirmedFact(
                                    "VERIFIED_LOCK_CYCLE",
                                    "Verified closed wait-for lock cycle in " + dump.sourceFileId()
                                            + ": " + String.join(" -> ", cycleDisplayNames),
                                    details,
                                    evIds
                            ));
                        }
                        break;
                    }
                    if (visitedGlobal.contains(currKey)) {
                        break;
                    }
                    pathIndex.put(currKey, path.size());
                    path.add(currKey);
                    curr = waitNext.get(currKey);
                }
                visitedGlobal.addAll(path);
            }
        }

        // 3. Lock contention top-N on latest dump (traditional object monitors only; JUC ownable synchronizer
        //    deadlocks are reported in confirmed_facts rather than summary.lock_contention_top).
        List<LockContentionItem> contention = new ArrayList<>();
        if (!dumps.isEmpty()) {
            ParsedDump latest = dumps.get(dumps.size() - 1);
            Map<String, Integer> latestTidCounts = new HashMap<>();
            Map<String, Integer> latestNidCounts = new HashMap<>();
            for (ParsedThread t : latest.threads()) {
                if (t.tid() != null && !t.tid().isBlank()) latestTidCounts.merge(t.tid(), 1, Integer::sum);
                if (t.nid() != null && !t.nid().isBlank()) latestNidCounts.merge(t.nid(), 1, Integer::sum);
            }
            Map<String, ParsedThread> holders = new HashMap<>();
            Set<String> ambiguousHolders = new HashSet<>();
            Map<String, List<ParsedThread>> waitersByLock = new LinkedHashMap<>();
            for (ParsedThread t : latest.threads()) {
                boolean conflicting = (t.tid() != null && !t.tid().isBlank() && latestTidCounts.getOrDefault(t.tid(), 0) > 1)
                        || (t.nid() != null && !t.nid().isBlank() && latestNidCounts.getOrDefault(t.nid(), 0) > 1);
                for (String lockId : t.lockedIds()) {
                    if (conflicting) {
                        ambiguousHolders.add(lockId);
                        continue;
                    }
                    ParsedThread prev = holders.putIfAbsent(lockId, t);
                    if (prev != null && prev.index() != t.index()) {
                        ambiguousHolders.add(lockId);
                    }
                }
                String target = uniqueTarget(t.waitingToLockIds());
                if (!conflicting && target != null && t.parkingToWaitIds().isEmpty()) {
                    waitersByLock.computeIfAbsent(target, k -> new ArrayList<>()).add(t);
                }
            }
            for (String amb : ambiguousHolders) {
                holders.remove(amb);
            }
            List<Map.Entry<String, List<ParsedThread>>> sorted = new ArrayList<>(waitersByLock.entrySet());
            sorted.sort(Comparator.<Map.Entry<String, List<ParsedThread>>>comparingInt(e -> e.getValue().size())
                    .reversed()
                    .thenComparing(Map.Entry::getKey));
            int limit = Math.min(10, sorted.size());
            for (int i = 0; i < limit; i++) {
                String lockId = sorted.get(i).getKey();
                List<ParsedThread> waiters = sorted.get(i).getValue();
                ParsedThread holder = holders.get(lockId);
                Set<String> evIds = new LinkedHashSet<>();
                if (holder != null) {
                    evIds.add(registerThreadEvidence(latest, holder, redact, evidence));
                }
                for (int w = 0; w < Math.min(3, waiters.size()); w++) {
                    evIds.add(registerThreadEvidence(latest, waiters.get(w), redact, evidence));
                }
                contention.add(new LockContentionItem(
                        lockId,
                        holder != null ? Redactor.redact(holder.name(), redact) : null,
                        waiters.size(),
                        new ArrayList<>(evIds)
                ));
            }
        }

        return new LockAnalysisResult(facts, contention, evidence, refusals);
    }

    private static String uniqueTarget(List<String> ids) {
        if (ids.isEmpty()) return null;
        String first = ids.get(0);
        for (int i = 1; i < ids.size(); i++) {
            if (!first.equals(ids.get(i))) return null;
        }
        return first;
    }

    /**
     * Returns true ONLY when a parked thread is in untimed WAITING state inside a proven
     * exclusive lock-acquisition frame (e.g., ReentrantLock / ReentrantReadWriteLock.WriteLock /
     * AbstractQueuedSynchronizer.acquire), explicitly excluding TIMED_WAITING (tryLock timeout),
     * parkNanos/parkUntil, ConditionObject.await, and diagnostic-only LockSupport.park(blocker).
     */
    private static boolean isUntimedExclusiveLockAcquireWait(ParsedThread thread) {
        if (!"WAITING".equals(thread.state()) || thread.parkingToWaitIds().isEmpty()) {
            return false;
        }
        boolean hasExclusiveAcquireFrame = false;
        int depth = Math.min(10, thread.stackFrames().size());
        for (int i = 0; i < depth; i++) {
            String method = extractQualifiedMethod(thread.stackFrames().get(i));
            if (EXCLUDED_ACQUIRE_OR_WAIT_METHODS.contains(method)) {
                return false;
            }
            if (EXCLUSIVE_ACQUIRE_METHODS.contains(method)) {
                hasExclusiveAcquireFrame = true;
            }
        }
        return hasExclusiveAcquireFrame;
    }

    private static String extractQualifiedMethod(String frame) {
        String trimmed = frame.trim();
        if (trimmed.startsWith("at ")) {
            trimmed = trimmed.substring(3).trim();
        }
        int end = trimmed.indexOf('(');
        if (end < 0) {
            end = trimmed.length();
        }
        int slash = trimmed.lastIndexOf('/', end);
        return trimmed.substring(slash + 1, end).trim();
    }

    private static ParsedThread resolveFooterThread(
            String displayName,
            List<ParsedThread> candidates,
            DeadlockSection dl
    ) {
        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        Set<String> expectedWaits = dl.waitingLocksByThread().getOrDefault(displayName, Set.of());
        Set<String> expectedHolds = dl.heldLocksByThread().getOrDefault(displayName, Set.of());
        if (expectedWaits.isEmpty() && expectedHolds.isEmpty()) {
            return null;
        }
        List<ParsedThread> proven = new ArrayList<>();
        for (ParsedThread pt : candidates) {
            boolean waitsOk = true;
            for (String w : expectedWaits) {
                if (!pt.waitingToLockIds().contains(w) && !pt.parkingToWaitIds().contains(w)) {
                    waitsOk = false;
                    break;
                }
            }
            if (!waitsOk) {
                continue;
            }
            boolean holdsOk = true;
            for (String h : expectedHolds) {
                if (!pt.lockedIds().contains(h) && !pt.lockedOwnableSynchronizerIds().contains(h)) {
                    holdsOk = false;
                    break;
                }
            }
            if (holdsOk) {
                proven.add(pt);
            }
        }
        return proven.size() == 1 ? proven.get(0) : null;
    }

    private static String blockKey(ParsedThread thread) {
        return "idx:" + thread.index();
    }

    public static String threadInstanceKey(ParsedThread thread) {
        if (thread.tid() != null && !thread.tid().isBlank()) {
            return "tid:" + thread.tid() + "#idx:" + thread.index();
        }
        if (thread.nid() != null && !thread.nid().isBlank()) {
            return "nid:" + thread.nid() + "#idx:" + thread.index();
        }
        return "idx:" + thread.index();
    }

    public static String registerThreadEvidence(
            ParsedDump dump,
            ParsedThread thread,
            boolean redact,
            Map<String, EvidenceItem> evidenceRegistry
    ) {
        String evId = "ev-" + dump.sourceFileId() + "-t" + thread.index();
        if (!evidenceRegistry.containsKey(evId)) {
            String excerpt = Redactor.redact(joinBounded(thread.rawLines(), 10), redact);
            evidenceRegistry.put(evId, new EvidenceItem(
                    evId,
                    dump.sourceFileId(),
                    dump.dumpTimestampRaw(),
                    List.of(thread.startLine(), thread.endLine()),
                    Redactor.redact(thread.name(), redact),
                    thread.nid(),
                    excerpt
            ));
        }
        return evId;
    }

    private static String joinBounded(List<String> lines, int maxLines) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(maxLines, lines.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines.get(i));
        }
        if (lines.size() > maxLines) {
            sb.append("\n... (").append(lines.size() - maxLines).append(" more lines)");
        }
        return sb.toString();
    }

    private static String sortedKey(List<String> items) {
        List<String> copy = new ArrayList<>(items);
        copy.sort(String::compareTo);
        return String.join("|", copy);
    }
}
