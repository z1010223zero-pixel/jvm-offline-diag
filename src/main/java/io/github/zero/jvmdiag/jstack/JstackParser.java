package io.github.zero.jvmdiag.jstack;

import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.DeadlockSection;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming line-numbered parser for HotSpot JDK 17/21 platform-thread jstack -l dumps.
 * Parses monitors (- locked / - waiting to lock), ownable synchronizers
 * (Locked ownable synchronizers: - <0x...> and - parking to wait for <0x...>),
 * all leading # jvm_instance_id= and # capture_session= header declarations separately (DOT-002),
 * and multiple independent HotSpot deadlock footer sections (DOT-007).
 */
public final class JstackParser {

    public static final long DEFAULT_MAX_FILE_BYTES = 50L * 1024 * 1024; // 50 MiB
    public static final int DEFAULT_MAX_LINES = 500_000;

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final Pattern PID_HEADER = Pattern.compile("^#\\s*pid\\s*=\\s*(\\S+)\\s*$");
    private static final Pattern TIMESTAMP_LINE = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})$");
    private static final Pattern JVM_INSTANCE_HEADER = Pattern.compile("^#\\s*jvm_instance_id\\s*=\\s*(\\S+)\\s*$");
    private static final Pattern CAPTURE_SESSION_HEADER = Pattern.compile("^#\\s*capture_session\\s*=\\s*(\\S+)\\s*$");
    // HotSpot can print literal quotes, empty names, or Unicode line separators inside a physical line.
    private static final Pattern THREAD_HEADER = Pattern.compile("^\"(.*)\"\\s+([^\"]*)$", Pattern.DOTALL);
    // Structural HotSpot virtual-thread and mounted-carrier markers (never match arbitrary thread/app names).
    private static final Pattern COMPACT_VIRTUAL_HEADER = Pattern.compile(
            "^#\\d+\\s+\".*\"\\s+virtual\\b[^\"]*$|^VirtualThread\\[#[^\\]]+\\]", Pattern.DOTALL);
    private static final Pattern VIRTUAL_HEADER_META = Pattern.compile(
            "(?:^|\\s)virtual\\b|\\bmounted on\\b|\\(carrier\\)|\\bcarrier\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VIRTUAL_BODY_MARKER = Pattern.compile(
            "^\\s+Carrying virtual thread\\b"
            + "|^\\s+mounted on\\b"
            + "|^\\s+at\\s+(?:java\\.base/)?(?:java\\.lang\\.VirtualThread|jdk\\.internal\\.vm\\.Continuation)\\.[a-zA-Z0-9_$<>]+\\(");
    private static final Pattern TID_PATTERN = Pattern.compile("\\btid=(0x[0-9a-fA-F]+)\\b");
    private static final Pattern NID_PATTERN = Pattern.compile("\\bnid=(0x[0-9a-fA-F]+|\\d+)\\b");
    private static final Pattern STATE_PATTERN = Pattern.compile("^\\s+java\\.lang\\.Thread\\.State:\\s+([A-Z_]+)");
    private static final Pattern STACK_FRAME = Pattern.compile("^\\s+at\\s+(.+)$");
    private static final Pattern LOCKED = Pattern.compile("^\\s+-\\s+locked\\s+<(0x[0-9a-fA-F]+)>");
    private static final Pattern WAITING_TO_LOCK = Pattern.compile("^\\s+-\\s+waiting to lock\\s+<(0x[0-9a-fA-F]+)>");
    private static final Pattern PARKING_TO_WAIT = Pattern.compile("^\\s+-\\s+parking to wait for\\s+<(0x[0-9a-fA-F]+)>");
    private static final Pattern OWNABLE_SYNC_LOCK = Pattern.compile("^\\s+-\\s+<(0x[0-9a-fA-F]+)>");
    private static final Pattern DEADLOCK_THREAD_LINE = Pattern.compile("^\"(.*)\":\\s*$", Pattern.DOTALL);
    private static final Pattern DEADLOCK_WAIT_OBJECT = Pattern.compile("(?:object|ownable synchronizer)\\s+(0x[0-9a-fA-F]+)");
    private static final Pattern DEADLOCK_HELD_BY = Pattern.compile("which is held by \"(.*)\"", Pattern.DOTALL);

    public static class InputLimitExceededException extends IOException {
        private final String sourceFileId;
        private final long byteSize;
        private final int lineCount;
        private final String fileHashSha256;

        public InputLimitExceededException(
                String sourceFileId,
                long byteSize,
                int lineCount,
                String fileHashSha256,
                String message
        ) {
            super(message);
            this.sourceFileId = sourceFileId;
            this.byteSize = byteSize;
            this.lineCount = lineCount;
            this.fileHashSha256 = fileHashSha256;
        }

        public String sourceFileId() { return sourceFileId; }
        public long byteSize() { return byteSize; }
        public int lineCount() { return lineCount; }
        public String fileHashSha256() { return fileHashSha256; }
    }

    public ParsedDump parse(Path path, String sourceFileId, long maxFileBytes, int maxLines) throws IOException {
        long statSize = Files.size(path);
        if (statSize > maxFileBytes) {
            throw new InputLimitExceededException(
                    sourceFileId,
                    statSize,
                    0,
                    null,
                    "File " + sourceFileId + " size " + statSize + " bytes exceeds limit " + maxFileBytes + " bytes");
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        long byteSize;
        String sha256;

        String dumpTimestampRaw = null;
        LocalDateTime dumpTimestamp = null;
        String jvmHeader = null;
        List<String> jvmInstanceIds = new ArrayList<>();
        List<String> captureSessionIds = new ArrayList<>();
        List<String> pids = new ArrayList<>();
        List<ParsedThread> threads = new ArrayList<>();
        List<DeadlockSection> deadlockSections = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        int lineNo = 0;
        int threadIdx = 0;
        boolean virtualSeen = false;
        boolean warnedIncompleteFrame = false;
        boolean seenThreadBody = false;

        boolean inThread = false;
        boolean inOwnableSync = false;
        String curName = null;
        String curTid = null;
        String curNid = null;
        String curState = null;
        int curStartLine = 0;
        int curEndLine = 0;
        List<String> curRawLines = null;
        List<String> curFrames = null;
        List<String> curLocked = null;
        List<String> curWaiting = null;
        List<String> curParking = null;
        List<String> curLockedOwnableSync = null;

        boolean inDeadlock = false;
        int dlStartLine = 0;
        int dlEndLine = 0;
        List<String> dlThreads = null;
        List<String> dlLines = null;
        Map<String, Set<String>> dlWaitingByThread = null;
        Map<String, Set<String>> dlHeldByThread = null;
        String curDlThread = null;
        String curDlWaitObj = null;

        try (var raw = new DigestInputStream(Files.newInputStream(path), md) {
            long count;
            boolean overflow;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    count += n;
                    if (count > maxFileBytes) {
                        overflow = true;
                        return -1;
                    }
                }
                return n;
            }
            @Override public int read() throws IOException {
                int b = super.read();
                if (b >= 0) {
                    count++;
                    if (count > maxFileBytes) {
                        overflow = true;
                        return -1;
                    }
                }
                return b;
            }
        }; BufferedReader reader = new BufferedReader(new InputStreamReader(raw, StandardCharsets.UTF_8.newDecoder()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (raw.overflow) {
                    throw new InputLimitExceededException(
                            sourceFileId,
                            raw.count,
                            lineNo,
                            null,
                            "File " + sourceFileId + " size exceeds limit " + maxFileBytes + " bytes");
                }
                lineNo++;
                if (lineNo > maxLines) {
                    throw new InputLimitExceededException(
                            sourceFileId,
                            raw.count,
                            lineNo - 1,
                            null,
                            "File " + sourceFileId + " line count exceeds limit " + maxLines);
                }

                if (line.indexOf('\0') >= 0) throw new IOException("Binary data in thread dump");
                boolean compactVirtual = COMPACT_VIRTUAL_HEADER.matcher(line).find();
                boolean bodyVirtual = inThread && VIRTUAL_BODY_MARKER.matcher(line).find();
                if (!seenThreadBody) {
                    String trimmedHeader = line.trim();
                    Matcher pid = PID_HEADER.matcher(trimmedHeader);
                    if (pid.matches()) {
                        pids.add(pid.group(1));
                        continue;
                    }
                    Matcher jm = JVM_INSTANCE_HEADER.matcher(trimmedHeader);
                    if (jm.matches()) {
                        jvmInstanceIds.add(jm.group(1));
                        continue;
                    }
                    Matcher cm = CAPTURE_SESSION_HEADER.matcher(trimmedHeader);
                    if (cm.matches()) {
                        captureSessionIds.add(cm.group(1));
                        continue;
                    }
                    if (dumpTimestampRaw == null) {
                        Matcher tsM = TIMESTAMP_LINE.matcher(trimmedHeader);
                        if (tsM.matches()) {
                            dumpTimestampRaw = tsM.group(1);
                            try {
                                dumpTimestamp = LocalDateTime.parse(dumpTimestampRaw, TS_FORMAT);
                            } catch (DateTimeParseException e) {
                                warnings.add(sourceFileId + ": unparseable timestamp '" + dumpTimestampRaw + "'");
                            }
                            continue;
                        }
                    }
                    if (jvmHeader == null && line.startsWith("Full thread dump ")) {
                        jvmHeader = trimmedHeader;
                        continue;
                    }
                }

                if (line.startsWith("Found one Java-level deadlock:")
                        || (line.startsWith("Found ") && line.contains("Java-level deadlock"))) {
                    seenThreadBody = true;
                    if (inThread) {
                        threads.add(new ParsedThread(
                                threadIdx++, curName, curTid, curNid, curState,
                                curStartLine, curEndLine, curRawLines, curFrames,
                                curLocked, curWaiting, curParking, curLockedOwnableSync));
                        inThread = false;
                        inOwnableSync = false;
                    }
                    // DOT-007: HotSpot emits one "Found one Java-level deadlock:" header per cycle
                    // and a single "Found N deadlocks." summary line at the end. Flush the prior
                    // deadlock section before starting the next one so earlier cycles are never lost.
                    if (inDeadlock) {
                        flushDeadlockSection(deadlockSections, dlStartLine, dlEndLine,
                                dlThreads, dlLines, dlWaitingByThread, dlHeldByThread);
                    }
                    inDeadlock = true;
                    dlStartLine = lineNo;
                    dlEndLine = lineNo;
                    dlThreads = new ArrayList<>();
                    dlLines = new ArrayList<>();
                    dlWaitingByThread = new LinkedHashMap<>();
                    dlHeldByThread = new LinkedHashMap<>();
                    curDlThread = null;
                    curDlWaitObj = null;
                    dlLines.add(line);
                    continue;
                }

                if (inDeadlock) {
                    dlLines.add(line);
                    dlEndLine = lineNo;
                    String trimmed = line.trim();
                    Matcher dtm = DEADLOCK_THREAD_LINE.matcher(trimmed);
                    if (dtm.matches()) {
                        curDlThread = dtm.group(1);
                        curDlWaitObj = null;
                        if (!dlThreads.contains(curDlThread)) {
                            dlThreads.add(curDlThread);
                        }
                    } else if (curDlThread != null) {
                        Matcher wmObj = DEADLOCK_WAIT_OBJECT.matcher(line);
                        if (wmObj.find()) {
                            curDlWaitObj = wmObj.group(1);
                            dlWaitingByThread.computeIfAbsent(curDlThread, k -> new LinkedHashSet<>()).add(curDlWaitObj);
                        }
                        Matcher heldM = DEADLOCK_HELD_BY.matcher(line);
                        if (heldM.find() && curDlWaitObj != null) {
                            String holderName = heldM.group(1);
                            dlHeldByThread.computeIfAbsent(holderName, k -> new LinkedHashSet<>()).add(curDlWaitObj);
                        }
                        Matcher lm = LOCKED.matcher(line);
                        if (lm.find()) {
                            dlHeldByThread.computeIfAbsent(curDlThread, k -> new LinkedHashSet<>()).add(lm.group(1));
                        }
                        Matcher wm = WAITING_TO_LOCK.matcher(line);
                        if (wm.find()) {
                            dlWaitingByThread.computeIfAbsent(curDlThread, k -> new LinkedHashSet<>()).add(wm.group(1));
                        }
                        Matcher pm = PARKING_TO_WAIT.matcher(line);
                        if (pm.find()) {
                            dlWaitingByThread.computeIfAbsent(curDlThread, k -> new LinkedHashSet<>()).add(pm.group(1));
                        }
                    }
                    if (line.matches("^Found \\d+ deadlocks?\\.$")) {
                        flushDeadlockSection(deadlockSections, dlStartLine, dlEndLine,
                                dlThreads, dlLines, dlWaitingByThread, dlHeldByThread);
                        inDeadlock = false;
                        curDlThread = null;
                        curDlWaitObj = null;
                    }
                    continue;
                }

                Matcher th = THREAD_HEADER.matcher(line);
                String rest = th.matches() ? th.group(2) : "";
                boolean virtualHeader = compactVirtual || VIRTUAL_HEADER_META.matcher(rest).find();
                boolean quotedHeader = rest.contains("tid=") || rest.contains("nid=") || rest.contains("prio=");
                if (virtualHeader || quotedHeader) {
                    seenThreadBody = true;
                    if (inThread) {
                        threads.add(new ParsedThread(
                                threadIdx++, curName, curTid, curNid, curState,
                                curStartLine, curEndLine, curRawLines, curFrames,
                                curLocked, curWaiting, curParking, curLockedOwnableSync));
                    }
                    // A compact or metadata-tagged virtual/carrier header terminates the previous platform stack.
                    if (virtualHeader) {
                        virtualSeen = true;
                        inThread = false;
                        continue;
                    }
                    inThread = true;
                    inOwnableSync = false;
                    curName = th.group(1);
                    curTid = extractGroup1(TID_PATTERN, rest);
                    curNid = extractGroup1(NID_PATTERN, rest);
                    curState = inferInlineState(rest);
                    curStartLine = lineNo;
                    curEndLine = lineNo;
                    curRawLines = new ArrayList<>();
                    curRawLines.add(line);
                    curFrames = new ArrayList<>();
                    curLocked = new ArrayList<>();
                    curWaiting = new ArrayList<>();
                    curParking = new ArrayList<>();
                    curLockedOwnableSync = new ArrayList<>();
                    continue;
                }

                if (bodyVirtual) {
                    // A mounted carrier's monitors cannot be attributed to a platform thread.
                    virtualSeen = true;
                    inThread = false;
                    inOwnableSync = false;
                    continue;
                }
                if (inThread) {
                    if (line.isBlank()) {
                        if (curRawLines.size() == 1 || inOwnableSync
                                || curRawLines.get(curRawLines.size() - 1).contains("Locked ownable synchronizers")
                                || curRawLines.get(curRawLines.size() - 1).trim().startsWith("- None")) {
                            threads.add(new ParsedThread(
                                    threadIdx++, curName, curTid, curNid, curState,
                                    curStartLine, curEndLine, curRawLines, curFrames,
                                    curLocked, curWaiting, curParking, curLockedOwnableSync));
                            inThread = false;
                            inOwnableSync = false;
                        }
                        continue;
                    }
                    if (line.startsWith("JNI global refs:")) {
                        threads.add(new ParsedThread(
                                threadIdx++, curName, curTid, curNid, curState,
                                curStartLine, curEndLine, curRawLines, curFrames,
                                curLocked, curWaiting, curParking, curLockedOwnableSync));
                        inThread = false;
                        inOwnableSync = false;
                        continue;
                    }
                    if (!Character.isWhitespace(line.charAt(0))) {
                        // Valid HotSpot thread body lines are always indented; any unindented line
                        // (e.g. unclosed/malformed/unrecognized thread header or section boundary)
                        // must close the previous thread so subsequent state/frames/locks are never absorbed.
                        threads.add(new ParsedThread(
                                threadIdx++, curName, curTid, curNid, curState,
                                curStartLine, curEndLine, curRawLines, curFrames,
                                curLocked, curWaiting, curParking, curLockedOwnableSync));
                        inThread = false;
                        inOwnableSync = false;
                        warnings.add(sourceFileId + ": unrecognized thread header or section boundary at line " + lineNo);
                        continue;
                    }

                    curRawLines.add(line);
                    curEndLine = lineNo;

                    if (line.trim().startsWith("Locked ownable synchronizers:")) {
                        inOwnableSync = true;
                        continue;
                    }
                    if (inOwnableSync) {
                        Matcher osm = OWNABLE_SYNC_LOCK.matcher(line);
                        if (osm.find()) {
                            curLockedOwnableSync.add(osm.group(1));
                        }
                        continue;
                    }

                    Matcher sm = STATE_PATTERN.matcher(line);
                    if (sm.find()) {
                        curState = sm.group(1);
                        continue;
                    }
                    Matcher fm = STACK_FRAME.matcher(line);
                    if (fm.find()) {
                        String frame = fm.group(1).trim();
                        // Keep the raw line, but never use a partial location for stack comparisons.
                        int open = frame.indexOf('(');
                        if (open > 0 && frame.indexOf(')', open + 1) > open + 1) {
                            curFrames.add(frame);
                        } else if (!warnedIncompleteFrame) {
                            warnings.add(sourceFileId + ": incomplete stack frame at line " + lineNo);
                            warnedIncompleteFrame = true;
                        }
                        continue;
                    }
                    Matcher lm = LOCKED.matcher(line);
                    if (lm.find()) {
                        curLocked.add(lm.group(1));
                        continue;
                    }
                    Matcher wm = WAITING_TO_LOCK.matcher(line);
                    if (wm.find()) {
                        curWaiting.add(wm.group(1));
                        continue;
                    }
                    Matcher pm = PARKING_TO_WAIT.matcher(line);
                    if (pm.find()) {
                        curParking.add(pm.group(1));
                    }
                }
            }
            if (raw.overflow) {
                throw new InputLimitExceededException(
                        sourceFileId,
                        raw.count,
                        lineNo,
                        null,
                        "File " + sourceFileId + " size exceeds limit " + maxFileBytes + " bytes");
            }
            byteSize = raw.count;
            sha256 = HexFormat.of().formatHex(md.digest());
        }

        if (inThread) {
            threads.add(new ParsedThread(
                    threadIdx, curName, curTid, curNid, curState,
                    curStartLine, curEndLine, curRawLines, curFrames,
                    curLocked, curWaiting, curParking, curLockedOwnableSync));
        }
        if (inDeadlock) {
            flushDeadlockSection(deadlockSections, dlStartLine, dlEndLine,
                    dlThreads, dlLines, dlWaitingByThread, dlHeldByThread);
        }

        if (virtualSeen) {
            warnings.add(sourceFileId + ": Virtual-thread or mounted carrier marker detected. "
                    + "Phase 1 analyzes traditional platform threads only; no virtual-thread lock/pinning detection.");
            // Footer-only names may refer to excluded carriers or virtual threads.
            Set<String> platformNames = new LinkedHashSet<>();
            threads.forEach(thread -> platformNames.add(thread.name()));
            deadlockSections.removeIf(section -> !platformNames.containsAll(section.involvedThreads())
                    || section.rawLines().stream().anyMatch(VIRTUAL_BODY_MARKER.asPredicate()));
        }
        if (dumpTimestamp == null) {
            warnings.add(sourceFileId + ": missing dump timestamp header");
        }
        if (jvmHeader == null) {
            warnings.add(sourceFileId + ": missing Full thread dump JVM header");
        }

        return new ParsedDump(
                sourceFileId,
                sha256,
                dumpTimestampRaw,
                dumpTimestamp,
                jvmHeader,
                List.copyOf(jvmInstanceIds),
                List.copyOf(captureSessionIds),
                List.copyOf(pids),
                lineNo,
                byteSize,
                threads,
                deadlockSections,
                warnings, virtualSeen
        );
    }

    private static void flushDeadlockSection(
            List<DeadlockSection> target,
            int startLine,
            int endLine,
            List<String> threads,
            List<String> rawLines,
            Map<String, Set<String>> waitingByThread,
            Map<String, Set<String>> heldByThread
    ) {
        int trimmedEnd = endLine;
        List<String> trimmedLines = new ArrayList<>(rawLines);
        while (trimmedLines.size() > 1 && trimmedLines.get(trimmedLines.size() - 1).isBlank()) {
            trimmedLines.remove(trimmedLines.size() - 1);
            trimmedEnd--;
        }
        target.add(new DeadlockSection(
                startLine, trimmedEnd, threads, trimmedLines, waitingByThread, heldByThread));
    }

    private static String extractGroup1(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String inferInlineState(String rest) {
        if (rest.contains("runnable")) return "RUNNABLE";
        if (rest.contains("waiting for monitor entry")) return "BLOCKED";
        if (rest.contains("in Object.wait()")) return "WAITING";
        if (rest.contains("waiting on condition")) return "WAITING";
        return "UNKNOWN";
    }

}
