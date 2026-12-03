package org.jenkinsci.plugins.cortexcloud.scanner;

import java.io.Serializable;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;

/**
 * The code scan report as read from disk: parsed, missing/empty, or invalid.
 * Built on the agent (see {@link CodeScanner}) and sent back to the controller,
 * so only the compact model crosses the remoting channel.
 */
public final class ReportData implements Serializable {
    private static final long serialVersionUID = 1L;

    /** Read state of the report file. */
    public enum Status {
        OK,
        MISSING,
        INVALID
    }

    private final Status status;
    private final CodeScanResult result;
    private final String error;

    private ReportData(Status status, CodeScanResult result, String error) {
        this.status = status;
        this.result = result;
        this.error = error;
    }

    public static ReportData ok(CodeScanResult result) {
        return new ReportData(Status.OK, result, null);
    }

    /** The file does not exist or is empty. */
    public static ReportData missing() {
        return new ReportData(Status.MISSING, null, null);
    }

    public static ReportData invalid(String error) {
        return new ReportData(Status.INVALID, null, error);
    }

    /** Parses report contents; {@code null} or blank means missing. */
    public static ReportData fromJson(String json, String scanDirName) {
        if (json == null || json.isBlank()) {
            return missing();
        }
        try {
            return ok(CodeScanOutputParser.parse(json, scanDirName));
        } catch (CodeScanOutputParser.ParseException e) {
            return invalid(e.getMessage());
        } catch (RuntimeException e) {
            // Unexpected value types in the JSON.
            return invalid(
                    "code scan report has an unexpected shape: " + e.getClass().getSimpleName());
        }
    }

    /** Max length of the parse error text kept on the controller. */
    static final int MAX_ERROR_LENGTH = 2000;

    /**
     * Applies the controller-side limits to data received from the agent: see
     * {@link CodeScanResult#limited()}; the error text is cut to {@link #MAX_ERROR_LENGTH}.
     */
    public ReportData limited() {
        Status s = status == null ? Status.MISSING : status;
        if (s == Status.OK && result == null) {
            return invalid("the report has no result");
        }
        return new ReportData(
                s, result == null ? null : result.limited(), CodeFinding.truncate(error, MAX_ERROR_LENGTH));
    }

    public Status getStatus() {
        return status;
    }

    public CodeScanResult getResult() {
        return result;
    }

    public String getError() {
        return error;
    }
}
