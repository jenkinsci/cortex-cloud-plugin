package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/** Missing, empty, unparseable or detail-less reports must not pass a severity gate. */
class CodeScanGatingFailClosedTest {

    @Test
    void missingReportWithThresholdIsError() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.missing(), Severity.HIGH);
        assertTrue(o.isError());
        assertTrue(o.getErrorMessage().startsWith(CodeScanOutcome.NO_REPORT_MESSAGE));
    }

    @Test
    void emptyReportWithThresholdIsError() {
        assertTrue(CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson("   ", null), Severity.LOW)
                .isError());
    }

    @Test
    void unparseableReportWithThresholdIsError() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson("{{{", null), Severity.CRITICAL);
        assertTrue(o.isError());
        assertTrue(o.getErrorMessage().contains("could not be parsed"));
    }

    @Test
    void missingReportWithoutThresholdWarnsAndContinues() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.missing(), Severity.NONE);
        assertFalse(o.isError());
        assertEquals(0, o.getResult().getTotal());
        assertEquals(1, o.getWarnings().size());
        assertTrue(o.getWarnings().get(0).contains("did not write a JSON report"));
    }

    @Test
    void unparseableReportWithoutThresholdWarns() {
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson("{{{", null), Severity.NONE);
        assertFalse(o.isError());
        assertEquals(1, o.getWarnings().size());
    }

    @Test
    void cleanSummaryObjectPasses() throws Exception {
        String clean = CodeScanOutputParserTest.fixture("code-scan-clean.json");
        CodeScanResult r = CodeScanOutputParser.parse(clean, null);
        assertFalse(r.isCountsUnknown());
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(clean, null), Severity.HIGH);
        assertFalse(o.isError());
        assertTrue(o.getWarnings().isEmpty());
        assertEquals(0, o.getResult().getTotal());
    }

    @Test
    void summaryObjectWithFailuresIsNotClean() throws Exception {
        String json = "{\"failed\": 3, \"skipped\": 0, \"resource_count\": 7}";
        CodeScanResult r = CodeScanOutputParser.parse(json, null);
        assertTrue(r.isCountsUnknown());
        assertEquals(3, r.getUnlistedFailed());

        CodeScanOutcome gated = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(json, null), Severity.MEDIUM);
        assertTrue(gated.isError());
        assertTrue(gated.getErrorMessage().contains("3 failed check(s)"));

        CodeScanOutcome ungated = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(json, null), Severity.NONE);
        assertFalse(ungated.isError());
        assertEquals(1, ungated.getWarnings().size());
    }

    @Test
    void summaryObjectWithoutFailedFieldIsClean() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse("{\"resource_count\": 4}", null);
        assertFalse(r.isCountsUnknown());
        assertEquals(0, r.getTotal());
    }

    @Test
    void blockSummaryFailedWithoutFindingsIsUnknown() throws Exception {
        String json =
                "[{\"check_type\":\"terraform\",\"results\":{\"failed_checks\":[]}," + "\"summary\":{\"failed\":2}}]";
        assertTrue(CodeScanOutputParser.parse(json, null).isCountsUnknown());
        assertTrue(CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(json, null), Severity.HIGH)
                .isError());
    }

    @Test
    void exitOneWithoutReportIsAlwaysErrorWhenGating() {
        assertTrue(CodeScanOutcome.evaluate(1, "", null, ReportData.missing(), Severity.LOW)
                .isError());
    }
}
