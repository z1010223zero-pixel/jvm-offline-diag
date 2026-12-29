package io.github.zero.jvmdiag.redact;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Deterministic redactor for all exported diagnostic fields (DOT-005 / Issue #1).
 * Masks URLs, userinfo connection strings, emails, IPv4/IPv6 (full and compressed),
 * Unix/Windows paths, PEM blocks (full or truncated), quoted/escaped-quoted structured
 * secret key-values (JSON/YAML/logfmt), composite authentication headers (Bearer, Basic,
 * Digest, OAuth, AWS4-HMAC-SHA256, ApiKey, Token, multi-value Cookie/Set-Cookie,
 * X-Api-Key/X-Auth-Token), unquoted compound secret key-values (including escaped quotes),
 * query-string secrets, and common token prefixes while preserving Java class/method names,
 * timestamps, line numbers, lock IDs (0x...), and tid/nid identifiers.
 */
public final class Redactor {

    private static final String SECRET_KEY_KEYWORDS =
            "(?:password|passwd|pwd|secret|token|apikey|api_key|api-key|access_key|private_key|"
                    + "signing_?key|authorization|signature|credential|session_?id|jsessionid|csrf|"
                    + "set[-_]cookie|cookie)";

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|$)");

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|jdbc:[a-z0-9:]+|redis|rediss|amqp|amqps|mongodb(?:\\+srv)?|mysql|postgresql|postgres|ftp|sftp|ssh|ws|wss)://[^\\s\"'<>\\]\\)\\}]+");

    private static final Pattern USERINFO_URI = Pattern.compile(
            "(?i)//[^\\s/@:\"'<>]+:[^\\s/@:\"'<>]+@[^\\s\"'<>\\]\\)\\}]+");

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");

    private static final Pattern IPV4 = Pattern.compile(
            "\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\b");

    private static final Pattern IPV6_FULL = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_:])(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}(?![A-Za-z0-9_:])");

    private static final Pattern IPV6_COMPRESSED = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_:])(?:[0-9a-f]{1,4}:){1,6}:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,5}(?![A-Za-z0-9_:])");

    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?:/(?:home|Users|root|var|opt|srv|data|app|etc|tmp|mnt)/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)");

    private static final Pattern WIN_PATH = Pattern.compile(
            "(?:[A-Za-z]:\\\\(?:Users|ProgramData|AppData|Windows|Temp)\\\\[^\\s\"'<>\\}]+)");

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

    // Composite multi-parameter auth headers (Cookie / Set-Cookie / Digest / OAuth / AWS4-HMAC-SHA256).
    // Supports RFC 6265 quoted, single-quoted, escaped-quoted, and unquoted cookie members plus attributes
    // while stopping cleanly before adjacent non-cookie content (whitespace, '|', closing quotes/brackets).
    private static final String COOKIE_QUOTED_OR_PLAIN_VAL =
            "(?:\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\r\\n]|[^\"\\\\\\r\\n])*\\\\\""
                    + "|\"(?:\\\\.|[^\"\\\\\\r\\n])*\""
                    + "|'(?:\\\\.|[^'\\\\\\r\\n])*'"
                    + "|[^;\\s\\r\\n\\]\\)\\}\"'|]+)";

    private static final String COOKIE_MEMBER =
            "(?:Expires\\s*=\\s*[^;\\r\\n\\]\\)\\}\"|]+"
                    + "|[A-Za-z0-9_.-]+\\s*=\\s*(?:" + COOKIE_QUOTED_OR_PLAIN_VAL + ")?"
                    + "|(?:HttpOnly|Secure|Partitioned)\\b)";

    private static final Pattern COMPOSITE_COOKIE_HEADER = Pattern.compile(
            "(?i)\\b(Set-Cookie|Cookie)\\s*([=:])\\s*(?:" + COOKIE_MEMBER + "|[^;\\s\\r\\n\\]\\)\\}\"'|]+)(?:\\s*;\\s*" + COOKIE_MEMBER + ")*");

    private static final Pattern COMPOSITE_AUTH_HEADER = Pattern.compile(
            "(?i)\\b(Digest|OAuth|AWS4-HMAC-SHA256)\\s+(?:[A-Za-z0-9_.-]+\\s*=\\s*(?:\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|" + REDACTED_PLACEHOLDER + "|[^\\s,\\]\\)\\}]+)(?:\\s*[,;]\\s*)?)+");

    private static final Pattern AUTH_SCHEME_VALUE = Pattern.compile(
            "(?i)\\b(Bearer|ApiKey|Api-Key|AWS4-HMAC-SHA256)\\s+(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;\"'\\\\\\]\\)\\}]+)"
                    + "|\\b(Basic|Token)\\s+(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[A-Za-z0-9._+/=:-]{8,})");

    // Unquoted compound secret/credential/signature key-value pairs (supporting placeholder, escaped-quoted, quoted, or unquoted values)
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b([A-Za-z0-9_.-]*" + SECRET_KEY_KEYWORDS + "[A-Za-z0-9_.-]*)\\s*([=:])\\s*"
                    + "(?:(?:Bearer|Basic|Digest|OAuth|ApiKey|Api-Key|Token|AWS4-HMAC-SHA256)\\s+)?"
                    + "(?:" + REDACTED_PLACEHOLDER + "|\\\\\"(?:\\\\\\\\\\\\\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"]|[^\"\\\\])*\\\\\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;\"'\\\\\\]\\)&\\}]+)");

    private static final Pattern JWT_PATTERN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{6,}\\.eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\b");

    private static final Pattern KNOWN_TOKEN_PREFIX = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{10,}\\b"
                    + "|\\bAKIA[0-9A-Z]{16}\\b"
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
        out = COMPOSITE_COOKIE_HEADER.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        out = COMPOSITE_AUTH_HEADER.matcher(out).replaceAll("$1 [REDACTED_SECRET]");
        // 2. Full URLs and userinfo URIs before unquoted SECRET_KV so query-string secrets do not split URLs.
        out = URL_PATTERN.matcher(out).replaceAll("[REDACTED_URL]");
        out = USERINFO_URI.matcher(out).replaceAll("//[REDACTED_URL]");
        // 3. Unquoted secret key-values and standalone auth schemes (placeholder-safe so chained rules never leave ']').
        out = SECRET_KV.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        out = AUTH_SCHEME_VALUE.matcher(out).replaceAll(m -> {
            String scheme = m.group(1) != null ? m.group(1) : m.group(2);
            return scheme + " [REDACTED_SECRET]";
        });
        // 4. Remaining standalone emails, JWTs, and known token prefixes.
        out = EMAIL_PATTERN.matcher(out).replaceAll("[REDACTED_EMAIL]");
        out = JWT_PATTERN.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = KNOWN_TOKEN_PREFIX.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = IPV4.matcher(out).replaceAll("[REDACTED_IP]");
        out = IPV6_COMPRESSED.matcher(out).replaceAll("[REDACTED_IP]");
        out = IPV6_FULL.matcher(out).replaceAll("[REDACTED_IP]");
        out = UNIX_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = WIN_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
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
}
