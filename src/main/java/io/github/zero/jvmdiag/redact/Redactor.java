package io.github.zero.jvmdiag.redact;

import java.util.regex.Pattern;

/**
 * Deterministic redactor for offline diagnostic excerpts.
 * Masks IPs, absolute path prefixes, and common secret/token key-values while preserving
 * Java package/class/method names, source line numbers, lock IDs, and nid/tid values.
 */
public final class Redactor {

    private static final Pattern IPV4 = Pattern.compile(
            "\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\b");

    private static final Pattern UNIX_HOME_PATH = Pattern.compile(
            "(?:/(?:home|Users|root|var|opt|srv|data|app)/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)");

    private static final Pattern WIN_USER_PATH = Pattern.compile(
            "(?:[A-Za-z]:\\\\(?:Users|ProgramData|AppData)\\\\[^\\s\"'<>]+)");

    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)\\b(password|passwd|secret|token|apikey|api_key|authorization)\\s*([=:])\\s*([^\\s,;\"']+)");

    private Redactor() {}

    public static String redact(String input, boolean enabled) {
        if (!enabled || input == null || input.isEmpty()) {
            return input;
        }
        String out = IPV4.matcher(input).replaceAll("[REDACTED_IP]");
        out = UNIX_HOME_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = WIN_USER_PATH.matcher(out).replaceAll("[REDACTED_PATH]");
        out = SECRET_KV.matcher(out).replaceAll("$1$2[REDACTED_SECRET]");
        return out;
    }
}
