package io.github.zero.jvmdiag.redact;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Deterministic redactor for all exported diagnostic fields (DOT-005).
 * Masks URLs, emails, IPv4/IPv6 addresses, Unix/Windows paths, secret key-values,
 * and common token prefixes while preserving Java class/method names, line numbers,
 * lock IDs (0x...), and tid/nid identifiers.
 */
public final class Redactor {

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)\\b(?:https?|jdbc:[a-z0-9:]+|redis|rediss|amqp|amqps|mongodb|mysql|postgresql)://[^\\s\"'<>]+");

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");

    private static final Pattern IPV4 = Pattern.compile(
            "\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\b");

    private static final Pattern IPV6 = Pattern.compile(
            "(?i)\\b(?:[0-9a-f]{1,4}:){2,7}[0-9a-f]{1,4}\\b");

    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?:/(?:home|Users|root|var|opt|srv|data|app|etc|tmp|mnt)/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)");

    private static final Pattern WIN_PATH = Pattern.compile(
            "(?:[A-Za-z]:\\\\(?:Users|ProgramData|AppData|Windows|Temp)\\\\[^\\s\"'<>]+)");

    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|token|apikey|api_key|access_key|private_key|authorization)\\s*([=:])\\s*(?:Bearer\\s+)?([^\\s,;\"'\\]\\)]+)");

    private static final Pattern BEARER_TOKEN = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9._\\-+/=]{8,}");

    private static final Pattern JWT_PATTERN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{6,}\\.eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\b");

    private static final Pattern KNOWN_TOKEN_PREFIX = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{10,}\\b|\\bAKIA[0-9A-Z]{16}\\b|\\bsk-[A-Za-z0-9_-]{12,}\\b");

    private Redactor() {}

    public static String redact(String input, boolean enabled) {
        if (!enabled || input == null || input.isEmpty()) {
            return input;
        }
        String out = URL_PATTERN.matcher(input).replaceAll("[REDACTED_URL]");
        out = EMAIL_PATTERN.matcher(out).replaceAll("[REDACTED_EMAIL]");
        out = JWT_PATTERN.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = KNOWN_TOKEN_PREFIX.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = SECRET_KV.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        out = BEARER_TOKEN.matcher(out).replaceAll("Bearer [REDACTED_SECRET]");
        out = IPV4.matcher(out).replaceAll("[REDACTED_IP]");
        out = IPV6.matcher(out).replaceAll("[REDACTED_IP]");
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
