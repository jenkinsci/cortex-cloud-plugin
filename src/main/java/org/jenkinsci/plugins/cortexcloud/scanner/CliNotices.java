package org.jenkinsci.plugins.cortexcloud.scanner;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Picks the CLI's notice and warning lines out of its stdout, so they are shown
 * even when full output is hidden (non-debug, successful scan). For example
 * cortexcli v0.101.0 prints "The SCA scanner requires Node.js (version 22 or
 * newer)" and skips SCA when Node.js 22+ is not on the agent's PATH.
 */
public final class CliNotices {

    /** Wording printed by cortexcli v0.101.0 when SCA is skipped. */
    static final String SCA_NODE_MARKER = "the sca scanner requires node.js";

    /** Console warning printed by the plugin when SCA was skipped. */
    public static final String SCA_SKIPPED_WARNING = "WARNING: SCA was skipped because Node.js 22+ was "
            + "not found on the agent. Add Node.js 22+ to PATH (for example with withEnv or the NodeJS plugin).";

    /** Banner text for the results page. */
    public static final String SCA_SKIPPED_NOTICE = "SCA skipped: Node.js 22+ not found on the agent";

    private static final String[] KEYWORDS = {"requires", "skipp", "warning", "notice", "not installed", "helm"};

    private static final int MAX_LINES = 20;
    private static final int MAX_LINE_LENGTH = 300;

    private CliNotices() {
        // utility
    }

    /** @return distinct notice lines (ANSI codes, emoji and bullets stripped), at most 20. */
    public static List<String> noticeLines(String stdout) {
        Set<String> out = new LinkedHashSet<>();
        if (stdout == null || stdout.isEmpty()) {
            return new ArrayList<>(out);
        }
        for (String raw : stdout.split("\\r?\\n")) {
            String line = clean(raw);
            if (line.isEmpty()) {
                continue;
            }
            String lower = line.toLowerCase(Locale.ROOT);
            for (String k : KEYWORDS) {
                if (lower.contains(k)) {
                    out.add(line.length() > MAX_LINE_LENGTH ? line.substring(0, MAX_LINE_LENGTH - 3) + "..." : line);
                    break;
                }
            }
            if (out.size() >= MAX_LINES) {
                break;
            }
        }
        return new ArrayList<>(out);
    }

    /** @return true when the CLI reported that SCA needs Node.js 22+ (and skipped it). */
    public static boolean isScaSkippedForNode(String stdout) {
        return stdout != null && clean(stdout).toLowerCase(Locale.ROOT).contains(SCA_NODE_MARKER);
    }

    /** Removes ANSI escapes and leading non-text symbols (emoji, bullets, arrows). */
    static String clean(String s) {
        String t = s.replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "");
        int i = 0;
        while (i < t.length()) {
            int cp = t.codePointAt(i);
            if (Character.isLetterOrDigit(cp) || cp == '[' || cp == '(' || cp == '\'' || cp == '"') {
                break;
            }
            i += Character.charCount(cp);
        }
        return t.substring(i).trim();
    }
}
