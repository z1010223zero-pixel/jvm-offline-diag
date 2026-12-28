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

                for (String tName : dl.involvedThreads()) {
                    List<ParsedThread> matches = byDisplayName.getOrDefault(tName, List.of());
                    for (ParsedThread pt : matches) {
                        if (pt.waitingToLockIds().isEmpty() && pt.lockedIds().isEmpty() && matches.size() > 1) {
                            continue;
                        }
                        String tEvId = registerThreadEvidence(dump, pt, redact, evidence);
                        if (!evIds.contains(tEvId)) {
                            evIds.add(tEvId);
                        }
                        involvedInstanceKeys.add(threadInstanceKey(pt));
                        Map<String, Object> node = new LinkedHashMap<>();
                        node.put("thread_name", Redactor.redact(pt.name(), redact));
                        node.put("tid", pt.tid());
                        node.put("nid", pt.nid());
                        node.put("locked_ids", pt.lockedIds());
                        node.put("waiting_to_lock_ids", pt.waitingToLockIds());
                        cycleNodes.add(node);
                    }
                }

                Map<String, Object> details = new LinkedHashMap<>();
                details.put("source_file_id", dump.sourceFileId());
                details.put("involved_threads", redactedInvolvedNames);
                details.put("cycle_nodes", cycleNodes);

                facts.add(new ConfirmedFact(
                        "JVM_REPORTED_DEADLOCK",
                        "JVM reported Java-level deadlock in " + dump.sourceFileId()
                                + " involving threads: " + String.join(", ", redactedInvolvedNames),
                        details,
                        evIds
                ));
                if (!involvedInstanceKeys.isEmpty()) {
                    reportedDeadlockKeys.add(sortedKey(involvedInstanceKeys));
                }
            }

            // 2. Verified wait-for lock cycle detection keyed by unique per-dump thread instance key (DOT-004)
            Map<String, ParsedThread> lockHolders = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                for (String lockId : t.lockedIds()) {
                    lockHolders.put(lockId, t);
                }
            }
            Map<String, ParsedThread> waitNext = new HashMap<>();
            Map<String, String> waitLockId = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                String tKey = threadInstanceKey(t);
                for (String wLock : t.waitingToLockIds()) {
                    ParsedThread holder = lockHolders.get(wLock);
                    if (holder != null && !threadInstanceKey(holder).equals(tKey)) {
                        waitNext.put(tKey, holder);
                        waitLockId.put(tKey, wLock);
                        break;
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
                            }
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("source_file_id", dump.sourceFileId());
                            details.put("cycle_threads", cycleDisplayNames);
                            details.put("cycle_thread_instances", cycleInstances);
                            details.put("cycle_lock_ids", locks);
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

        // 3. Lock contention top-N on latest dump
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
        evidenceRegistry.computeIfAbsent(evId, k -> new EvidenceItem(
                evId,
                dump.sourceFileId(),
                dump.dumpTimestampRaw(),
                List.of(thread.startLine(), thread.endLine()),
                Redactor.redact(thread.name(), redact),
                thread.nid(),
                Redactor.redact(joinBounded(thread.rawLines(), 14), redact)
        ));
        return evId;
    }

    private static String sortedKey(List<String> keys) {
        List<String> copy = new ArrayList<>(keys);
        copy.sort(String::compareTo);
        return String.join("|", copy);
    }

    private static String joinBounded(List<String> lines, int maxLines) {
        int limit = Math.min(lines.size(), maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines.get(i));
        }
        if (lines.size() > maxLines) {
            sb.append("\n... (").append(lines.size() - maxLines).append(" more lines)");
        }
        return sb.toString();
    }
}
