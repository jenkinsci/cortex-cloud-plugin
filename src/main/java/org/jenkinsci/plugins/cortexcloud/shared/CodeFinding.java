package org.jenkinsci.plugins.cortexcloud.shared;

import hudson.Util;
import java.io.Serializable;
import java.util.Locale;

/**
 * One finding from {@code cortexcli code scan --output json}, flattened for
 * display and gating. Category-specific fields are empty when they do not apply
 * (e.g. {@link #getCve()} for an IaC finding).
 */
public class CodeFinding implements Serializable {
    private static final long serialVersionUID = 1L;

    private CodeCategory category;
    private String checkType;
    private String checkId;
    private String title;
    private String severity;
    private String guideline;
    private String filePath;
    private Integer lineStart;
    private Integer lineEnd;
    private String resource;
    private String description;

    // SCA
    private String cve;
    private String packageName;
    private String packageVersion;
    private String fixedIn;
    private String cvss;
    private Boolean kev;

    // License
    private String license;

    // Secrets (last commit that touched the secret; often empty)
    private String commitHash;
    private String commitAuthor;

    public CodeFinding() {
        // for serialization
    }

    public static CodeFinding create() {
        return new CodeFinding();
    }

    public CodeFinding category(CodeCategory v) {
        this.category = v;
        return this;
    }

    public CodeFinding checkType(String v) {
        this.checkType = v;
        return this;
    }

    public CodeFinding checkId(String v) {
        this.checkId = v;
        return this;
    }

    public CodeFinding title(String v) {
        this.title = v;
        return this;
    }

    public CodeFinding severity(String v) {
        this.severity = v;
        return this;
    }

    public CodeFinding guideline(String v) {
        this.guideline = v;
        return this;
    }

    public CodeFinding filePath(String v) {
        this.filePath = v;
        return this;
    }

    public CodeFinding lines(Integer start, Integer end) {
        this.lineStart = start;
        this.lineEnd = end;
        return this;
    }

    public CodeFinding resource(String v) {
        this.resource = v;
        return this;
    }

    public CodeFinding description(String v) {
        this.description = v;
        return this;
    }

    public CodeFinding cve(String v) {
        this.cve = v;
        return this;
    }

    public CodeFinding packageName(String v) {
        this.packageName = v;
        return this;
    }

    public CodeFinding packageVersion(String v) {
        this.packageVersion = v;
        return this;
    }

    public CodeFinding fixedIn(String v) {
        this.fixedIn = v;
        return this;
    }

    public CodeFinding cvss(String v) {
        this.cvss = v;
        return this;
    }

    public CodeFinding kev(Boolean v) {
        this.kev = v;
        return this;
    }

    public CodeFinding license(String v) {
        this.license = v;
        return this;
    }

    public CodeFinding commitHash(String v) {
        this.commitHash = v;
        return this;
    }

    public CodeFinding commitAuthor(String v) {
        this.commitAuthor = v;
        return this;
    }

    public CodeCategory getCategory() {
        return category == null ? CodeCategory.IAC : category;
    }

    public String getCheckType() {
        return Util.fixNull(checkType);
    }

    public String getCheckId() {
        return Util.fixNull(checkId);
    }

    public String getTitle() {
        return Util.fixNull(title);
    }

    /** Suffix the CLI adds to IaC titles; dropped from the displayed title only. */
    static final String IAC_TITLE_SUFFIX = " misconfiguration detected in code";

    /** Title for the results page, without the trailing {@value #IAC_TITLE_SUFFIX}. */
    public String getDisplayTitle() {
        String t = getTitle();
        if (t.length() > IAC_TITLE_SUFFIX.length()
                && t.regionMatches(
                        true, t.length() - IAC_TITLE_SUFFIX.length(), IAC_TITLE_SUFFIX, 0, IAC_TITLE_SUFFIX.length())) {
            return t.substring(0, t.length() - IAC_TITLE_SUFFIX.length());
        }
        return t;
    }

    /** Uppercase CLI severity: UNKNOWN, LOW, MEDIUM, HIGH or CRITICAL. */
    public String getSeverity() {
        return severity == null || severity.isBlank()
                ? "UNKNOWN"
                : severity.trim().toUpperCase(Locale.ROOT);
    }

    /** @return the parsed severity; UNKNOWN maps to {@link Severity#NONE}. */
    public Severity getSeverityLevel() {
        return Severity.fromString(severity);
    }

    /**
     * CSS class suffix for the severity chip: always one of critical, high,
     * medium, low or unknown, never raw CLI text.
     */
    public String getSeverityClass() {
        switch (getSeverityLevel()) {
            case CRITICAL:
                return "critical";
            case HIGH:
                return "high";
            case MEDIUM:
                return "medium";
            case LOW:
                return "low";
            default:
                return "unknown";
        }
    }

    public String getGuideline() {
        return Util.fixNull(guideline);
    }

    /** The guideline when it is an http(s) URL, else "" (safe for an anchor href). */
    public String getGuidelineUrl() {
        return SafeUrl.httpOrEmpty(guideline);
    }

    /** @return true when the guideline is an http(s) link that is safe to render as an anchor. */
    public boolean isGuidelineLink() {
        return SafeUrl.isHttp(guideline);
    }

    public String getFilePath() {
        return Util.fixNull(filePath);
    }

    public Integer getLineStart() {
        return lineStart;
    }

    public Integer getLineEnd() {
        return lineEnd;
    }

    /** {@code path:5}, {@code path:5-9}, or {@code path} when the line range is unknown. */
    public String getFileLocation() {
        String p = getFilePath();
        if (lineStart == null) {
            return p;
        }
        String lines =
                (lineEnd == null || lineEnd.equals(lineStart)) ? String.valueOf(lineStart) : lineStart + "-" + lineEnd;
        return p.isEmpty() ? lines : p + ":" + lines;
    }

    public String getResource() {
        return Util.fixNull(resource);
    }

    public String getDescription() {
        return Util.fixNull(description);
    }

    public String getCve() {
        return Util.fixNull(cve);
    }

    public String getPackageName() {
        return Util.fixNull(packageName);
    }

    public String getPackageVersion() {
        return Util.fixNull(packageVersion);
    }

    public String getFixedIn() {
        return Util.fixNull(fixedIn);
    }

    public String getCvss() {
        return Util.fixNull(cvss);
    }

    public Boolean getKev() {
        return kev;
    }

    /** "Yes", "No", or "" when unknown. */
    public String getKevLabel() {
        return kev == null ? "" : (kev ? "Yes" : "No");
    }

    public String getLicense() {
        return Util.fixNull(license);
    }

    /** @return true only when the CLI reported the CVE as in CISA KEV. */
    public boolean isKevFlag() {
        return Boolean.TRUE.equals(kev);
    }

    /** CVSS as a number for sorting; -1 when missing or not numeric. */
    public double getCvssScore() {
        try {
            return getCvss().isEmpty() ? -1 : Double.parseDouble(getCvss().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public String getCommitHash() {
        return Util.fixNull(commitHash);
    }

    public String getCommitAuthor() {
        return Util.fixNull(commitAuthor);
    }

    /** First 8 characters of the commit hash, or "" when unknown. */
    public String getShortCommit() {
        String h = getCommitHash().trim();
        return h.length() > 8 ? h.substring(0, 8) : h;
    }

    public boolean isHasCommit() {
        return !getShortCommit().isEmpty();
    }

    /**
     * Shortens every text field to at most {@code max} characters (ending in "\u2026").
     * Applied on the controller to data received from the agent.
     *
     * @return this finding
     */
    public CodeFinding truncateFields(int max) {
        checkType = truncate(checkType, max);
        checkId = truncate(checkId, max);
        title = truncate(title, max);
        severity = truncate(severity, max);
        guideline = truncate(guideline, max);
        filePath = truncate(filePath, max);
        resource = truncate(resource, max);
        description = truncate(description, max);
        cve = truncate(cve, max);
        packageName = truncate(packageName, max);
        packageVersion = truncate(packageVersion, max);
        fixedIn = truncate(fixedIn, max);
        cvss = truncate(cvss, max);
        license = truncate(license, max);
        commitHash = truncate(commitHash, max);
        commitAuthor = truncate(commitAuthor, max);
        return this;
    }

    /** @return {@code s} cut to {@code max} characters including a trailing "\u2026", or {@code s} when short enough. */
    public static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        if (max <= 1) {
            return "\u2026";
        }
        int end = max - 1;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end) + "\u2026";
    }
}
