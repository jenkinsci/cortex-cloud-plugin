package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/**
 * A CLI crash (non-zero exit, no report) must fail the build whatever the
 * threshold. Fixtures are real cortexcli v0.101.0 output from agents with
 * glibc 2.35 (Ubuntu 22.04) and glibc 2.31 (Debian 11).
 */
class CliCrashOutcomeTest {

    private static final String GLIBC_236_REASON = "ImportError: /lib/aarch64-linux-gnu/libc.so.6: version "
            + "`GLIBC_2.36' not found (required by /root/.cortexcli/APPSEC/unzipped/exe/_internal/libstdc++.so.6)";

    @Test
    void tracebackLastLineIsTheReason() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-glibc236-crash-stdout.txt");
        assertEquals(GLIBC_236_REASON, CodeScanOutputParser.extractErrorMessage(out));
    }

    @Test
    void exitOneWithoutReportIsErrorEvenWithThresholdNone() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-glibc236-crash-stdout.txt");
        CodeScanOutcome o = CodeScanOutcome.evaluate(1, out, "", ReportData.missing(), Severity.NONE);
        assertTrue(o.isError());
        assertEquals(
                "Cortex code scan failed: " + GLIBC_236_REASON + " (CLI exit code 1) " + CodeScanOutcome.GLIBC_HINT,
                o.getErrorMessage());
        // Same output arriving on stderr.
        o = CodeScanOutcome.evaluate(1, "", out, ReportData.missing(), Severity.HIGH);
        assertTrue(o.getErrorMessage().startsWith("Cortex code scan failed: ImportError: "));
    }

    @Test
    void exitOneWithUnparseableReportIsError() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(1, "", "", ReportData.fromJson("{{{", null), Severity.NONE);
        assertTrue(o.isError());
        assertTrue(
                o.getErrorMessage().startsWith("Cortex code scan failed: the JSON report could not be parsed"),
                o.getErrorMessage());
        assertTrue(o.getErrorMessage().endsWith("(CLI exit code 1)"));
    }

    @Test
    void exitOneWithoutReportOrReasonIsError() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(
                1, "\u001B[31mERROR:\u001B[0m exit status 1\n", "", ReportData.missing(), Severity.NONE);
        assertEquals(
                "Cortex code scan failed: the CLI did not write a JSON report (CLI exit code 1)", o.getErrorMessage());
    }

    @Test
    void exitZeroWithoutReportKeepsWarning() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", "", ReportData.missing(), Severity.NONE);
        assertFalse(o.isError());
        assertEquals(1, o.getWarnings().size());
    }

    @Test
    void exitOneWithReportIsCompleted() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(1, "", "", ReportData.fromJson("[]", null), Severity.NONE);
        assertFalse(o.isError());
    }

    @Test
    void pyInstallerLoadFailureGetsHint() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-glibc235-pyi-stdout.txt");
        CodeScanOutcome o = CodeScanOutcome.evaluate(2, out, "", ReportData.missing(), Severity.NONE);
        assertTrue(
                o.getErrorMessage()
                        .startsWith("Cortex code scan failed: [PYI-276:ERROR] Failed to load Python shared library"),
                o.getErrorMessage());
        assertTrue(o.getErrorMessage().contains("GLIBC_2.35"));
        assertTrue(o.getErrorMessage().endsWith(CodeScanOutcome.GLIBC_HINT));
    }

    @Test
    void tracebackParsing() {
        assertNull(CodeScanOutputParser.pythonCrashLine(new String[] {"no crash here"}));
        assertEquals("ValueError: bad", CodeScanOutputParser.pythonCrashLine(new String[] {
            "Traceback (most recent call last):",
            "  File \"x.py\", line 1, in <module>",
            "    raise ValueError('bad')",
            "ValueError: bad",
            "[PYI-791:ERROR] Failed to execute script"
        }));
        assertEquals("message without glibc", CodeScanOutcome.withHint("message without glibc"));
    }

    @Test
    void crlfOutputGivesTheSameReason() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-glibc236-crash-stdout.txt");
        String crlf = out.replace("\n", "\r\n");
        assertEquals(GLIBC_236_REASON, CodeScanOutputParser.extractErrorMessage(crlf));
        assertEquals(
                "Invalid repo-id format",
                CodeScanOutputParser.extractErrorMessage(
                        "x\r\nERROR: Invalid repo-id format\r\nERROR: exit code 2\r\n"));
    }
}
