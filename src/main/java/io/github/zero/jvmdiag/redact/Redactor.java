package io.github.zero.jvmdiag.redact;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic redactor for all exported diagnostic fields (DOT-005 / Issue #1).
 *
 * <p>Masks URLs, userinfo connection strings, emails, IPv4/IPv6 (full and compressed),
 * Unix/Windows paths, PEM blocks (full or truncated), quoted/escaped-quoted structured
 * secret key-values (JSON/YAML/logfmt), composite authentication and cookie headers
 * (Bearer, Basic, Digest, OAuth, AWS4-HMAC-SHA256, ApiKey, Token, Cookie/Set-Cookie,
 * X-Api-Key/X-Auth-Token), unquoted compound secret key-values, query-string secrets,
 * and common token prefixes while preserving Java class/method names, timestamps,
 * line numbers, lock IDs (0x...), tid/nid identifiers, and adjacent normal log context.
 *
 * <p><b>Composite Header Finite Grammar &amp; Fail-Closed Contract</b>:
 * <ul>
 *   <li><b>Cookie / Set-Cookie</b>: parses {@code ;}-separated members using RFC 6265 / RFC 9110
 *       token names ({@code [!#$%&*+\-.^_`~0-9A-Za-z]+}, intentionally excluding {@code '} and
 *       {@code |} as structural log delimiters), {@code Expires=<HTTP-date>}, known valueless
 *       attributes ({@code HttpOnly}, {@code Secure}, {@code Partitioned}), and escaped-quoted,
 *       double-quoted, single-quoted, empty, or unquoted values.</li>
 *   <li><b>Digest / OAuth / AWS4-HMAC-SHA256</b>: parses {@code ,}-separated (or {@code ;}-separated)
 *       RFC 9110 {@code token=value} parameters (including RFC 5987 {@code *} parameter names and
 *       {@code SignedHeaders=a;b} values).</li>
 *   <li><b>Conservative fail-closed boundary</b>: when a composite header contains an unclosed
 *       quote, malformed trailing text after a quote, or an unrecognized/malformed member after a
 *       separator, the scanner never partially redacts; it conservatively consumes to the nearest
 *       safe structural boundary ({@code \r}, {@code \n}, {@code |}, {@code ]}, {@code )},
 *       {@code }} or EOF) while preserving adjacent normal context beyond that boundary.</li>
 * </ul>
 */
public final class Redactor {

    private static final String SECRET_KEY_KEYWORDS =
            "(?:password|passwd|pwd|secret|token|apikey|api_key|api-key|access_key|private_key|"
                    + "signing_?key|authorization|signature|credential|session_?id|jsessionid|csrf|"
                    + "set[-_]cookie|cookie)";

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|$)");

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|file|jdbc(?::|%3a)[a-z0-9:]+|redis|rediss|amqp|amqps|mongodb(?:(?:\\+|%2b)srv)?|mysql|postgresql|postgres|ftp|sftp|ssh|ws|wss)"
                    + "(?::|%3a)(?://|%2f%2f)"
                    // Consume bracketed IPv6 hosts without terminating before the URL's query.
                    + "(?:\\[[a-f0-9:.]+\\]|[^\\s\"'<>\\]\\)\\};,])++");

    private static final Pattern FILE_URI_PATH = Pattern.compile(
            "(?i)\\b(?:jar:)?file:(?:/|%2f)[^\\s\"'<>\\]\\)\\};,]+");

    private static final Pattern USERINFO_URI = Pattern.compile(
            "(?i)//[^\\s/@:\"'<>]+:[^\\s/@:\"'<>]+@[^\\s\"'<>\\]\\)\\}]+");

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");

    // Require a field label so dotted Java symbols remain useful evidence.
    private static final Pattern HOST_FIELD = Pattern.compile(
            "(?i)((?<![\\w.-])[\"']?(?:host|hostname|host_id)[\"']?[ \\t]*[:=][ \\t]*[\"']?)[a-z0-9_][a-z0-9_.-]*");

    // Only match terminal private DNS suffixes, never package segments such as jdk.internal.misc.
    private static final Pattern INTERNAL_HOST = Pattern.compile(
            "(?i)(?<![\\w.])[a-z0-9_-][a-z0-9_.-]*\\.(?:internal|local|corp|lan)(?![\\w.])");

    private static final Pattern IPV4 = Pattern.compile(
            "\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\b");

    private static final Pattern IPV6_FULL = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_:])(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}(?![A-Za-z0-9_:])");

    private static final Pattern IPV6_COMPRESSED = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_:])(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?::"
                    + "(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?(?![A-Za-z0-9_:])");

    private static final String REDACTED_PLACEHOLDER_TOKEN = "\\[REDACTED_[A-Z_]+\\]";

    private static final String UNIX_ROOTS =
            "(?:home|Users|root|var|opt|srv|data|app|etc|tmp|mnt|usr|proc|run|lib|lib64|bin|sbin|"
                    + "media|Volumes|Library|Applications|private|workspace|workspaces|projects|"
                    + "builds|code|deploy|releases|storage|logs|config|secrets|certs|keys|shared|"
                    + "nfs|efs|exports|captures|backups)";

    private static final String PATH_TAIL_ATOM =
            "(?:" + REDACTED_PLACEHOLDER_TOKEN
                    + "|\\([^)\\s\"'<>]*\\)"
                    + "|\\[[^\\]\\s\"'<>]*\\]"
                    + "|\\{[^}\\s\"'<>]*\\}"
                    + "|,(?=[^\\s\"'<>\\]\\)\\};]+[/\\\\])"
                    + "|\\\\ "
                    + "|[^\\s\"'<>\\]\\)\\};,])";

    private static final Pattern QUOTED_REL_PATH_DQ = Pattern.compile(
            "\"((?:~[A-Za-z0-9._-]*|\\.\\.?)[/\\\\][^\"\\r\\n]+)\"");

    private static final Pattern QUOTED_REL_PATH_SQ = Pattern.compile(
            "'((?:~[A-Za-z0-9._-]*|\\.\\.?)[/\\\\][^'\\r\\n]+)'");

    private static final Pattern RELATIVE_PATH = Pattern.compile(
            "(?<![\\p{L}\\p{N}_./\\\\])(?:~[A-Za-z0-9._-]*|\\.\\.?)[/\\\\]"
                    + PATH_TAIL_ATOM + "+[/\\\\]" + PATH_TAIL_ATOM + "+");

    private static final Pattern QUOTED_UNIX_PATH_DQ = Pattern.compile(
            "\"(/(?:" + UNIX_ROOTS + "/[^\"\\r\\n]+|(?:[^/\"\\r\\n\\s]+/){2,}[^\"\\r\\n]+))\"");

    private static final Pattern QUOTED_UNIX_PATH_SQ = Pattern.compile(
            "'(/(?:" + UNIX_ROOTS + "/[^'\\r\\n]+|(?:[^/'\\r\\n\\s]+/){2,}[^'\\r\\n]+))'");

    private static final Pattern QUOTED_WIN_PATH_DQ = Pattern.compile(
            "\"((?:[A-Za-z]:[\\\\/]|\\\\\\\\[^\\s\\\\/\"'\\r\\n]+[\\\\/])[^\"\\r\\n]+)\"");

    private static final Pattern QUOTED_WIN_PATH_SQ = Pattern.compile(
            "'((?:[A-Za-z]:[\\\\/]|\\\\\\\\[^\\s\\\\/\"'\\r\\n]+[\\\\/])[^'\\r\\n]+)'");

    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?<![\\p{L}\\p{N}_./])/(?:"
                    + UNIX_ROOTS + "/" + PATH_TAIL_ATOM + "+"
                    + "|(?:[\\p{L}\\p{N}._@+~$%#!^=&:-]+/){2,}" + PATH_TAIL_ATOM + "+)");

    private static final Pattern WIN_PATH = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(?:[A-Za-z]:[\\\\/]|\\\\\\\\[^\\s\\\\/\"'<>\\]\\)\\};,]+[\\\\/])"
                    + PATH_TAIL_ATOM + "+");

    private static final Pattern HEAP_DUMP_PATH = Pattern.compile(
            "(-XX:HeapDumpPath=)(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s)]+)");

    // Quoted & escaped-quoted structured secret key-value pairs (JSON / escaped JSON / YAML / logfmt).
    // Consumes the entire quoted/escaped-quoted value (including embedded composite auth or escaped quotes)
    // so no half-replaced fragments remain and surrounding quote delimiters stay balanced.
    private static final Pattern ESCAPED_JSON_SECRET_KV = Pattern.compile(
            "(?i)(\\\\\"[A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*\\\\\"\\s*[:=]\\s*)\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"");

    private static final Pattern DOUBLE_QUOTED_SECRET_KV = Pattern.compile(
            "(?i)(\"[A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*\"\\s*[:=]\\s*)\"(?:\\\\.|[^\"\\\\])*\"");

    private static final Pattern SINGLE_QUOTED_SECRET_KV = Pattern.compile(
            "(?i)('[A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*'\\s*[:=]\\s*)'(?:\\\\.|[^'\\\\])*'");

    private static final String REDACTED_PLACEHOLDER = "\\[REDACTED_[A-Z_]+\\]";

    private static final Pattern QUOTED_KEY_UNQUOTED_VAL_SECRET_KV = Pattern.compile(
            "(?i)((?:\\\\\"|\"|')[A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*(?:\\\\\"|\"|')\\s*[:=]\\s*)"
                    + "(?:(?:Bearer|Basic|Digest|OAuth|ApiKey|Api-Key|Token|AWS4-HMAC-SHA256)\\s+)?"
                    + "(?:" + REDACTED_PLACEHOLDER + "|[^\\s,;\"'\\\\\\]\\)&\\}]+)");

    // Composite header introducers for deterministic finite-grammar scanning with fail-closed fallback.
    private static final Pattern COOKIE_HEADER_INTRO = Pattern.compile(
            "(?i)\\b(Set-Cookie|Cookie)([ \\t]*[=:][ \\t]*)");

    private static final Pattern COMPOSITE_AUTH_INTRO = Pattern.compile(
            "(?i)\\b(Digest|OAuth|AWS4-HMAC-SHA256)([ \\t]+)");

    private static final Pattern PLACEHOLDER_PREFIX = Pattern.compile(
            "^\\[REDACTED_[A-Z_]+\\]");

    private static final Set<String> KNOWN_COOKIE_FLAGS = Set.of(
            "httponly", "secure", "partitioned");

    private static final Pattern AUTH_SCHEME_VALUE = Pattern.compile(
            "(?i)\\b(Bearer|ApiKey|Api-Key|AWS4-HMAC-SHA256)\\s+(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;\"'\\\\\\]\\)\\}]+)"
                    + "|\\b(Basic|Token)\\s+(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[A-Za-z0-9._+/=:-]{8,})");

    // Unquoted compound secret/credential/signature key-value pairs (supporting placeholder, escaped-quoted, quoted, or unquoted values)
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b((?<=[?&])bearer|[A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*)\\s*([=:])\\s*"
                    + "(?:(?:Bearer|Basic|Digest|OAuth|ApiKey|Api-Key|Token|AWS4-HMAC-SHA256)\\s+)?"
                    + "(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\r\\n]|[^\"\\\\\\r\\n])*\\\\\"|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|'(?:\\\\.|[^'\\\\\\r\\n])*'|[^\\s,;\"'\\\\\\]\\)&\\}]+)");

    private static final Pattern JWT_PATTERN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{6,}\\.eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\b");

    private static final Pattern KNOWN_TOKEN_PREFIX = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{10,}\\b"
                    + "|\\bgithub_pat_[A-Za-z0-9_]{22,}\\b"
                    + "|\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"
                    + "|\\b(?:sk|rk|pk)_(?:live|test)_[A-Za-z0-9]{10,}\\b"
                    + "|\\bsk-[A-Za-z0-9_-]{12,}\\b"
                    + "|\\bglpat-[A-Za-z0-9_-]{12,}\\b"
                    + "|\\bxox[bpas]-[A-Za-z0-9-]{10,}\\b"
                    + "|\\bAIza[0-9A-Za-z_-]{20,}\\b"
                    + "|\\bya29\\.[0-9A-Za-z_-]{16,}\\b"
                    + "|\\bnpm_[A-Za-z0-9]{12,}\\b");

    private Redactor() {}

    public static String redact(String input, boolean enabled) {
        if (!enabled || input == null || input.isEmpty()) {
            return input;
        }
        String out = PEM_BLOCK.matcher(input).replaceAll("[REDACTED_SECRET]");
        // 1. Quoted/escaped structured secret key-values and composite multi-parameter auth/cookie headers
        //    MUST run before atomic URL/email/JWT/token matchers so inner placeholders (containing ']')
        //    never split an outer composite field or leave half-replaced fragments behind.
        out = ESCAPED_JSON_SECRET_KV.matcher(out).replaceAll("$1\\\\\"[REDACTED_SECRET]\\\\\"");
        out = DOUBLE_QUOTED_SECRET_KV.matcher(out).replaceAll("$1\"[REDACTED_SECRET]\"");
        out = SINGLE_QUOTED_SECRET_KV.matcher(out).replaceAll("$1'[REDACTED_SECRET]'");
        out = QUOTED_KEY_UNQUOTED_VAL_SECRET_KV.matcher(out).replaceAll("$1[REDACTED_SECRET]");
        out = redactCompositeCookieHeaders(out);
        out = redactCompositeAuthHeaders(out);
        // 2. Full URLs, file URIs, and userinfo URIs before unquoted SECRET_KV so query-string secrets do not split URLs.
        out = URL_PATTERN.matcher(out).replaceAll("[REDACTED_URL]");
        out = FILE_URI_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = USERINFO_URI.matcher(out).replaceAll("//[REDACTED_URL]");
        // 3. Unquoted secret key-values and standalone auth schemes (placeholder-safe so chained rules never leave ']').
        out = SECRET_KV.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        out = AUTH_SCHEME_VALUE.matcher(out).replaceAll(m -> {
            String scheme = m.group(1) != null ? m.group(1) : m.group(2);
            return scheme + " [REDACTED_SECRET]";
        });
        // 4. Paths before email/IP/token matchers so inner emails, IPs, or tokens never fragment trailing path components.
        out = HEAP_DUMP_PATH.matcher(out).replaceAll("$1[REDACTED_PATH]");
        out = QUOTED_UNIX_PATH_DQ.matcher(out).replaceAll("\"[REDACTED_PATH]\"");
        out = QUOTED_UNIX_PATH_SQ.matcher(out).replaceAll("'[REDACTED_PATH]'");
        out = QUOTED_WIN_PATH_DQ.matcher(out).replaceAll("\"[REDACTED_PATH]\"");
        out = QUOTED_WIN_PATH_SQ.matcher(out).replaceAll("'[REDACTED_PATH]'");
        out = QUOTED_REL_PATH_DQ.matcher(out).replaceAll("\"[REDACTED_PATH]\"");
        out = QUOTED_REL_PATH_SQ.matcher(out).replaceAll("'[REDACTED_PATH]'");
        out = RELATIVE_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = UNIX_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = WIN_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        // 5. Remaining standalone emails, JWTs, known token prefixes, IPs, and hosts.
        out = EMAIL_PATTERN.matcher(out).replaceAll("[REDACTED_EMAIL]");
        out = JWT_PATTERN.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = KNOWN_TOKEN_PREFIX.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = IPV4.matcher(out).replaceAll("[REDACTED_IP]");
        out = IPV6_COMPRESSED.matcher(out).replaceAll("[REDACTED_IP]");
        out = IPV6_FULL.matcher(out).replaceAll("[REDACTED_IP]");
        out = HOST_FIELD.matcher(out).replaceAll("$1[REDACTED_HOST]");
        out = INTERNAL_HOST.matcher(out).replaceAll("[REDACTED_HOST]");
        return out;
    }

    public static List<String> redactList(List<String> items, boolean enabled) {
        if (items == null) {
            return List.of();
        }
        if (!enabled) {
            return items;
        }
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            out.add(redact(item, true));
        }
        return out;
    }

    /**
     * Deterministic scanner for Cookie / Set-Cookie composite headers.
     * Parses RFC 6265 / RFC 9110 legal members cleanly while falling back conservatively
     * to the nearest safe structural boundary when a composite header cannot be fully parsed.
     */
    private static String redactCompositeCookieHeaders(String input) {
        Matcher m = COOKIE_HEADER_INTRO.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int cursor = 0;
        int searchPos = 0;
        while (m.find(searchPos)) {
            int matchStart = m.start();
            int valStart = m.end();
            if (valStart >= input.length() || isSafeBoundary(input.charAt(valStart))) {
                searchPos = valStart;
                continue;
            }
            int valEnd = scanCookieValue(input, valStart);
            if (valEnd <= valStart) {
                searchPos = valStart;
                continue;
            }
            sb.append(input, cursor, matchStart);
            sb.append(m.group(1)).append(m.group(2).trim()).append("[REDACTED_SECRET]");
            cursor = valEnd;
            searchPos = valEnd;
        }
        if (cursor == 0) {
            return input;
        }
        sb.append(input, cursor, input.length());
        return sb.toString();
    }

    private static int scanCookieValue(String s, int start) {
        int n = s.length();
        int p = start;
        // Already-redacted placeholder is preserved cleanly without fail-closed over-consumption.
        int placeholderEnd = matchPlaceholder(s, p);
        if (placeholderEnd > p) {
            int afterWs = skipHorizontalWs(s, placeholderEnd);
            if (afterWs >= n || s.charAt(afterWs) != ';') {
                return placeholderEnd;
            }
            p = afterWs + 1;
            p = skipHorizontalWs(s, p);
        }

        int lastValidEnd = start;
        boolean parsedAny = (placeholderEnd > start);
        while (p < n) {
            int memberEnd = parseCookieMember(s, p);
            if (memberEnd < 0) {
                // Malformed or unparseable member (e.g., unclosed quote, illegal name, unknown bare token after ';'):
                // conservatively redact to the nearest safe structural boundary rather than partially redacting.
                return scanFailClosedBoundary(s, p);
            }
            lastValidEnd = memberEnd;
            parsedAny = true;
            int afterWs = skipHorizontalWs(s, memberEnd);
            if (afterWs < n && s.charAt(afterWs) == ';') {
                p = skipHorizontalWs(s, afterWs + 1);
                if (p >= n || isSafeBoundary(s.charAt(p))) {
                    // Trailing semicolon right before a clean structural boundary.
                    return afterWs + 1;
                }
                continue;
            }
            // Clean boundary: next token is adjacent normal content (e.g. "health=nominal", "| ...", "]", EOL).
            return lastValidEnd;
        }
        return parsedAny ? lastValidEnd : start;
    }

    /**
     * Parses one legal Cookie / Set-Cookie member at {@code pos}.
     * Returns end index on valid member, or {@code -1} if malformed (triggering conservative fail-closed).
     */
    private static int parseCookieMember(String s, int pos) {
        int n = s.length();
        if (pos >= n || isSafeBoundary(s.charAt(pos))) {
            return -1;
        }
        int nameEnd = pos;
        while (nameEnd < n && isRfcTokenChar(s.charAt(nameEnd))) {
            nameEnd++;
        }
        if (nameEnd == pos) {
            return -1;
        }
        String name = s.substring(pos, nameEnd);
        int afterNameWs = skipHorizontalWs(s, nameEnd);

        // Known valueless Set-Cookie attributes (HttpOnly, Secure, Partitioned).
        if (afterNameWs >= n || s.charAt(afterNameWs) != '=') {
            if (KNOWN_COOKIE_FLAGS.contains(name.toLowerCase(Locale.ROOT))) {
                if (afterNameWs >= n || isCookieValueTerminator(s.charAt(afterNameWs))) {
                    return nameEnd;
                }
            }
            return -1;
        }

        int valStart = skipHorizontalWs(s, afterNameWs + 1);
        // Special-case Expires=<HTTP-date> which legitimately contains spaces and commas.
        if (name.equalsIgnoreCase("Expires")) {
            int p = valStart;
            while (p < n) {
                char c = s.charAt(p);
                if (c == ';' || c == '"' || isSafeBoundary(c)) {
                    break;
                }
                p++;
            }
            int trimmed = trimTrailingHorizontalWs(s, valStart, p);
            return trimmed > valStart ? trimmed : -1;
        }

        // Empty value before ';' or clean boundary (e.g. "a=; b=2").
        if (valStart >= n || s.charAt(valStart) == ';' || isSafeBoundary(s.charAt(valStart))) {
            return valStart;
        }

        // Quoted, escaped-quoted, or single-quoted cookie value.
        int quotedEnd = parseQuotedValue(s, valStart);
        if (quotedEnd == -2) {
            // Quote started but was unclosed or malformed.
            return -1;
        }
        if (quotedEnd > valStart) {
            // Must be followed by a valid delimiter (whitespace, ';', safe boundary, or EOF).
            if (quotedEnd < n && !isCookieValueTerminator(s.charAt(quotedEnd))) {
                return -1;
            }
            return quotedEnd;
        }

        // Unquoted cookie value: non-whitespace, non-delimiter, non-quote run.
        int p = valStart;
        while (p < n) {
            char c = s.charAt(p);
            if (c == ';' || c == '"' || c == '\'' || isHorizontalWs(c) || isSafeBoundary(c)) {
                break;
            }
            p++;
        }
        // If unquoted value immediately ran into a quote (e.g. foo=bar"baz), treat as malformed -> fail-closed.
        if (p < n && (s.charAt(p) == '"' || s.charAt(p) == '\'')) {
            return -1;
        }
        return p > valStart ? p : -1;
    }

    /**
     * Deterministic scanner for composite multi-parameter auth headers (Digest, OAuth, AWS4-HMAC-SHA256).
     * Parses RFC 9110 / RFC 5987 {@code token=value} parameters cleanly while falling back conservatively
     * to the nearest safe structural boundary when malformed or unclosed.
     */
    private static String redactCompositeAuthHeaders(String input) {
        Matcher m = COMPOSITE_AUTH_INTRO.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int cursor = 0;
        int searchPos = 0;
        while (m.find(searchPos)) {
            int matchStart = m.start();
            int valStart = m.end();
            if (valStart >= input.length() || isSafeBoundary(input.charAt(valStart))) {
                searchPos = valStart;
                continue;
            }
            String scheme = m.group(1);
            if (!looksLikeCompositeAuthStart(input, valStart, scheme)) {
                searchPos = valStart;
                continue;
            }
            int valEnd = scanCompositeAuthParams(input, valStart);
            if (valEnd <= valStart) {
                searchPos = valStart;
                continue;
            }
            sb.append(input, cursor, matchStart);
            sb.append(scheme).append(" [REDACTED_SECRET]");
            cursor = valEnd;
            searchPos = valEnd;
        }
        if (cursor == 0) {
            return input;
        }
        sb.append(input, cursor, input.length());
        return sb.toString();
    }

    private static boolean looksLikeCompositeAuthStart(String s, int pos, String scheme) {
        int n = s.length();
        if (pos >= n || isSafeBoundary(s.charAt(pos))) {
            return false;
        }
        // Avoid matching prose like "Digest calculation failed" or "OAuth flow started":
        // require first token to be "<rfcToken>=" (or a quote/placeholder for AWS4).
        int p = pos;
        while (p < n && isRfcTokenChar(s.charAt(p))) {
            p++;
        }
        if (p > pos) {
            int afterWs = skipHorizontalWs(s, p);
            if (afterWs < n && s.charAt(afterWs) == '=') {
                return true;
            }
        }
        char first = s.charAt(pos);
        if (first == '"' || first == '\'' || (first == '\\' && pos + 1 < n && s.charAt(pos + 1) == '"')) {
            return true;
        }
        return scheme.equalsIgnoreCase("AWS4-HMAC-SHA256");
    }

    private static int scanCompositeAuthParams(String s, int start) {
        int n = s.length();
        int p = start;
        int lastValidEnd = start;
        boolean parsedAny = false;
        while (p < n) {
            int paramEnd = parseAuthParam(s, p);
            if (paramEnd < 0) {
                return scanFailClosedBoundary(s, p);
            }
            lastValidEnd = paramEnd;
            parsedAny = true;
            int afterWs = skipHorizontalWs(s, paramEnd);
            if (afterWs < n && s.charAt(afterWs) == ',') {
                p = skipHorizontalWs(s, afterWs + 1);
                if (p >= n || isSafeBoundary(s.charAt(p))) {
                    return afterWs + 1;
                }
                continue;
            }
            if (afterWs < n && s.charAt(afterWs) == ';') {
                int nextPos = skipHorizontalWs(s, afterWs + 1);
                if (nextPos >= n || isSafeBoundary(s.charAt(nextPos))) {
                    return afterWs + 1;
                }
                if (looksLikeKeyEquals(s, nextPos)) {
                    p = nextPos;
                    continue;
                }
                // Malformed or unparseable member after ';' -> fail-closed rather than partial redaction.
                return scanFailClosedBoundary(s, afterWs);
            }
            return lastValidEnd;
        }
        return parsedAny ? lastValidEnd : start;
    }

    private static int parseAuthParam(String s, int pos) {
        int n = s.length();
        if (pos >= n || isSafeBoundary(s.charAt(pos))) {
            return -1;
        }
        int nameEnd = pos;
        while (nameEnd < n && isRfcTokenChar(s.charAt(nameEnd))) {
            nameEnd++;
        }
        if (nameEnd == pos) {
            return -1;
        }
        int afterNameWs = skipHorizontalWs(s, nameEnd);
        if (afterNameWs >= n || s.charAt(afterNameWs) != '=') {
            return -1;
        }
        int valStart = skipHorizontalWs(s, afterNameWs + 1);
        if (valStart >= n || s.charAt(valStart) == ',' || s.charAt(valStart) == ';' || isSafeBoundary(s.charAt(valStart))) {
            // Empty auth parameter value before delimiter or clean boundary (e.g. "nonce=, response=...").
            return valStart;
        }
        int placeholderEnd = matchPlaceholder(s, valStart);
        if (placeholderEnd > valStart) {
            return placeholderEnd;
        }
        int quotedEnd = parseQuotedValue(s, valStart);
        if (quotedEnd == -2) {
            return -1;
        }
        if (quotedEnd > valStart) {
            if (quotedEnd < n && !isAuthValueTerminator(s.charAt(quotedEnd))) {
                return -1;
            }
            return quotedEnd;
        }
        int p = valStart;
        while (p < n) {
            char c = s.charAt(p);
            if (c == ',' || c == '"' || c == '\'' || isHorizontalWs(c) || isSafeBoundary(c)) {
                break;
            }
            if (c == ';') {
                // Distinguish internal semicolon list (e.g. SignedHeaders=host;x-amz-date, no space & no '=' in next item)
                // from a ';'-separated next parameter (e.g. realm=api;nonce=... or realm=api; ...).
                int nextAfterSemi = skipHorizontalWs(s, p + 1);
                if (p + 1 < n && isHorizontalWs(s.charAt(p + 1))) {
                    break;
                }
                if (nextAfterSemi >= n || isSafeBoundary(s.charAt(nextAfterSemi)) || looksLikeKeyEquals(s, nextAfterSemi)) {
                    break;
                }
            }
            p++;
        }
        if (p < n && (s.charAt(p) == '"' || s.charAt(p) == '\'')) {
            return -1;
        }
        return p > valStart ? p : -1;
    }

    private static boolean looksLikeKeyEquals(String s, int pos) {
        int n = s.length();
        int p = pos;
        while (p < n && isRfcTokenChar(s.charAt(p))) {
            p++;
        }
        if (p == pos) {
            return false;
        }
        int afterWs = skipHorizontalWs(s, p);
        return afterWs < n && s.charAt(afterWs) == '=';
    }

    /**
     * Parses an escaped double-quoted ({@code \"...\"}), double-quoted ({@code "..."}),
     * or single-quoted ({@code '...'}) value on a single line.
     * Returns {@code -1} if {@code pos} does not start with a quote, {@code -2} if a quote
     * was opened but never closed before EOL/EOF, or end index (exclusive) on valid close.
     */
    private static int parseQuotedValue(String s, int pos) {
        int n = s.length();
        if (pos >= n) {
            return -1;
        }
        // Escaped double-quoted: \"...\"
        if (s.charAt(pos) == '\\' && pos + 1 < n && s.charAt(pos + 1) == '"') {
            int p = pos + 2;
            while (p < n) {
                char c = s.charAt(p);
                if (c == '\r' || c == '\n') {
                    return -2;
                }
                if (c == '\\') {
                    if (p + 1 < n && s.charAt(p + 1) == '"') {
                        return p + 2;
                    }
                    if (p + 2 < n && s.charAt(p + 1) == '\\' && s.charAt(p + 2) == '"') {
                        p += 3;
                        continue;
                    }
                    if (p + 1 < n) {
                        p += 2;
                        continue;
                    }
                    return -2;
                }
                if (c == '"') {
                    // Unescaped quote inside escaped-quoted literal -> malformed.
                    return -2;
                }
                p++;
            }
            return -2;
        }
        char quote = s.charAt(pos);
        if (quote != '"' && quote != '\'') {
            return -1;
        }
        int p = pos + 1;
        while (p < n) {
            char c = s.charAt(p);
            if (c == '\r' || c == '\n') {
                return -2;
            }
            if (c == '\\') {
                if (p + 1 < n && s.charAt(p + 1) != '\r' && s.charAt(p + 1) != '\n') {
                    p += 2;
                    continue;
                }
                return -2;
            }
            if (c == quote) {
                return p + 1;
            }
            p++;
        }
        return -2;
    }

    private static int scanFailClosedBoundary(String s, int pos) {
        int n = s.length();
        int p = pos;
        while (p < n && !isSafeBoundary(s.charAt(p))) {
            p++;
        }
        return trimTrailingHorizontalWs(s, pos, p);
    }

    private static int matchPlaceholder(String s, int pos) {
        if (pos >= s.length() || s.charAt(pos) != '[') {
            return -1;
        }
        Matcher m = PLACEHOLDER_PREFIX.matcher(s.substring(pos));
        return m.find() ? pos + m.end() : -1;
    }

    private static boolean isRfcTokenChar(char c) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
            return true;
        }
        // RFC 9110 tchar subset (intentionally excludes '\'' and '|' which serve as log delimiters).
        return c == '!' || c == '#' || c == '$' || c == '%' || c == '&'
                || c == '*' || c == '+' || c == '-' || c == '.' || c == '^'
                || c == '_' || c == '`' || c == '~';
    }

    private static boolean isSafeBoundary(char c) {
        return c == '\r' || c == '\n' || c == '|' || c == ']' || c == ')' || c == '}';
    }

    private static boolean isHorizontalWs(char c) {
        return c == ' ' || c == '\t';
    }

    private static boolean isCookieValueTerminator(char c) {
        return c == ';' || isHorizontalWs(c) || isSafeBoundary(c);
    }

    private static boolean isAuthValueTerminator(char c) {
        return c == ',' || c == ';' || isHorizontalWs(c) || isSafeBoundary(c);
    }

    private static int skipHorizontalWs(String s, int pos) {
        int n = s.length();
        while (pos < n && isHorizontalWs(s.charAt(pos))) {
            pos++;
        }
        return pos;
    }

    private static int trimTrailingHorizontalWs(String s, int start, int end) {
        while (end > start && isHorizontalWs(s.charAt(end - 1))) {
            end--;
        }
        return end;
    }
}
