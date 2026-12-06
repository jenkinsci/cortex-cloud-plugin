package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/** Plain {@code ERROR: <msg>} lines in code scan CLI output. */
class CliErrorLineTest {

    @Test
    void realTimeoutLineIsTheReason() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-timeout-stdout.txt");
        assertEquals("scan timed out after 1s", CodeScanOutputParser.extractErrorMessage(out));
        CodeScanOutcome o = CodeScanOutcome.evaluate(2, out, null, ReportData.missing(), Severity.NONE);
        assertTrue(o.isError());
        assertEquals("Cortex code scan failed: scan timed out after 1s (CLI exit code 2)", o.getErrorMessage());
        // Same line on stderr.
        o = CodeScanOutcome.evaluate(2, "", out, ReportData.missing(), Severity.NONE);
        assertEquals("Cortex code scan failed: scan timed out after 1s (CLI exit code 2)", o.getErrorMessage());
    }

    @Test
    void genericExitLinesAreIgnored() {
        assertNull(CodeScanOutputParser.extractErrorMessage("ERROR: exit code 1\n"));
        assertNull(CodeScanOutputParser.extractErrorMessage("ERROR: exit status 2\n"));
        assertNull(CodeScanOutputParser.extractErrorMessage("ERROR: process exited with error: exit status 2\n"));
        // A real reason earlier in the output wins over a trailing generic line.
        assertEquals(
                "scan timed out after 1s",
                CodeScanOutputParser.extractErrorMessage(
                        "ERROR: scan timed out after 1s\nERROR: process exited with error: exit status 2\n"));
    }

    @Test
    void errorMarkerStillWinsOverPlainErrorLine() {
        String out = "ERROR: scan timed out after 1s\n"
                + "{\"level\":\"error\",\"message\":\"an error occurred: Invalid repo-id format\"}\n";
        assertEquals("Invalid repo-id format", CodeScanOutputParser.extractErrorMessage(out));
    }

    @Test
    void plainErrorLineWinsOverBracketError() {
        String out = "[ERROR] something generic\nERROR: scan timed out after 1s\n";
        assertEquals("scan timed out after 1s", CodeScanOutputParser.extractErrorMessage(out));
    }
}
