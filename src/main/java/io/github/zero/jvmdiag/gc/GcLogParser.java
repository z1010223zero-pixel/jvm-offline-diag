package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import io.github.zero.jvmdiag.model.ParsedGcLog.*;
import io.github.zero.jvmdiag.redact.Redactor;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** One pass. Retain event summaries and selected evidence, never the phase log. */
public final class GcLogParser {
    public static final long DEFAULT_MAX_FILE_BYTES = 50L * 1024 * 1024;
    public static final int DEFAULT_MAX_LINES = 500_000;
    private static final Pattern DECORATOR = Pattern.compile("\\[([^]]+)]\\s*");
    private static final Pattern ID = Pattern.compile("GC\\((\\d{1,9})\\)\\s*(.*)");
    private static final Pattern BANNER = Pattern.compile("Using (G1|Parallel|Serial|ZGC|Shenandoah|CMS|The Z Garbage Collector)\\b");
    private static final String NUMBER = "\\d{1,16}(?:\\.\\d{1,9})?";
    private static final Pattern SECONDS = Pattern.compile(NUMBER + "s");
    private static final Pattern MILLIS = Pattern.compile("\\d{1,16}ms");
    private static final Pattern NEGATIVE_UPTIME = Pattern.compile("-" + NUMBER + "m?s");
    private static final Set<String> LEVELS = Set.of("info", "debug", "trace", "warning", "error");
    private static final Pattern NUMERIC_DECORATOR = Pattern.compile("\\d{1,10}");
    private static final String SIZE_TOKEN = NUMBER + "[BKMGTP]";
    private static final String SIZE = "(" + SIZE_TOKEN + ")";
    private static final Pattern HEAP = Pattern.compile("(?<!\\S)" + SIZE + "->" + SIZE + "\\(" + SIZE + "\\)");
    private static final Pattern MS = Pattern.compile("(?<!\\s)\\s+(" + NUMBER + ")ms$");
    private static final Pattern REGION = Pattern.compile(
            "(Eden|Survivor|Old|Humongous) regions: (\\d{1,10})->(\\d{1,10})(?:\\(\\d{1,10}\\))?(?=\\s|$)");
    private static final String META_CAPACITY = "(?:\\(" + SIZE_TOKEN + "\\))?";
    private static final Pattern META = Pattern.compile(
            "Metaspace: " + SIZE + META_CAPACITY + "->" + SIZE + META_CAPACITY + "(?=\\s|$)");
    private static final Pattern LEGACY = Pattern.compile("\\[(?:Full )?GC(?:\\s|\\()");

    public enum NumericDecoratorLayout {
        AUTO, PID_ONLY, TID_ONLY, PID_TID;

        public static NumericDecoratorLayout parseOption(String raw) {
            return switch (raw) {
                case "auto" -> AUTO;
                case "pid-only" -> PID_ONLY;
                case "tid-only" -> TID_ONLY;
                case "pid-tid" -> PID_TID;
                default -> throw new IllegalArgumentException("Invalid --numeric-decorator-layout");
            };
        }
    }

    public static final class InputLimitExceededException extends IOException {
        final InputFileMeta input;

        InputLimitExceededException(String id, long bytes, int lines, String limit) {
            super("Input exceeds " + limit);
            input = new InputFileMeta(id, null, "UNKNOWN", null, "MISSING", null, null, null, lines, bytes);
        }
    }

    public ParsedGcLog parse(Path path, String id, long maxBytes, int maxLines) throws IOException {
        return parse(path, id, maxBytes, maxLines, true, NumericDecoratorLayout.AUTO);
    }

    public ParsedGcLog parse(Path path, String id, long maxBytes, int maxLines, boolean redact) throws IOException {
        return parse(path, id, maxBytes, maxLines, redact, NumericDecoratorLayout.AUTO);
    }

    public ParsedGcLog parse(Path path, String id, long maxBytes, int maxLines, boolean redact,
                             NumericDecoratorLayout layout) throws IOException {
        long size = Files.size(path);
        if (size > maxBytes) throw new InputLimitExceededException(id, size, 0, "--max-file-bytes");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        State state = new State(id, redact, layout == null ? NumericDecoratorLayout.AUTO : layout);
        // Check actual reads too, in case the file grew after stat.
        try (var stream = new DigestInputStream(Files.newInputStream(path), digest) {
            long bytes;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0 && (bytes += n) > maxBytes)
                    throw new InputLimitExceededException(id, bytes, state.line, "--max-file-bytes");
                return n;
            }
        }; var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String raw;
            while ((raw = reader.readLine()) != null) {
                if (++state.line > maxLines)
                    throw new InputLimitExceededException(id, size, state.line, "--max-lines");
                state.accept(raw);
            }
            return state.finish(stream.bytes, HexFormat.of().formatHex(digest.digest()));
        }
    }

    private static final BigDecimal KIB = BigDecimal.valueOf(1024L);

    private static BigDecimal exactBytes(String token) {
        int unit = "BKMGTP".indexOf(token.charAt(token.length() - 1));
        return new BigDecimal(token.substring(0, token.length() - 1)).multiply(KIB.pow(unit));
    }

    private static double mb(String token) {
        int unit = "BKMGTP".indexOf(token.charAt(token.length() - 1));
        return Math.scalb(Double.parseDouble(token.substring(0, token.length() - 1)), (unit - 2) * 10);
    }

    private static Type classify(String message) {
        if (message.startsWith("Pause Young (Normal)")) return Type.G1_YOUNG_NORMAL;
        if (message.startsWith("Pause Young (Concurrent Start)")) return Type.G1_YOUNG_CONCURRENT_START;
        if (message.startsWith("Pause Young (Prepare Mixed)")) return Type.G1_YOUNG_PREPARE_MIXED;
        if (message.startsWith("Pause Young (Mixed)")) return Type.G1_YOUNG_MIXED;
        if (message.equals("Pause Full") || message.startsWith("Pause Full ")) return Type.G1_FULL;
        if (message.startsWith("Pause Remark")) return Type.G1_REMARK;
        if (message.startsWith("Pause Cleanup")) return Type.G1_CLEANUP;
        if (message.startsWith("Concurrent Mark Cycle") || message.startsWith("Concurrent Undo Cycle"))
            return Type.G1_CONCURRENT_MARK_CYCLE;
        return Type.G1_OTHER;
    }

    private record Open(Type type, Time start, EvidenceItem evidence, String raw, Map<String, Delta> deltas,
                        List<Marker> markers) {}

    private static final class State {
        final String id;
        final boolean redact;
        final NumericDecoratorLayout layout;
        final Set<String> collectors = new HashSet<>();
        final Map<Integer, List<Marker>> pendingMarkers = new LinkedHashMap<>();
        final List<Event> events = new ArrayList<>();
        final List<EvidenceItem> incomplete = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        // Remark and Cleanup can be nested within a cycle with the very same GC id.
        final Map<Integer, Open> pauses = new LinkedHashMap<>(), cycles = new LinkedHashMap<>();
        // Track numeric decorators per line to distinguish pid-only, pid+tid, and varying tid-only layouts.
        final Set<String> singleNumericValues = new LinkedHashSet<>();
        int line, numericArity;
        boolean unified, legacy, reversed, conflict, corrupt, numericLayoutAmbiguous, singleNumericWarned;
        String version, pairedPid, firstRaw, lastRaw;
        Double firstWall, lastWall, firstUp, lastUp, minBootEpochMs, maxBootEpochMs;
        BigDecimal firstWallExact, lastWallExact, firstUpExact, lastUpExact;
        EvidenceItem banner;

        State(String id, boolean redact, NumericDecoratorLayout layout) {
            this.id = id;
            this.redact = redact;
            this.layout = layout;
        }

        void warn(String reason) {
            if (warnings.size() < 8) warnings.add(id + " line " + line + " " + reason);
        }

        EvidenceItem evidence(Integer gc, Type type, Time t, int from, String raw) {
            return evidenceWithType(gc, type == null ? null : type.name(), t, from, raw);
        }

        EvidenceItem evidenceWithType(Integer gc, String eventType, Time t, int from, String raw) {
            return new EvidenceItem("ev-" + id + "-" + line, id, t.raw(), List.of(from, line),
                    gc, eventType, Redactor.redact(raw, redact));
        }

        String deriveRedactedCause(String rawCause, boolean hasStart, boolean hasHeap, String redactedExcerpt) {
            if (!redact) return rawCause;
            if (hasStart && !redactedExcerpt.contains("\n")) return "[REDACTED_SECRET]";
            String closing = hasStart
                    ? redactedExcerpt.substring(redactedExcerpt.lastIndexOf('\n') + 1)
                    : redactedExcerpt;
            var d = DECORATOR.matcher(closing);
            int pos = 0;
            while (d.region(pos, closing.length()).lookingAt()) pos = d.end();
            String text = closing.substring(pos).trim();
            var match = ID.matcher(text);
            if (!match.matches()) return "[REDACTED_SECRET]";
            String rMsg = match.group(2);
            var rHeap = HEAP.matcher(rMsg);
            var rDur = MS.matcher(rMsg);
            boolean rHasHeap = rHeap.find();
            if (rHasHeap != hasHeap) return "[REDACTED_SECRET]";
            if (!(rHasHeap ? rDur.region(rHeap.end(), rMsg.length()).matches() : rDur.find())) {
                return "[REDACTED_SECRET]";
            }
            int end = rHasHeap ? rHeap.start() : rDur.start();
            return Redactor.redact(rMsg.substring(0, end).trim(), true);
        }

        void accept(String raw) {
            if (raw.isBlank()) return;
            if (line == 1 && raw.charAt(0) == '\ufeff') raw = raw.substring(1);
            if (raw.indexOf('\0') >= 0 || raw.indexOf('\ufffd') >= 0) {
                corrupt = true;
                warn("Invalid input text");
                return;
            }
            var d = DECORATOR.matcher(raw);
            int pos = 0;
            String tags = null, level = null, wallText = null, upText = null;
            Double wall = null, up = null;
            BigDecimal wallExact = null, upExact = null;
            List<String> numericTokens = null;
            while (d.region(pos, raw.length()).lookingAt()) {
                pos = d.end();
                String v = d.group(1).trim();
                if (LEVELS.contains(v)) level = v;
                else if (v.equals("gc") || v.startsWith("gc,")) tags = v;
                else if (v.length() > 10 && v.charAt(4) == '-') {
                    try {
                        long epochMs = Instant.from(OffsetDateTime.parse(v.replaceFirst("([+-]\\d\\d)(\\d\\d)$", "$1:$2"))).toEpochMilli();
                        wallExact = BigDecimal.valueOf(epochMs);
                        wall = (double) epochMs;
                        wallText = v;
                    } catch (DateTimeException ex) {
                        warn("Malformed wall clock");
                    }
                } else if (NEGATIVE_UPTIME.matcher(v).matches()) {
                    // A valid wall clock must not mask an impossible JVM uptime.
                    reversed = true;
                    warn("Negative JVM uptime");
                } else if (MILLIS.matcher(v).matches()) {
                    BigDecimal msExact = new BigDecimal(v.substring(0, v.length() - 2));
                    double ms = msExact.doubleValue();
                    if (ms >= 1e11) {
                        wallExact = msExact;
                        wall = ms;
                        wallText = v;
                    } else {
                        upExact = msExact;
                        up = ms;
                        upText = v;
                    }
                } else if (SECONDS.matcher(v).matches()) {
                    // Exact decimal scaling so fractional seconds/durations never drift at pause boundaries.
                    upExact = new BigDecimal(v.substring(0, v.length() - 1)).movePointRight(3);
                    up = upExact.doubleValue();
                    upText = v;
                } else if (NUMERIC_DECORATOR.matcher(v).matches()) {
                    if (numericTokens == null) numericTokens = new ArrayList<>(2);
                    numericTokens.add(v);
                }
            }
            if (tags == null) {
                if (LEGACY.matcher(raw).find()) legacy = true;
                if (unified && (raw.contains("[gc") || raw.contains("GC("))) {
                    incomplete.add(evidence(null, null, new Time(null, null, null), line, raw));
                } else if (raw.contains("GC(")) corrupt = true;
                warn("Unrecognized log line");
                return;
            }
            if ("warning".equals(level) || "error".equals(level)) warn("HotSpot GC " + level);
            unified = true;
            if (numericTokens != null) {
                recordNumericDecorators(numericTokens);
            }
            if (wallExact != null) {
                if (firstWallExact == null) { firstWallExact = wallExact; firstWall = wall; }
                if (lastWallExact != null && wallExact.compareTo(lastWallExact) < 0) reversed = true;
                lastWallExact = wallExact;
                lastWall = wall;
            }
            if (upExact != null) {
                if (firstUpExact == null) { firstUpExact = upExact; firstUp = up; }
                if (lastUpExact != null && upExact.compareTo(lastUpExact) < 0) reversed = true;
                lastUpExact = upExact;
                lastUp = up;
            }
            if (wall != null && up != null) {
                double bootEpoch = wall - up;
                minBootEpochMs = minBootEpochMs == null ? bootEpoch : Math.min(minBootEpochMs, bootEpoch);
                maxBootEpochMs = maxBootEpochMs == null ? bootEpoch : Math.max(maxBootEpochMs, bootEpoch);
            }
            Time t = new Time(wall, up, wallText != null ? wallText : upText, wallExact, upExact);
            if (t.raw() != null) {
                if (firstRaw == null) firstRaw = t.raw();
                lastRaw = t.raw();
            }
            String text = raw.substring(pos).trim();
            if (text.isEmpty()) {
                incomplete.add(evidence(null, null, t, line, raw));
                return;
            }
            var using = BANNER.matcher(text);
            if (using.lookingAt()) {
                collectors.add(using.group(1).startsWith("The Z") ? "ZGC" : using.group(1).toUpperCase(Locale.ROOT));
                banner = evidence(null, null, t, line, raw);
                return;
            }
            if (tags.contains("init") && text.startsWith("Version:")) {
                if (version != null && !version.equals(text)) conflict = true;
                version = text;
            }
            var match = ID.matcher(text);
            if (!match.matches()) {
                if (text.startsWith("GC(") || text.equals("GC")) incomplete.add(evidence(null, null, t, line, raw));
                else if (tags.equals("gc")) warn("Unrecognized GC message");
                return;
            }
            acceptEvent(Integer.parseInt(match.group(1)), match.group(2), tags, t, raw);
        }

        void recordNumericDecorators(List<String> tokens) {
            int count = tokens.size();
            if (numericArity == 0) {
                numericArity = count;
            } else if (numericArity != count) {
                if (!numericLayoutAmbiguous) warn("Mixed numeric decorator layout; PID treated as unknown");
                numericLayoutAmbiguous = true;
                return;
            }
            if (layout == NumericDecoratorLayout.PID_ONLY) {
                if (count != 1) {
                    if (!numericLayoutAmbiguous) warn("Declared pid-only layout does not match decorator count; PID treated as unknown");
                    numericLayoutAmbiguous = true;
                    return;
                }
                if (singleNumericValues.size() < 4) singleNumericValues.add(tokens.get(0));
                if (singleNumericValues.size() > 1) {
                    conflict = true;
                    if (!singleNumericWarned) {
                        singleNumericWarned = true;
                        warn("Conflicting PID in declared pid-only decorators");
                    }
                }
                return;
            }
            if (layout == NumericDecoratorLayout.TID_ONLY) {
                if (count != 1 && !numericLayoutAmbiguous) {
                    numericLayoutAmbiguous = true;
                    warn("Declared tid-only layout does not match decorator count; PID treated as unknown");
                }
                return;
            }
            if (layout == NumericDecoratorLayout.PID_TID && count != 2) {
                if (!numericLayoutAmbiguous) warn("Declared pid-tid layout does not match decorator count; PID treated as unknown");
                numericLayoutAmbiguous = true;
                return;
            }
            if (count == 2) {
                // HotSpot Unified Logging canonical order is always [pid][tid] when both are enabled.
                String linePid = tokens.get(0);
                if (pairedPid != null && !pairedPid.equals(linePid)) {
                    conflict = true;
                    warn("Conflicting PID in pid+tid decorators");
                }
                pairedPid = linePid;
            } else if (count == 1) {
                if (singleNumericValues.size() < 4) singleNumericValues.add(tokens.get(0));
                if (singleNumericValues.size() > 1 && !singleNumericWarned) {
                    singleNumericWarned = true;
                    warn("Varying single numeric decorator (likely tid-only); PID treated as unknown");
                }
            } else {
                if (!numericLayoutAmbiguous) warn("Unsupported numeric decorator count; PID treated as unknown");
                numericLayoutAmbiguous = true;
            }
        }

        void acceptEvent(int gc, String msg, String tags, Time t, String raw) {
            if (msg.startsWith("Garbage Collection (") || msg.startsWith("Pause Mark Start")) collectors.add("ZGC");
            if (msg.startsWith("Pause Init Mark") || msg.startsWith("Pause Final Mark")) collectors.add("SHENANDOAH");
            if (msg.startsWith("PSYoungGen:")) collectors.add("PARALLEL");
            if (msg.startsWith("DefNew:")) collectors.add("SERIAL");
            Type type = classify(msg);
            boolean cycle = !type.stw();
            if (msg.contains("(G1 ") || cycle || type.name().startsWith("G1_YOUNG_")
                    || type == Type.G1_REMARK || type == Type.G1_CLEANUP) collectors.add("G1");
            if (!cycle && !msg.startsWith("Pause ")) {
                detail(gc, t, msg, raw);
                if (tags.equals("gc") && !msg.startsWith("To-space") && !msg.startsWith("Evacuation Failure")) {
                    warn("Unknown GC event");
                    if (msg.isEmpty() || "Pause ".startsWith(msg) || "Concurrent Mark Cycle".startsWith(msg)
                            || "Concurrent Undo Cycle".startsWith(msg))
                        incomplete.add(evidence(gc, type, t, line, raw));
                }
                return;
            }
            if (type == Type.G1_OTHER) warn("G1_OTHER pause");
            var open = cycle ? cycles : pauses;
            var duration = MS.matcher(msg);
            var heap = HEAP.matcher(msg);
            boolean hasHeap = heap.find();
            // Only the final duration can close a summary, directly after the heap if present.
            if (!(hasHeap ? duration.region(heap.end(), msg.length()).matches() : duration.find())) {
                Open previous = open.put(gc, new Open(type, t, evidence(gc, type, t, line, raw), raw,
                        new LinkedHashMap<>(), new ArrayList<>()));
                if (previous != null) {
                    incomplete.add(previous.evidence());
                    // A partial closing summary belongs to the original event, not a second open pause.
                    if (hasHeap || msg.contains("->")) open.remove(gc);
                }
                return;
            }
            Open start = open.remove(gc);
            if (start != null && start.type() != type) {
                incomplete.add(start.evidence());
                start = null;
            }
            int from = start == null ? line : start.evidence().rawLineRange().get(0);
            if (!hasHeap && msg.contains("->")) {
                incomplete.add(evidence(gc, type, t, from, raw));
                return;
            }
            if (!cycle && !hasHeap) warn("Missing heap sizes");
            String cause = msg.substring(0, hasHeap ? heap.start() : duration.start()).trim();
            String rawExcerpt = start == null ? raw : start.raw() + "\n" + raw;
            EvidenceItem ev = evidence(gc, type, t, from, rawExcerpt);
            // Derive cause from the full-boundary redacted excerpt so decorator/multi-line redaction never narrows on cause.
            String redactedCause = deriveRedactedCause(cause, start != null, hasHeap, ev.excerpt());
            List<Marker> markers = start == null ? List.of() : start.markers();
            if (!cycle && pendingMarkers.containsKey(gc)) {
                var earlier = pendingMarkers.remove(gc);
                earlier.addAll(markers);
                markers = earlier;
            }
            BigDecimal durationExact = new BigDecimal(duration.group(1));
            events.add(new Event(type, start == null ? null : start.start(), t, durationExact.doubleValue(), durationExact,
                    hasHeap ? mb(heap.group(1)) : null, hasHeap ? mb(heap.group(2)) : null,
                    hasHeap ? mb(heap.group(3)) : null,
                    hasHeap ? exactBytes(heap.group(1)) : null, hasHeap ? exactBytes(heap.group(2)) : null,
                    hasHeap ? exactBytes(heap.group(3)) : null,
                    redactedCause,
                    start == null ? Map.of() : start.deltas(), markers, ev));
        }

        void detail(int gc, Time t, String msg, String raw) {
            Open open = pauses.get(gc);
            MarkerKind markerKind = msg.equalsIgnoreCase("To-space exhausted") ? MarkerKind.TO_SPACE_EXHAUSTED
                    : msg.equalsIgnoreCase("Evacuation Failure") ? MarkerKind.EVACUATION_FAILURE : null;
            if (markerKind != null) {
                var markers = open == null ? pendingMarkers.computeIfAbsent(gc, ignored -> new ArrayList<>())
                        : open.markers();
                markers.add(new Marker(markerKind, evidenceWithType(gc, markerKind.name(), t, line, raw)));
            }
            if (open == null) return;
            var region = REGION.matcher(msg);
            var meta = META.matcher(msg);
            if (region.lookingAt()) open.deltas().put(region.group(1),
                    new Delta(Double.parseDouble(region.group(2)), Double.parseDouble(region.group(3))));
            if (meta.lookingAt()) open.deltas().put("Metaspace", new Delta(mb(meta.group(1)), mb(meta.group(2))));
        }

        ParsedGcLog finish(long bytes, String hash) {
            pendingMarkers.values().forEach(items -> incomplete.add(items.get(0).evidence()));
            pauses.values().forEach(o -> incomplete.add(o.evidence()));
            cycles.values().forEach(o -> incomplete.add(o.evidence()));
            String collector = collectors.size() > 1 ? "MIXED" : collectors.stream().findFirst().orElse(null);
            String provenance = collectors.size() > 1 ? "CONFLICTING" : banner != null ? "EXPLICIT_INIT_BANNER"
                    : collector == null ? "MISSING" : "INFERRED_FROM_EVENTS";
            String format = legacy ? "LEGACY_NON_UNIFIED" : unified && !corrupt ? "UNIFIED_XLOG_GC" : "UNKNOWN";
            String resolvedPid = null;
            if (!numericLayoutAmbiguous && !conflict) {
                if (numericArity == 2 && (layout == NumericDecoratorLayout.AUTO || layout == NumericDecoratorLayout.PID_TID)) {
                    resolvedPid = pairedPid;
                } else if (numericArity == 1 && layout == NumericDecoratorLayout.PID_ONLY && singleNumericValues.size() == 1) {
                    resolvedPid = singleNumericValues.iterator().next();
                } else if (numericArity == 1 && layout == NumericDecoratorLayout.AUTO && !singleNumericWarned) {
                    warn("Ambiguous single numeric decorator (pid or tid without explicit layout); PID treated as unknown");
                }
            }
            var input = new InputFileMeta(id, hash, format, collector, provenance, firstRaw, lastRaw, resolvedPid, line, bytes);
            return new ParsedGcLog(input, events, incomplete, warnings,
                    new Time(firstWall, firstUp, firstRaw, firstWallExact, firstUpExact),
                    new Time(lastWall, lastUp, lastRaw, lastWallExact, lastUpExact),
                    reversed, conflict, version, banner, minBootEpochMs, maxBootEpochMs);
        }
    }
}
