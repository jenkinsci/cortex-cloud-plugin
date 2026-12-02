package org.jenkinsci.plugins.cortexcloud.publisher;

import hudson.Util;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.SafeUrl;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;

/**
 * Result of one image scan in a build. Holds what {@link ScanResultAction} held
 * directly in earlier releases.
 *
 * To keep build.xml small, at most {@link #MAX_FINDINGS_PER_CATEGORY}
 * vulnerabilities and compliance issues are stored; exact counts are kept
 * separately so the page and the summary show the full numbers.
 */
public class ImageScanReport implements Serializable {

    private static final long serialVersionUID = 1L;

    /** Same cap as code scan findings. */
    public static final int MAX_FINDINGS_PER_CATEGORY = CodeScanResult.MAX_FINDINGS_PER_CATEGORY;

    private final String scanTarget;
    private final int exitCode;
    private final boolean passed;
    private final CortexScanResult result;

    // Exact counts; null for reports migrated from builds written before the cap
    // (computed from the stored lists, which were never capped).
    private Integer vulnerabilityTotal;
    private Integer complianceTotal;
    private Integer criticalTotal;
    private Integer highTotal;
    private Integer mediumTotal;
    private Integer lowTotal;
    /** Threshold the step gated on (NONE, LOW, ...). Null for builds made before it was recorded. */
    private String severityThreshold;

    public ImageScanReport(String scanTarget, int exitCode, boolean passed, CortexScanResult result) {
        this.scanTarget = scanTarget;
        this.exitCode = exitCode;
        this.passed = passed;
        if (result != null) {
            this.vulnerabilityTotal = countVulnerabilities(result);
            this.complianceTotal = countCompliance(result);
            this.criticalTotal = result.countBySeverity("critical");
            this.highTotal = result.countBySeverity("high");
            this.mediumTotal = result.countBySeverity("medium");
            this.lowTotal = result.countBySeverity("low");
            this.result = result.capped(MAX_FINDINGS_PER_CATEGORY);
        } else {
            this.result = null;
        }
    }

    private static int countVulnerabilities(CortexScanResult r) {
        int n = 0;
        for (CortexScanResult.Result e : r.getResults()) {
            if (e.getEntityInfo() != null) {
                n += e.getEntityInfo().getVulnerabilities().size();
            }
        }
        return n;
    }

    private static int countCompliance(CortexScanResult r) {
        int n = 0;
        for (CortexScanResult.Result e : r.getResults()) {
            if (e.getEntityInfo() != null) {
                n += e.getEntityInfo().getComplianceIssues().size();
            }
        }
        return n;
    }

    public String getScanTarget() {
        return Util.fixNull(scanTarget);
    }

    public int getExitCode() {
        return exitCode;
    }

    public boolean isPassed() {
        return passed;
    }

    public void setSeverityThreshold(String severityThreshold) {
        this.severityThreshold = severityThreshold;
    }

    /**
     * Status for the build page. A threshold breach includes the reason, for
     * example "FAILED: 7 at or above HIGH"; otherwise the same as {@link #getStatusLabel()}.
     */
    public String getSummaryLabel() {
        Severity threshold = Severity.fromString(severityThreshold);
        if (!passed && exitCode == 0 && threshold != Severity.NONE) {
            int n = countAtOrAbove(threshold);
            if (n > 0) {
                return "FAILED: " + n + " at or above " + threshold.name();
            }
        }
        return getStatusLabel();
    }

    private int countAtOrAbove(Severity threshold) {
        int n = 0;
        if (Severity.CRITICAL.meetsOrExceeds(threshold)) {
            n += getCriticalCount();
        }
        if (Severity.HIGH.meetsOrExceeds(threshold)) {
            n += getHighCount();
        }
        if (Severity.MEDIUM.meetsOrExceeds(threshold)) {
            n += getMediumCount();
        }
        if (Severity.LOW.meetsOrExceeds(threshold)) {
            n += getLowCount();
        }
        return n;
    }

    /** @return CSS class for the status text: cx-status-pass, cx-status-fail or cx-status-error. */
    public String getStatusClass() {
        if (passed) {
            return "cx-status-pass";
        }
        return exitCode == 0 || exitCode == 1 ? "cx-status-fail" : "cx-status-error";
    }

    public String getStatusLabel() {
        if (passed) {
            return "PASSED";
        }
        if (exitCode == 0) {
            // CLI passed but the plugin failed the build on a severity threshold.
            return "FAILED (severity)";
        }
        return exitCode == 1 ? "FAILED (policy)" : "ERROR";
    }

    public boolean hasResult() {
        return result != null && result.getResults().length > 0;
    }

    public CortexScanResult getResult() {
        return result;
    }

    /** Console link when it is an http(s) URL, else "" (it is rendered as an anchor href). */
    public String getConsoleUrl() {
        return result == null ? "" : SafeUrl.httpOrEmpty(result.getConsoleUrl());
    }

    /** Flattened list of stored vulnerability findings across all scanned entities. */
    public List<Vulnerability> getVulnerabilities() {
        List<Vulnerability> all = new ArrayList<>();
        if (result != null) {
            for (CortexScanResult.Result r : result.getResults()) {
                if (r.getEntityInfo() != null) {
                    all.addAll(r.getEntityInfo().getVulnerabilities());
                }
            }
        }
        return all;
    }

    /** Flattened list of stored compliance findings across all scanned entities. */
    public List<Vulnerability> getComplianceIssues() {
        List<Vulnerability> all = new ArrayList<>();
        if (result != null) {
            for (CortexScanResult.Result r : result.getResults()) {
                if (r.getEntityInfo() != null) {
                    all.addAll(r.getEntityInfo().getComplianceIssues());
                }
            }
        }
        return all;
    }

    /** Exact number of vulnerabilities, including any not stored. */
    public int getVulnerabilityCount() {
        return vulnerabilityTotal != null
                ? vulnerabilityTotal
                : getVulnerabilities().size();
    }

    /** Number of vulnerabilities stored and listed on the page. */
    public int getVulnerabilitiesShownCount() {
        return getVulnerabilities().size();
    }

    public boolean isVulnerabilitiesTruncated() {
        return getVulnerabilityCount() > getVulnerabilitiesShownCount();
    }

    /** Exact number of compliance issues, including any not stored. */
    public int getComplianceIssueCount() {
        return complianceTotal != null ? complianceTotal : getComplianceIssues().size();
    }

    /** Number of compliance issues stored and listed on the page. */
    public int getComplianceShownCount() {
        return getComplianceIssues().size();
    }

    public boolean isComplianceTruncated() {
        return getComplianceIssueCount() > getComplianceShownCount();
    }

    /** True when any compliance issue has a severity (the CLI emits none today, so the column is hidden). */
    public boolean isComplianceHasSeverity() {
        for (Vulnerability v : getComplianceIssues()) {
            if (!v.getDisplaySeverity().isBlank()) {
                return true;
            }
        }
        return false;
    }

    /** True when any compliance issue has a category (else the column is hidden). */
    public boolean isComplianceHasCategory() {
        for (Vulnerability v : getComplianceIssues()) {
            if (!v.getCategory().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Counts include vulnerabilities and compliance findings, matching what is gated. */
    private int countBySeverity(Integer exact, String severity) {
        if (exact != null) {
            return exact;
        }
        return result == null ? 0 : result.countBySeverity(severity);
    }

    public int getCriticalCount() {
        return countBySeverity(criticalTotal, "critical");
    }

    public int getHighCount() {
        return countBySeverity(highTotal, "high");
    }

    public int getMediumCount() {
        return countBySeverity(mediumTotal, "medium");
    }

    public int getLowCount() {
        return countBySeverity(lowTotal, "low");
    }

    /** @return vulnerabilities plus compliance issues: the total the banner chips add up to. */
    public int getFindingCount() {
        return getVulnerabilityCount() + getComplianceIssueCount();
    }

    /**
     * Findings (vulnerabilities and compliance issues) whose severity is empty or not
     * critical, high, medium or low, so the banner chips add up to the total.
     */
    public int getUnknownCount() {
        int known = getCriticalCount() + getHighCount() + getMediumCount() + getLowCount();
        return Math.max(0, getFindingCount() - known);
    }
}
