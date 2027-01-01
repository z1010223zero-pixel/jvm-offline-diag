package io.github.zero.jvmdiag.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Internal parsed representation of a single jstack -l dump with 1-indexed line ranges.
 */
public record ParsedDump(
        String sourceFileId,
        String fileHashSha256,
        String dumpTimestampRaw,
        LocalDateTime dumpTimestamp,
        String jvmHeader,
        List<String> jvmInstanceIds,
        List<String> captureSessionIds,
        List<String> pids,
        int lineCount,
        long byteSize,
        List<ParsedThread> threads,
        List<DeadlockSection> jvmDeadlockSections,
        List<String> parseWarnings,
        boolean virtualThreadMarkers
) {
    /**
     * Backward-compatible constructor for unit tests that do not supply header identity lists.
     */
    public ParsedDump(
            String sourceFileId,
            String fileHashSha256,
            String dumpTimestampRaw,
            LocalDateTime dumpTimestamp,
            String jvmHeader,
            String jvmInstanceId,
            int lineCount,
            long byteSize,
            List<ParsedThread> threads,
            List<DeadlockSection> jvmDeadlockSections,
            List<String> parseWarnings
    ) {
        this(
                sourceFileId,
                fileHashSha256,
                dumpTimestampRaw,
                dumpTimestamp,
                jvmHeader,
                (jvmInstanceId == null || jvmInstanceId.isBlank()) ? List.of() : List.of(jvmInstanceId),
                List.of(),
                List.of(),
                lineCount,
                byteSize,
                threads,
                jvmDeadlockSections,
                parseWarnings, false
        );
    }

    public record ParsedThread(
            int index,
            String name,
            String tid,
            String nid,
            String state,
            int startLine,
            int endLine,
            List<String> rawLines,
            List<String> stackFrames,
            List<String> lockedIds,
            List<String> waitingToLockIds,
            List<String> parkingToWaitIds,
            List<String> lockedOwnableSynchronizerIds
    ) {
        public ParsedThread(
                int index,
                String name,
                String tid,
                String nid,
                String state,
                int startLine,
                int endLine,
                List<String> rawLines,
                List<String> stackFrames,
                List<String> lockedIds,
                List<String> waitingToLockIds,
                List<String> parkingToWaitIds
        ) {
            this(index, name, tid, nid, state, startLine, endLine, rawLines, stackFrames,
                    lockedIds, waitingToLockIds, parkingToWaitIds, List.of());
        }
    }

    public record DeadlockSection(
            int startLine,
            int endLine,
            List<String> involvedThreads,
            List<String> rawLines,
            Map<String, Set<String>> waitingLocksByThread,
            Map<String, Set<String>> heldLocksByThread
    ) {
        public DeadlockSection(
                int startLine,
                int endLine,
                List<String> involvedThreads,
                List<String> rawLines
        ) {
            this(startLine, endLine, involvedThreads, rawLines, Map.of(), Map.of());
        }
    }
}
