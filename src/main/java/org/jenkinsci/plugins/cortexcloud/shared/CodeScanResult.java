package org.jenkinsci.plugins.cortexcloud.shared;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Parsed {@code cortexcli code scan --output json} report: findings plus the
 * Cortex Cloud console link (present in upload mode only).
 *
 * <p>To keep {@code build.xml} small, at most {@link #MAX_FINDINGS_PER_CATEGORY}
 * findings are stored per category. Counts (per category and per severity) are
 * always exact, so gating and the summary are not affected by the cap.</p>
 */
public class CodeScanResult implements Serializable {
    private static final long serialVersionUID = 2L;

    /** Max findings kept per category. */
    public static final int MAX_FINDINGS_PER_CATEGORY = 1000;

    /** Max length of each finding text field (longer values end in "\u2026"). */
    public static final int MAX_FIELD_LENGTH = 1024;

    private final List<CodeFinding> findings;
    private final String consoleUrl;
    /** Exact totals by {@link CodeCategory} ordinal. Null for builds recorded before the cap. */
    private int[] categoryTotals;
    /** Exact totals by {@link Severity} ordinal (NONE = unknown). Null for older builds. */
    private int[] severityTotals;
    /**
     * Failed-check count from a summary-only report that listed no findings.
     * Non-zero means the CLI reported failures whose details (and severities) are unknown.
     */
    private int unlistedFailed;
    /**
     * Failed-check counts by {@link CodeCategory} ordinal for categories whose
     * blocks listed no findings while other blocks did. Null when there are none.
     */
    private int[] unlistedByCategory;
    /** True when the totals received from the agent were not consistent, so counts are unknown. */
    private boolean totalsInvalid;

    /** All findings are kept (no cap applied). */
    public CodeScanResult(List<CodeFinding> findings, String consoleUrl) {
        this(findings, consoleUrl, Integer.MAX_VALUE);
    }

    /** Keeps at most {@code capPerCategory} findings per category; counts stay exact. */
    public CodeScanResult(List<CodeFinding> findings, String consoleUrl, int capPerCategory) {
        List<CodeFinding> all = findings == null ? Collections.<CodeFinding>emptyList() : findings;
        this.consoleUrl = consoleUrl;
        this.categoryTotals = new int[CodeCategory.values().length];
        this.severityTotals = new int[Severity.values().length];
        this.findings = new ArrayList<>();
        for (CodeFinding f : all) {
            int c = f.getCategory().ordinal();
            categoryTotals[c]++;
            severityTotals[f.getSeverityLevel().ordinal()]++;
            if (categoryTotals[c] <= capPerCategory) {
                this.findings.add(f);
            }
        }
    }

    /** Copy used by {@link #limited()}. */
    private CodeScanResult(List<CodeFinding> findings, String consoleUrl, int[] categoryTotals, int[] severityTotals) {
        this.findings = findings;
        this.consoleUrl = consoleUrl;
        this.categoryTotals = categoryTotals;
        this.severityTotals = severityTotals;
    }

    /**
     * Returns a copy that is safe to store on the controller, whatever the agent
     * sent: at most {@link #MAX_FINDINGS_PER_CATEGORY} findings per category, text
     * fields cut to {@link #MAX_FIELD_LENGTH}, and totals checked. Totals of the
     * wrong length, negative, or lower than the stored findings make the counts
     * unknown ({@link #isCountsUnknown()}).
     */
    public CodeScanResult limited() {
        int[] perCategory = new int[CodeCategory.values().length];
        int[] storedBySeverity = new int[Severity.values().length];
        List<CodeFinding> kept = new ArrayList<>();
        if (findings != null) {
            for (CodeFinding f : findings) {
                if (f == null) {
                    continue;
                }
                int c = f.getCategory().ordinal();
                if (perCategory[c] < MAX_FINDINGS_PER_CATEGORY) {
                    perCategory[c]++;
                    f.truncateFields(MAX_FIELD_LENGTH);
                    storedBySeverity[f.getSeverityLevel().ordinal()]++;
                    kept.add(f);
                }
            }
        }
        boolean valid = validTotals(categoryTotals, perCategory) && validTotals(severityTotals, storedBySeverity);
        if (valid && sum(categoryTotals) != sum(severityTotals)) {
            valid = false;
        }
        String url = consoleUrl == null || consoleUrl.length() > MAX_FIELD_LENGTH ? null : consoleUrl;
        CodeScanResult out = valid
                ? new CodeScanResult(kept, url, categoryTotals.clone(), severityTotals.clone())
                : new CodeScanResult(kept, url, null, null);
        out.totalsInvalid = !valid;
        out.unlistedFailed = Math.max(0, unlistedFailed);
        if (unlistedByCategory != null && unlistedByCategory.length == CodeCategory.values().length) {
            for (int i = 0; i < unlistedByCategory.length; i++) {
                if (unlistedByCategory[i] > 0) {
                    out.markUnlisted(CodeCategory.values()[i], unlistedByCategory[i]);
                }
            }
        } else if (unlistedByCategory != null) {
            out.totalsInvalid = true;
        }
        return out;
    }

    /** @return true when {@code totals} has the expected length, no negative value, and covers {@code stored}. */
    private static boolean validTotals(int[] totals, int[] stored) {
        if (totals == null || totals.length != stored.length) {
            return false;
        }
        for (int i = 0; i < totals.length; i++) {
            if (totals[i] < 0 || totals[i] < stored[i]) {
                return false;
            }
        }
        return true;
    }

    private static long sum(int[] a) {
        long n = 0;
        for (int v : a) {
            n += v;
        }
        return n;
    }

    /**
     * Records that a block of {@code category} reported {@code failed} failures
     * without listing them, so that category's counts are unknown.
     */
    public void markUnlisted(CodeCategory category, int failed) {
        if (failed <= 0) {
            return;
        }
        if (unlistedByCategory == null) {
            unlistedByCategory = new int[CodeCategory.values().length];
        }
        unlistedByCategory[category.ordinal()] += failed;
    }

    public static CodeScanResult empty() {
        return new CodeScanResult(null, null);
    }

    /** A summary-only report with {@code failed} failures but no listed findings. */
    public static CodeScanResult unlisted(int failed) {
        CodeScanResult r = new CodeScanResult(null, null);
        r.unlistedFailed = Math.max(0, failed);
        return r;
    }

    /** Stored (possibly capped) findings. */
    public List<CodeFinding> getFindings() {
        return findings == null ? Collections.<CodeFinding>emptyList() : Collections.unmodifiableList(findings);
    }

    /** Exact number of findings. */
    public int getTotal() {
        if (categoryTotals == null) {
            return getFindings().size();
        }
        int n = 0;
        for (int c : categoryTotals) {
            n += c;
        }
        return n;
    }

    /** @return the CLI's failed count when it listed no findings, else 0. */
    public int getUnlistedFailed() {
        return unlistedFailed;
    }

    /** @return true when the counts cannot be trusted: failures without details, or invalid totals. */
    public boolean isCountsUnknown() {
        return unlistedFailed > 0 || totalsInvalid || !getUnlistedCategories().isEmpty();
    }

    /** @return categories that reported failures without listing them (empty when none). */
    public List<CodeCategory> getUnlistedCategories() {
        List<CodeCategory> out = new ArrayList<>();
        if (unlistedByCategory != null) {
            for (CodeCategory c : CodeCategory.values()) {
                if (c.ordinal() < unlistedByCategory.length && unlistedByCategory[c.ordinal()] > 0) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** @return why the counts are unknown, or null when they are known. */
    public String getCountsUnknownReason() {
        if (unlistedFailed > 0) {
            return "the CLI reported " + unlistedFailed + " failed check(s) but listed no finding details";
        }
        if (totalsInvalid) {
            return "the finding totals in the report are not consistent";
        }
        List<CodeCategory> cats = getUnlistedCategories();
        if (!cats.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (CodeCategory c : cats) {
                parts.add(c.getLabel() + " (" + unlistedByCategory[c.ordinal()] + ")");
            }
            return "the CLI reported failed checks without details for " + String.join(", ", parts);
        }
        return null;
    }

    /**
     * @return the console link, or "" when the scan was not uploaded or the
     * value is not an http(s) URL (it is rendered as an anchor href).
     */
    public String getConsoleUrl() {
        return SafeUrl.httpOrEmpty(consoleUrl);
    }

    /** Stored (possibly capped) findings of one category. */
    public List<CodeFinding> getFindings(CodeCategory category) {
        List<CodeFinding> out = new ArrayList<>();
        for (CodeFinding f : getFindings()) {
            if (f.getCategory() == category) {
                out.add(f);
            }
        }
        return out;
    }

    /** Exact number of findings in a category. */
    public int count(CodeCategory category) {
        return categoryTotals == null ? getFindings(category).size() : categoryTotals[category.ordinal()];
    }

    /** Exact count of findings with this severity; {@link Severity#NONE} counts UNKNOWN. */
    public int countBySeverity(Severity severity) {
        if (severityTotals != null) {
            return severityTotals[severity.ordinal()];
        }
        int n = 0;
        for (CodeFinding f : getFindings()) {
            if (f.getSeverityLevel() == severity) {
                n++;
            }
        }
        return n;
    }

    /** @return exact number of findings at or above {@code threshold} (0 when threshold is NONE). */
    public int countAtOrAbove(Severity threshold) {
        int n = 0;
        for (Severity s : Severity.values()) {
            if (s.meetsOrExceeds(threshold)) {
                n += countBySeverity(s);
            }
        }
        return n;
    }
}
