package io.github.zero.jvmdiag.model;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Internal parsed representation of a single jstack -l dump with 1-indexed line ranges.
 */
public record ParsedDump(
        String sourceFileId,
        String fileHashSha256,
        String dumpTimestampRaw,
        LocalDateTime dumpTimestamp,
        String jvmHeader,
        String captureSessionId,
        int lineCount,
        long byteSize,
        List<ParsedThread> threads,
        List<DeadlockSection> jvmDeadlockSections,
        List<String> parseWarnings
) {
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
            List<String> parkingToWaitIds
    ) {}

    public record DeadlockSection(
            int startLine,
            int endLine,
            List<String> involvedThreads,
            List<String> rawLines
    ) {}
}
