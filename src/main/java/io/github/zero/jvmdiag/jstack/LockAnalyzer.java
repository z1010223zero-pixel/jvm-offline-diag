package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.JstackReport.ConfirmedFact;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.LockContentionItem;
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
 * - Uses unique per-dump thread instance keys (tid / nid+index / index) as graph nodes so
 *   distinct threads sharing a display name can never fold an acyclic chain into a false cycle (DOT-004).
 * - Binds JVM deadlock footer participants only when uniquely proven by display name + footer lock IDs;
 *   never attaches unrelated same-name bystanders or guesses among ambiguous candidates (Issue #3).
 * - Supports wait-for cycle verification for both traditional monitors (- locked / - waiting to lock)
 *   and ownable synchronizers (Locked ownable synchronizers: - <0x...> + - parking to wait for <0x...>)
 *   only when exclusive ownership is explicitly proven in the same dump (Issue #2).
 * - Redacts all exported thread names, summaries, and excerpts when redact=true (DOT-005).
 */
public final class LockAnalyzer {

    public record LockAnalysisResult(
            List<ConfirmedFact> confirmedFacts,
            List<LockContentionItem> lockContentionTop,
            Map<String, EvidenceItem> evidence
    ) {}

    public LockAnalysisResult analyze(List<ParsedDump> dumps, boolean redact) {
        List<ConfirmedFact> facts = new ArrayList<>();
        Map<String, EvidenceItem> evidence = new LinkedHashMap<>();

        for (ParsedDump dump : dumps) {
            Set<String> reportedDeadlockKeys = new HashSet<>();
            Map<String, ParsedThread> byInstanceKey = new LinkedHashMap<>();
            Map<String, List<ParsedThread>> byDisplayName = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                byInstanceKey.put(threadInstanceKey(t), t);
                byDisplayName.computeIfAbsent(t.name(), k -> new ArrayList<>()).add(t);
            }

            // 1. JVM-reported deadlock sections (highest-certainty confirmed fact)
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
                List<String> involvedInstanceKeys = new ArrayList<>();
                List<String> ambiguousBindings = new ArrayList<>();

                for (String tName : dl.involvedThreads()) {
                    List<ParsedThread> matches = byDisplayName.getOrDefault(tName, List.of());
                    ParsedThread resolved = resolveFooterThread(tName, matches, dl);
                    if (resolved != null) {
                        String tEvId = registerThreadEvidence(dump, resolved, redact, evidence);
                        if (!evIds.contains(tEvId)) {
                            evIds.add(tEvId);
                        }
                        involvedInstanceKeys.add(threadInstanceKey(resolved));
                        Map<String, Object> node = new LinkedHashMap<>();
                        node.put("thread_name", Redactor.redact(resolved.name(), redact));
                        node.put("tid", resolved.tid());
                        node.put("nid", resolved.nid());
                        node.put("locked_ids", resolved.lockedIds());
                        node.put("locked_ownable_synchronizer_ids", resolved.lockedOwnableSynchronizerIds());
                        node.put("waiting_to_lock_ids", resolved.waitingToLockIds());
                        node.put("parking_to_wait_ids", resolved.parkingToWaitIds());
                        cycleNodes.add(node);
                    } else if (matches.size() > 1) {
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
                            "One or more footer thread names matched multiple threads without unique lock-ID disambiguation; "
                                    + "trusted JVM footer evidence is retained without guessing thread instances.");
                }

                facts.add(new ConfirmedFact(
                        "JVM_REPORTED_DEADLOCK",
                        "JVM reported Java-level deadlock in " + dump.sourceFileId()
                                + " involving threads: " + String.join(", ", redactedInvolvedNames),
                        details,
                        evIds
                ));
                if (ambiguousBindings.isEmpty() && !involvedInstanceKeys.isEmpty()) {
                    reportedDeadlockKeys.add(sortedKey(involvedInstanceKeys));
                }
            }

            // 2. Verified wait-for lock cycle detection keyed by unique per-dump thread instance key (DOT-004 & Issue #2)
            Map<String, ParsedThread> monitorHolders = new HashMap<>();
            Map<String, ParsedThread> ownableSyncHolders = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                for (String lockId : t.lockedIds()) {
                    monitorHolders.put(lockId, t);
                }
                for (String syncId : t.lockedOwnableSynchronizerIds()) {
                    ownableSyncHolders.put(syncId, t);
                }
            }
            Map<String, ParsedThread> waitNext = new HashMap<>();
            Map<String, String> waitLockId = new HashMap<>();
            Map<String, String> waitEdgeType = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                String tKey = threadInstanceKey(t);
                boolean edgeFound = false;
                for (String wLock : t.waitingToLockIds()) {
                    ParsedThread holder = monitorHolders.get(wLock);
                    if (holder != null && !threadInstanceKey(holder).equals(tKey)) {
                        waitNext.put(tKey, holder);
                        waitLockId.put(tKey, wLock);
                        waitEdgeType.put(tKey, "monitor");
                        edgeFound = true;
                        break;
                    }
                }
                if (!edgeFound) {
                    // Only infer ownable-synchronizer wait edge when another thread explicitly proves
                    // exclusive ownership of the exact same synchronizer instance in Locked ownable synchronizers.
                    // ConditionObject / BlockingQueue / Semaphore / unowned parks have no owner and are never edges.
                    for (String pLock : t.parkingToWaitIds()) {
                        ParsedThread holder = ownableSyncHolders.get(pLock);
                        if (holder != null && !threadInstanceKey(holder).equals(tKey)) {
                            waitNext.put(tKey, holder);
                            waitLockId.put(tKey, pLock);
                            waitEdgeType.put(tKey, "ownable_synchronizer");
                            break;
                        }
                    }
                }
            }

            Set<String> visitedGlobal = new HashSet<>();
            for (ParsedThread start : dump.threads()) {
                String startKey = threadInstanceKey(start);
                if (!waitNext.containsKey(startKey) || visitedGlobal.contains(startKey)) {
                    continue;
                }
                List<String> path = new ArrayList<>();
                Map<String, Integer> pathIndex = new HashMap<>();
                ParsedThread curr = start;
                while (curr != null) {
                    String currKey = threadInstanceKey(curr);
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
                                ParsedThread pt = byInstanceKey.get(cKey);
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

        // 3. Lock contention top-N on latest dump (traditional monitors)
        List<LockContentionItem> contention = new ArrayList<>();
        if (!dumps.isEmpty()) {
            ParsedDump latest = dumps.get(dumps.size() - 1);
            Map<String, ParsedThread> holders = new HashMap<>();
            Map<String, List<ParsedThread>> waitersByLock = new LinkedHashMap<>();
            for (ParsedThread t : latest.threads()) {
                for (String lockId : t.lockedIds()) {
                    holders.put(lockId, t);
                }
                for (String wLock : t.waitingToLockIds()) {
                    waitersByLock.computeIfAbsent(wLock, k -> new ArrayList<>()).add(t);
                }
            }
            List<Map.Entry<String, List<ParsedThread>>> sorted = new ArrayList<>(waitersByLock.entrySet());
            sorted.sort(Comparator.comparingInt((Map.Entry<String, List<ParsedThread>> e) -> e.getValue().size()).reversed());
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

        return new LockAnalysisResult(facts, contention, evidence);
    }

    /**
     * Resolves a JVM deadlock footer thread display name to a unique ParsedThread instance.
     * - If exactly 1 thread has that display name, returns it.
     * - If multiple threads share the display name, requires exact lock-ID match against
     *   the footer's waited/held lock IDs for that name and returns a candidate ONLY if
     *   exactly 1 candidate matches; otherwise returns null (explicit ambiguity, no guessing).
     */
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

    public static String threadInstanceKey(ParsedThread thread) {
        if (thread.tid() != null && !thread.tid().isBlank()) {
            return "tid:" + thread.tid();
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
