package org.jenkinsci.plugins.cortexcloud.scanner;

import hudson.Util;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;

/**
 * Result of one {@code cortexcli code scan} run: either a parsed report or an
 * error message, plus any warnings for the user.
 *
 * <p>Exit codes (CLI v0.101.0): {@code 0} = no findings, or upload mode (even
 * with findings); {@code 1} = findings (no-upload mode); {@code 2} = error. 0 and
 * 1 both mean "completed". Gating on findings is done by the plugin, not by the
 * exit code.</p>
 *
 * <p>Exit code 1 counts as "completed with findings" only when a parseable
 * report exists. Exit 1 with a missing or unparseable report means the CLI
 * crashed (for example the Python scanner failing to load on an old glibc) and
 * is always an error, whatever the threshold.</p>
 *
 * <p>Fail-closed: when a severity threshold is set and the report is missing,
 * empty, unparseable, or lists failures without details, the outcome is an
 * error, because the threshold cannot be evaluated. With threshold
 * {@link Severity#NONE} the same situations produce a warning and the build
 * continues.</p>
 */
public final class CodeScanOutcome {

    /** Message used when the threshold cannot be evaluated because there is no usable report. */
    public static final String NO_REPORT_MESSAGE =
            "Cortex code scan produced no report; cannot evaluate severity threshold";

    /** Appended to error messages that mention a missing glibc symbol version. */
    public static final String GLIBC_HINT = "The Cortex CLI code scanner needs glibc 2.36 or newer on the agent."
            + " Run the step on a newer agent (for example Debian 12+ or Ubuntu 24.04+).";

    private final int exitCode;
    private final CodeScanResult result;
    private final String errorMessage;
    private final String stdout;
    private final List<String> warnings;

    private CodeScanOutcome(
            int exitCode, CodeScanResult result, String errorMessage, String stdout, List<String> warnings) {
        this.exitCode = exitCode;
        this.result = result;
        this.errorMessage = errorMessage;
        this.stdout = Util.fixNull(stdout);
        this.warnings = warnings == null ? Collections.<String>emptyList() : warnings;
    }

    /**
     * Decides the outcome from the process exit code, output and report.
     *
     * @param exitCode   CLI exit code
     * @param stdout     captured stdout (may hold a SCAN_ERROR block)
     * @param stderr     captured stderr (searched for an error reason when stdout has none)
     * @param report     the report as read on the agent
     * @param threshold  severity threshold; anything but NONE makes a missing report an error
     */
    public static CodeScanOutcome evaluate(
            int exitCode, String stdout, String stderr, ReportData report, Severity threshold) {
        String scanError = CodeScanOutputParser.parseError(stdout);
        if (scanError != null) {
            return error(
                    exitCode,
                    withHint("Cortex code scan failed: " + scanError + " (CLI exit code " + exitCode + ")"),
                    stdout);
        }
        if (exitCode != CortexConstants.EXIT_PASS && exitCode != CortexConstants.EXIT_FAIL) {
            String reason = CodeScanOutputParser.extractErrorMessage(stdout, stderr);
            return error(
                    exitCode,
                    withHint(
                            reason == null
                                    ? "Cortex code scan errored (CLI exit code " + exitCode + ")"
                                    : "Cortex code scan failed: " + reason + " (CLI exit code " + exitCode + ")"),
                    stdout);
        }

        boolean gating = threshold != null && threshold != Severity.NONE;
        ReportData r = report == null ? ReportData.missing() : report;
        List<String> warnings = new ArrayList<>();

        if (r.getStatus() != ReportData.Status.OK) {
            String why = r.getStatus() == ReportData.Status.MISSING
                    ? "the CLI did not write a JSON report (CLI exit code " + exitCode + ")"
                    : "the JSON report could not be parsed: " + r.getError();
            if (exitCode != CortexConstants.EXIT_PASS) {
                // Non-zero exit without a usable report: the CLI did not complete.
                String reason = CodeScanOutputParser.extractErrorMessage(stdout, stderr);
                String what = reason != null
                        ? reason
                        : (r.getStatus() == ReportData.Status.MISSING
                                ? "the CLI did not write a JSON report"
                                : "the JSON report could not be parsed: " + r.getError());
                return error(
                        exitCode,
                        withHint("Cortex code scan failed: " + what + " (CLI exit code " + exitCode + ")"),
                        stdout);
            }
            if (gating) {
                return error(exitCode, NO_REPORT_MESSAGE + " (" + why + ")", stdout);
            }
            warnings.add("No findings are shown because " + why + ".");
            return new CodeScanOutcome(exitCode, CodeScanResult.empty(), null, stdout, warnings);
        }

        CodeScanResult result = r.getResult();
        if (result.isCountsUnknown()) {
            String why = result.getCountsUnknownReason();
            if (gating) {
                return error(exitCode, NO_REPORT_MESSAGE + " (" + why + ")", stdout);
            }
            warnings.add("Finding details are not available: " + why + ".");
        }
        return new CodeScanOutcome(exitCode, result, null, stdout, warnings);
    }

    /** Adds {@link #GLIBC_HINT} when the message reports a missing glibc symbol version. */
    static String withHint(String message) {
        return message != null && message.contains("GLIBC_") ? message + " " + GLIBC_HINT : message;
    }

    static CodeScanOutcome error(int exitCode, String message, String stdout) {
        return new CodeScanOutcome(exitCode, null, message, stdout, null);
    }

    public int getExitCode() {
        return exitCode;
    }

    /** @return the parsed report, or {@code null} on error. */
    public CodeScanResult getResult() {
        return result;
    }

    /** @return the error message, or {@code null} when the scan completed. */
    public String getErrorMessage() {
        return errorMessage;
    }

    public boolean isError() {
        return errorMessage != null;
    }

    public String getStdout() {
        return stdout;
    }

    /** Warnings to show in the log and on the results page (never null). */
    public List<String> getWarnings() {
        return Collections.unmodifiableList(warnings);
    }

    /**
     * Client-side gating. The CLI exit code cannot be used: upload mode returns 0
     * even with findings. {@link Severity#NONE} never fails on findings.
     *
     * @return number of findings at or above the threshold (0 for NONE or on error)
     */
    public int offending(Severity threshold) {
        if (result == null || threshold == null || threshold == Severity.NONE) {
            return 0;
        }
        return result.countAtOrAbove(threshold);
    }

    /**
     * Findings whose severity the CLI reported as something other than
     * critical/high/medium/low cannot be compared with a threshold and are not
     * counted by {@link #offending(Severity)}.
     *
     * @return the number of such findings when a threshold is set, else 0
     */
    public int unevaluated(Severity threshold) {
        if (result == null || threshold == null || threshold == Severity.NONE) {
            return 0;
        }
        return result.countBySeverity(Severity.NONE);
    }

    /** @return the abort message, or {@code null} when the threshold is not breached. */
    public String breachMessage(Severity threshold, String repoId) {
        int n = offending(threshold);
        if (n == 0) {
            return null;
        }
        return "Cortex: code scan of " + repoId + " has " + n + " finding(s) at or above the " + threshold
                + " severity threshold";
    }

    /** @return the console and results-page note for {@code n} unevaluated findings, or null when n is 0. */
    public static String unevaluatedMessage(int n) {
        if (n <= 0) {
            return null;
        }
        return n + " finding(s) have an unrecognized severity and were not evaluated against the threshold";
    }

    /** @return the abort message when unevaluated findings fail the build (failOnUnparseableResults). */
    public static String unrecognizedFailureMessage(int n) {
        return "Cortex: " + n + " finding(s) have an unrecognized severity."
                + " Set failOnUnparseableResults to false to ignore them.";
    }

    /** Short multi-line console summary of a completed scan ("" on error). */
    public String consoleSummary() {
        if (result == null) {
            return "";
        }
        CodeScanResult r = result;
        StringBuilder sb = new StringBuilder();
        sb.append("Code scan findings: ").append(r.getTotal());
        // Same labels as the results page tabs; empty categories are left out.
        List<String> parts = new ArrayList<>();
        for (CodeCategory c : CodeCategory.values()) {
            if (r.count(c) > 0) {
                parts.add(c.getLabel() + " " + r.count(c));
            }
        }
        if (!parts.isEmpty()) {
            sb.append(" (").append(String.join(", ", parts)).append(')');
        }
        sb.append('\n');
        sb.append("By severity: Critical ")
                .append(r.countBySeverity(Severity.CRITICAL))
                .append(", High ")
                .append(r.countBySeverity(Severity.HIGH))
                .append(", Medium ")
                .append(r.countBySeverity(Severity.MEDIUM))
                .append(", Low ")
                .append(r.countBySeverity(Severity.LOW));
        int unknown = r.countBySeverity(Severity.NONE);
        if (unknown > 0) {
            sb.append(", Unknown ").append(unknown);
        }
        if (!r.getConsoleUrl().isEmpty()) {
            sb.append("\nCortex Cloud: ").append(r.getConsoleUrl());
        }
        return sb.toString();
    }
}
