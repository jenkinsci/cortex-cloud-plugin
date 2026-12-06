package org.jenkinsci.plugins.cortexcloud.publisher;

import hudson.Util;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutcome;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;

/**
 * Result of one code scan in a build, as shown in the Code Scan section of the
 * build's "Cortex Cloud Scan" page.
 */
public class CodeScanReport implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 1-based index of this code scan within the build (used for unique HTML ids). */
    private final int index;

    private final String directory;
    private final String repoId;
    private final String branch;
    private final String uploadMode;
    private final String severityThreshold;
    private final int exitCode;
    private final boolean passed;
    private final CodeScanResult result;
    private final String errorMessage;
    /** Scan directory as entered, relative to the workspace. Null for builds made before it was recorded. */
    private String relativeDirectory;
    /** Notices shown as banners on the results page (e.g. SCA skipped). Null for older builds. */
    private List<String> notices;
    /** True when the CLI skipped SCA because Node.js 22+ was not found on the agent. */
    private boolean scaSkipped;
    /**
     * Findings with an unknown or empty severity that were not compared with the
     * threshold. Only set when a threshold is configured; 0 for older builds.
     */
    private int unevaluatedCount;
    /** True when a threshold breach marked the build unstable instead of failing it. False for older builds. */
    private boolean unstable;

    public CodeScanReport(
            int index,
            String directory,
            String repoId,
            String branch,
            String uploadMode,
            String severityThreshold,
            int exitCode,
            boolean passed,
            CodeScanResult result,
            String errorMessage) {
        this.index = index;
        this.directory = directory;
        this.repoId = repoId;
        this.branch = branch;
        this.uploadMode = uploadMode;
        this.severityThreshold = severityThreshold;
        this.exitCode = exitCode;
        this.passed = passed;
        this.result = result;
        this.errorMessage = CodeFinding.truncate(errorMessage, MAX_MESSAGE_LENGTH);
    }

    /** Max length of the error message and of each notice. */
    public static final int MAX_MESSAGE_LENGTH = 2000;

    /** Max number of notices kept. */
    public static final int MAX_NOTICES = 20;

    public int getIndex() {
        return index;
    }

    public String getDirectory() {
        return Util.fixNull(directory);
    }

    public void setRelativeDirectory(String relativeDirectory) {
        this.relativeDirectory = relativeDirectory;
    }

    public void setNotices(List<String> notices) {
        if (notices == null || notices.isEmpty()) {
            this.notices = null;
            return;
        }
        List<String> kept = new ArrayList<>();
        for (String n : notices) {
            if (n == null) {
                continue;
            }
            if (kept.size() == MAX_NOTICES) {
                break;
            }
            kept.add(CodeFinding.truncate(n, MAX_MESSAGE_LENGTH));
        }
        this.notices = kept.isEmpty() ? null : kept;
    }

    /** Notices for the results page (never null). */
    public List<String> getNotices() {
        return notices == null ? Collections.<String>emptyList() : Collections.unmodifiableList(notices);
    }

    public void setScaSkipped(boolean scaSkipped) {
        this.scaSkipped = scaSkipped;
    }

    /** @return true when SCA was skipped because Node.js 22+ was not available on the agent. */
    public boolean isScaSkipped() {
        return scaSkipped;
    }

    public void setUnevaluatedCount(int unevaluatedCount) {
        this.unevaluatedCount = Math.max(0, unevaluatedCount);
    }

    /** @return findings with an unknown or empty severity that the threshold did not evaluate (0 when none). */
    public int getUnevaluatedCount() {
        return unevaluatedCount;
    }

    public void setUnstable(boolean unstable) {
        this.unstable = unstable;
    }

    /** @return true when the threshold breach marked the build unstable (failOnThresholdBreach unchecked). */
    public boolean isUnstable() {
        return unstable;
    }

    /** @return the results-page note for {@link #getUnevaluatedCount()}, or "" when there is none. */
    public String getUnevaluatedNotice() {
        String m = CodeScanOutcome.unevaluatedMessage(unevaluatedCount);
        return m == null ? "" : m + ".";
    }

    /** @return true when some categories hold more findings than were stored. */
    public boolean isTruncated() {
        for (CodeCategory c : CodeCategory.values()) {
            if (getResult().count(c) > getResult().getFindings(c).size()) {
                return true;
            }
        }
        return false;
    }

    /** Workspace-relative directory ("." for the root); the absolute path for older builds. */
    public String getDisplayDirectory() {
        if (relativeDirectory == null) {
            return getDirectory();
        }
        String d = relativeDirectory.trim();
        while (d.startsWith("./")) {
            d = d.substring(2);
        }
        while (d.length() > 1 && d.endsWith("/")) {
            d = d.substring(0, d.length() - 1);
        }
        return d.isEmpty() ? "." : d;
    }

    public String getRepoId() {
        return Util.fixNull(repoId);
    }

    public String getBranch() {
        return Util.fixNull(branch);
    }

    public String getUploadMode() {
        return Util.fixNull(uploadMode);
    }

    public String getSeverityThreshold() {
        return severityThreshold == null ? Severity.NONE.name() : severityThreshold;
    }

    public int getExitCode() {
        return exitCode;
    }

    public boolean isPassed() {
        return passed;
    }

    public boolean isError() {
        return errorMessage != null;
    }

    public String getErrorMessage() {
        return Util.fixNull(errorMessage);
    }

    /** @return CSS class for the status text: cx-status-pass, -unstable, -fail or -error. */
    public String getStatusClass() {
        if (isError()) {
            return "cx-status-error";
        }
        if (passed) {
            return "cx-status-pass";
        }
        return unstable ? "cx-status-unstable" : "cx-status-fail";
    }

    /**
     * Status for the results page: PASSED, FAILED or UNSTABLE with the number of
     * findings at or above the threshold, or ERROR with a short message.
     */
    public String getStatusLabel() {
        if (isError()) {
            return "ERROR: " + getShortErrorMessage();
        }
        if (passed) {
            return "PASSED";
        }
        String reason = failureReason(" findings at or above ");
        return reason == null ? getFailedWord() : getFailedWord() + ": " + reason;
    }

    /** Shorter status for the build page, for example "FAILED: 7 at or above HIGH". */
    public String getSummaryLabel() {
        if (isError()) {
            return "ERROR";
        }
        if (passed) {
            return "PASSED";
        }
        String reason = failureReason(" at or above ");
        return reason == null ? getFailedWord() : getFailedWord() + ": " + reason;
    }

    private String getFailedWord() {
        return unstable ? "UNSTABLE" : "FAILED";
    }

    /** @return "N[middle]THRESHOLD", or null when the threshold is not breached. */
    private String failureReason(String middle) {
        Severity threshold = Severity.fromString(getSeverityThreshold());
        int offending = threshold == Severity.NONE ? 0 : getResult().countAtOrAbove(threshold);
        if (offending > 0) {
            return offending + middle + threshold.name();
        }
        return null;
    }

    /** Error message without the "Cortex..." prefix and exit-code suffix, cut to {@value #SHORT_ERROR_LENGTH} characters. */
    public String getShortErrorMessage() {
        String m = getErrorMessage();
        for (String prefix : new String[] {"Cortex code scan failed: ", "Cortex: "}) {
            if (m.startsWith(prefix)) {
                m = m.substring(prefix.length());
                break;
            }
        }
        int exit = m.indexOf(" (CLI exit code");
        if (exit > 0) {
            m = m.substring(0, exit);
        }
        return CodeFinding.truncate(m.trim(), SHORT_ERROR_LENGTH);
    }

    /** Max length of {@link #getShortErrorMessage()}. */
    static final int SHORT_ERROR_LENGTH = 120;

    public CodeScanResult getResult() {
        return result == null ? CodeScanResult.empty() : result;
    }

    public String getConsoleUrl() {
        return getResult().getConsoleUrl();
    }

    public int getTotal() {
        return getResult().getTotal();
    }

    public int getCriticalCount() {
        return getResult().countBySeverity(Severity.CRITICAL);
    }

    public int getHighCount() {
        return getResult().countBySeverity(Severity.HIGH);
    }

    public int getMediumCount() {
        return getResult().countBySeverity(Severity.MEDIUM);
    }

    public int getLowCount() {
        return getResult().countBySeverity(Severity.LOW);
    }

    public int getUnknownCount() {
        return getResult().countBySeverity(Severity.NONE);
    }

    public int getIacCount() {
        return getResult().count(CodeCategory.IAC);
    }

    public int getSecretsCount() {
        return getResult().count(CodeCategory.SECRETS);
    }

    public int getScaCount() {
        return getResult().count(CodeCategory.SCA);
    }

    public int getLicenseCount() {
        return getResult().count(CodeCategory.LICENSE);
    }

    /** Non-empty tabs in display order: IaC, Secrets, SCA, Licenses. */
    public List<Tab> getTabs() {
        List<Tab> tabs = new ArrayList<>();
        for (CodeCategory c : CodeCategory.values()) {
            List<CodeFinding> f = c == CodeCategory.SCA
                    ? sortBySeverityThenCvss(getResult().getFindings(c))
                    : sortBySeverity(getResult().getFindings(c));
            if (!f.isEmpty()) {
                tabs.add(new Tab(c, f, Math.max(f.size(), getResult().count(c)), tabs.isEmpty()));
            }
        }
        return tabs;
    }

    /** One tab on the results page. */
    public static final class Tab {
        private final CodeCategory category;
        private final List<CodeFinding> findings;
        private final int total;
        private final boolean first;

        Tab(CodeCategory category, List<CodeFinding> findings, int total, boolean first) {
            this.category = category;
            this.findings = findings;
            this.total = total;
            this.first = first;
        }

        public String getId() {
            return category.getId();
        }

        public String getLabel() {
            return category.getLabel();
        }

        /** Exact number of findings in this category. */
        public int getCount() {
            return total;
        }

        /** Number of findings stored and shown (capped). */
        public int getShownCount() {
            return findings.size();
        }

        /** @return true when only the first findings are stored for this category. */
        public boolean isTruncated() {
            return total > findings.size();
        }

        public List<CodeFinding> getFindings() {
            return findings;
        }

        public boolean isFirst() {
            return first;
        }

        public boolean isIac() {
            return category == CodeCategory.IAC;
        }

        public boolean isSca() {
            return category == CodeCategory.SCA;
        }

        public boolean isLicense() {
            return category == CodeCategory.LICENSE;
        }

        public boolean isSecrets() {
            return category == CodeCategory.SECRETS;
        }

        /**
         * Columns of this tab's table, in order. The header and every row loop over
         * this one list, so they cannot drift apart. Optional columns are left out
         * when no finding in the tab has a value for them.
         */
        public List<Column> getColumns() {
            List<Column> cols = new ArrayList<>();
            cols.add(Column.SEVERITY);
            switch (category) {
                case SCA:
                    cols.add(Column.CVE);
                    cols.add(Column.PACKAGE);
                    addIf(cols, isHasFixedIn(), Column.FIXED_IN);
                    addIf(cols, isHasCvss(), Column.CVSS);
                    addIf(cols, isHasKev(), Column.KEV);
                    cols.add(Column.FILE);
                    break;
                case LICENSE:
                    cols.add(Column.LICENSE);
                    cols.add(Column.PACKAGE);
                    cols.add(Column.TITLE);
                    cols.add(Column.FILE);
                    break;
                case SECRETS:
                    cols.add(Column.TITLE);
                    cols.add(Column.FILE_LINE);
                    addIf(cols, isHasCommit(), Column.COMMIT);
                    break;
                default:
                    cols.add(Column.TITLE);
                    addIf(cols, isHasResource(), Column.RESOURCE);
                    cols.add(Column.FILE_LINE);
                    addIf(cols, isHasType(), Column.TYPE);
                    break;
            }
            return cols;
        }

        private static void addIf(List<Column> cols, boolean condition, Column column) {
            if (condition) {
                cols.add(column);
            }
        }

        // Columns are hidden when no finding in the tab has a value for them.

        public boolean isHasCommit() {
            return findings.stream().anyMatch(CodeFinding::isHasCommit);
        }

        public boolean isHasKev() {
            return findings.stream().anyMatch(CodeFinding::isKevFlag);
        }

        public boolean isHasFixedIn() {
            return findings.stream().anyMatch(f -> !f.getFixedIn().isEmpty());
        }

        public boolean isHasCvss() {
            return findings.stream().anyMatch(f -> !f.getCvss().isEmpty());
        }

        public boolean isHasResource() {
            return findings.stream().anyMatch(f -> !f.getResource().isEmpty());
        }

        public boolean isHasType() {
            return findings.stream().anyMatch(f -> !f.getCheckType().isEmpty());
        }
    }

    /** A column of a code scan findings table: its header and the id the view renders the cell by. */
    public enum Column {
        SEVERITY("Severity"),
        CVE("CVE"),
        LICENSE("License"),
        PACKAGE("Package"),
        TITLE("Title"),
        RESOURCE("Resource"),
        FIXED_IN("Fixed in"),
        CVSS("CVSS"),
        KEV("KEV"),
        FILE("File"),
        FILE_LINE("File:Line"),
        COMMIT("Commit"),
        TYPE("Type");

        private final String header;

        Column(String header) {
            this.header = header;
        }

        public String getHeader() {
            return header;
        }

        /** @return the id the view switches on, for example "fixed_in". */
        public String getId() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static List<CodeFinding> sortBySeverity(List<CodeFinding> in) {
        List<CodeFinding> out = new ArrayList<>(in);
        // Stable sort: most severe first, CLI order otherwise.
        out.sort((a, b) -> b.getSeverityLevel().ordinal() - a.getSeverityLevel().ordinal());
        return out;
    }

    private static List<CodeFinding> sortBySeverityThenCvss(List<CodeFinding> in) {
        List<CodeFinding> out = new ArrayList<>(in);
        out.sort(Comparator.comparingInt((CodeFinding f) -> f.getSeverityLevel().ordinal())
                .reversed()
                .thenComparing(
                        Comparator.comparingDouble(CodeFinding::getCvssScore).reversed()));
        return out;
    }
}
