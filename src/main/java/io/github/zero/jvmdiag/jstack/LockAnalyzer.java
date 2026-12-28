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
 * Runs independently on each dump so verified deadlocks are still reported even when multi-dump
 * comparability is INCOMPARABLE (DOT-002).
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
            Set<String> reportedDeadlockThreadKeys = new HashSet<>();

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
                Map<String, ParsedThread> byName = indexByName(dump.threads());
                List<Map<String, Object>> cycleNodes = new ArrayList<>();
                for (String tName : dl.involvedThreads()) {
                    ParsedThread pt = byName.get(tName);
                    if (pt != null) {
                        String tEvId = registerThreadEvidence(dump, pt, redact, evidence);
                        evIds.add(tEvId);
                        Map<String, Object> node = new LinkedHashMap<>();
                        node.put("thread_name", pt.name());
                        node.put("nid", pt.nid());
                        node.put("locked_ids", pt.lockedIds());
                        node.put("waiting_to_lock_ids", pt.waitingToLockIds());
                        cycleNodes.add(node);
                    }
                }

                Map<String, Object> details = new LinkedHashMap<>();
                details.put("source_file_id", dump.sourceFileId());
                details.put("involved_threads", dl.involvedThreads());
                details.put("cycle_nodes", cycleNodes);

                facts.add(new ConfirmedFact(
                        "JVM_REPORTED_DEADLOCK",
                        "JVM reported Java-level deadlock in " + dump.sourceFileId()
                                + " involving threads: " + String.join(", ", dl.involvedThreads()),
                        details,
                        evIds
                ));
                reportedDeadlockThreadKeys.add(sortedKey(dl.involvedThreads()));
            }

            // 2. Verified wait-for lock cycle detection (independent of JVM footer)
            Map<String, ParsedThread> lockHolders = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                for (String lockId : t.lockedIds()) {
                    lockHolders.put(lockId, t);
                }
            }
            Map<String, ParsedThread> waitNext = new HashMap<>();
            Map<String, String> waitLockId = new HashMap<>();
            for (ParsedThread t : dump.threads()) {
                for (String wLock : t.waitingToLockIds()) {
                    ParsedThread holder = lockHolders.get(wLock);
                    if (holder != null && !holder.name().equals(t.name())) {
                        waitNext.put(t.name(), holder);
                        waitLockId.put(t.name(), wLock);
                        break;
                    }
                }
            }

            Set<String> visitedGlobal = new HashSet<>();
            for (ParsedThread start : dump.threads()) {
                if (!waitNext.containsKey(start.name()) || visitedGlobal.contains(start.name())) {
                    continue;
                }
                List<String> path = new ArrayList<>();
                Map<String, Integer> pathIndex = new HashMap<>();
                ParsedThread curr = start;
                while (curr != null && waitNext.containsKey(curr.name())) {
                    if (pathIndex.containsKey(curr.name())) {
                        int cycleStart = pathIndex.get(curr.name());
                        List<String> cycleNames = new ArrayList<>(path.subList(cycleStart, path.size()));
                        String key = sortedKey(cycleNames);
                        if (!reportedDeadlockThreadKeys.contains(key)) {
                            reportedDeadlockThreadKeys.add(key);
                            Map<String, ParsedThread> byName = indexByName(dump.threads());
                            List<String> evIds = new ArrayList<>();
                            List<String> locks = new ArrayList<>();
                            for (String cname : cycleNames) {
                                ParsedThread pt = byName.get(cname);
                                if (pt != null) {
                                    evIds.add(registerThreadEvidence(dump, pt, redact, evidence));
                                }
                                if (waitLockId.containsKey(cname)) {
                                    locks.add(waitLockId.get(cname));
                                }
                            }
                            Map<String, Object> details = new LinkedHashMap<>();
                            details.put("source_file_id", dump.sourceFileId());
                            details.put("cycle_threads", cycleNames);
                            details.put("cycle_lock_ids", locks);
                            facts.add(new ConfirmedFact(
                                    "VERIFIED_LOCK_CYCLE",
                                    "Verified closed wait-for lock cycle in " + dump.sourceFileId()
                                            + ": " + String.join(" -> ", cycleNames),
                                    details,
                                    evIds
                            ));
                        }
                        break;
                    }
                    if (visitedGlobal.contains(curr.name())) {
                        break;
                    }
                    pathIndex.put(curr.name(), path.size());
                    path.add(curr.name());
                    curr = waitNext.get(curr.name());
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
                        holder != null ? holder.name() : null,
                        waiters.size(),
                        new ArrayList<>(evIds)
                ));
            }
        }

        return new LockAnalysisResult(facts, contention, evidence);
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

    private static Map<String, ParsedThread> indexByName(List<ParsedThread> threads) {
        Map<String, ParsedThread> map = new HashMap<>();
        for (ParsedThread t : threads) {
            map.putIfAbsent(t.name(), t);
        }
        return map;
    }

    private static String sortedKey(List<String> names) {
        List<String> copy = new ArrayList<>(names);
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
