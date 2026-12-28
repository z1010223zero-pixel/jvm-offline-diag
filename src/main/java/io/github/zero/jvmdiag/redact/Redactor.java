package io.github.zero.jvmdiag.redact;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Deterministic redactor for all exported diagnostic fields (DOT-005 / Issue #1).
 * Masks URLs, userinfo connection strings, emails, IPv4/IPv6 (full and compressed),
 * Unix/Windows paths, PEM blocks, authentication headers/schemes (Bearer, Basic, Digest,
 * ApiKey, Token, Cookie/Set-Cookie, X-Api-Key/X-Auth-Token), secret key-values,
 * and common token prefixes while preserving Java class/method names, timestamps,
 * line numbers, lock IDs (0x...), and tid/nid identifiers.
 */
public final class Redactor {

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|jdbc:[a-z0-9:]+|redis|rediss|amqp|amqps|mongodb(?:\\+srv)?|mysql|postgresql|postgres|ftp|sftp|ssh|ws|wss)://[^\\s\"'<>\\]\\)]+");

    private static final Pattern USERINFO_URI = Pattern.compile(
            "(?i)//[^\\s/@:\"'<>]+:[^\\s/@\"'<>]+@[^\\s\"'<>\\]\\)]+");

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
            "(?:[A-Za-z]:\\\\(?:Users|ProgramData|AppData|Windows|Temp)\\\\[^\\s\"'<>]+)");

    private static final Pattern DIGEST_AUTH = Pattern.compile(
            "(?i)\\bDigest\\s+(?:username|realm|nonce|uri|response)=[^\\s\"'\\]\\)]+(?:,\\s*[a-z_]+=[^\\s,;\"'\\]\\)]+)*");

    private static final Pattern AUTH_SCHEME_VALUE = Pattern.compile(
            "(?i)\\b(Bearer|ApiKey|Api-Key|AWS4-HMAC-SHA256)\\s+([^\\s,;\"'\\]\\)]+)"
                    + "|\\b(Basic|Token)\\s+([A-Za-z0-9._+/=-]{8,})");

    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|client_secret|token|access_token|refresh_token|id_token|auth_token|apikey|api_key|api-key|x-api-key|x-auth-token|x-access-token|access_key|private_key|authorization|cookie|set-cookie|jsessionid|sessionid|session_id)\\s*([=:])\\s*(?:(?:Bearer|Basic|Digest|ApiKey|Api-Key|Token)\\s+)?([^\\s,;\"'\\]\\)]+)");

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
        out = URL_PATTERN.matcher(out).replaceAll("[REDACTED_URL]");
        out = USERINFO_URI.matcher(out).replaceAll("//[REDACTED_URL]");
        out = EMAIL_PATTERN.matcher(out).replaceAll("[REDACTED_EMAIL]");
        out = JWT_PATTERN.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = KNOWN_TOKEN_PREFIX.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = DIGEST_AUTH.matcher(out).replaceAll("Digest [REDACTED_SECRET]");
        out = SECRET_KV.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        out = AUTH_SCHEME_VALUE.matcher(out).replaceAll(m -> {
            String scheme = m.group(1) != null ? m.group(1) : m.group(3);
            return scheme + " [REDACTED_SECRET]";
        });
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
