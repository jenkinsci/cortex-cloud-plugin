package org.jenkinsci.plugins.cortexcloud.shared;

import java.util.Locale;

/**
 * Filters values that are rendered as anchor {@code href}s. Only absolute
 * {@code http://} and {@code https://} URLs are allowed, which blocks
 * {@code javascript:}, {@code data:} and similar schemes coming from CLI output.
 */
public final class SafeUrl {

    private SafeUrl() {
        // utility
    }

    /** @return the trimmed URL when it is http(s), otherwise {@code null}. */
    public static String httpOrNull(String url) {
        if (url == null) {
            return null;
        }
        String u = url.trim();
        String lower = u.toLowerCase(Locale.ROOT);
        if ((lower.startsWith("https://") && u.length() > 8) || (lower.startsWith("http://") && u.length() > 7)) {
            // Reject whitespace (including U+2028/U+2029), control and invisible
            // format characters (zero-width, bidi overrides) inside the URL.
            for (int i = 0; i < u.length(); i++) {
                char c = u.charAt(i);
                if (c <= 0x20
                        || Character.isISOControl(c)
                        || Character.isWhitespace(c)
                        || Character.isSpaceChar(c)
                        || Character.getType(c) == Character.FORMAT) {
                    return null;
                }
            }
            return u;
        }
        return null;
    }

    /** @return the trimmed URL when it is http(s), otherwise {@code ""}. */
    public static String httpOrEmpty(String url) {
        String u = httpOrNull(url);
        return u == null ? "" : u;
    }

    /** @return true when the value is a safe http(s) URL. */
    public static boolean isHttp(String url) {
        return httpOrNull(url) != null;
    }
}
