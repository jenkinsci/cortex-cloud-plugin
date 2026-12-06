package org.jenkinsci.plugins.cortexcloud.builder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutcome;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParser;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParserTest;
import org.jenkinsci.plugins.cortexcloud.scanner.ReportData;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/** Gating rules of the code step, without a Jenkins instance. */
class CodeGateTest {

    /** Fixture with 1 critical, 4 high and some medium/low findings; optionally some severities replaced. */
    private static CodeScanOutcome outcome(String from, String to) throws Exception {
        String json = CodeScanOutputParserTest.fixture("code-scan-upload.json");
        if (from != null) {
            json = json.replace(from, to);
        }
        CodeScanResult r = CodeScanOutputParser.parse(json, null);
        return CodeScanOutcome.evaluate(0, "", null, ReportData.ok(r), Severity.NONE);
    }

    @Test
    void breachFailsByDefault() throws Exception {
        CodeBuildScanner.GateDecision d = CodeBuildScanner.gate(outcome(null, null), Severity.HIGH, "o/r", true);
        assertFalse(d.passed());
        assertFalse(d.unstable());
        assertTrue(d.fails());
        assertEquals("Cortex: code scan of o/r has 5 finding(s) at or above the HIGH severity threshold", d.breach());
    }

    @Test
    void breachIsUnstableWhenNotFailingOnBreach() throws Exception {
        CodeBuildScanner.GateDecision d = CodeBuildScanner.gate(outcome(null, null), Severity.HIGH, "o/r", false);
        assertFalse(d.passed());
        assertTrue(d.unstable());
        assertFalse(d.fails());
    }

    @Test
    void noThresholdNeverGates() throws Exception {
        CodeBuildScanner.GateDecision d = CodeBuildScanner.gate(outcome(null, null), Severity.NONE, "o/r", true);
        assertTrue(d.passed());
        assertFalse(d.fails());
        assertNull(d.breach());
    }

    @Test
    void unknownAndEmptySeveritiesNeverGate() throws Exception {
        // The only CRITICAL finding gets an empty severity: nothing breaches CRITICAL.
        CodeScanOutcome empty = outcome("\"severity\": \"CRITICAL\"", "\"severity\": \"\"");
        CodeBuildScanner.GateDecision d = CodeBuildScanner.gate(empty, Severity.CRITICAL, "o/r", true);
        assertTrue(d.passed());
        assertFalse(d.fails());
        assertEquals(1, empty.unevaluated(Severity.CRITICAL));

        CodeScanOutcome info = outcome("\"severity\": \"CRITICAL\"", "\"severity\": \"INFO\"");
        assertTrue(CodeBuildScanner.gate(info, Severity.CRITICAL, "o/r", true).passed());
        assertEquals(1, info.unevaluated(Severity.CRITICAL));
    }
}
