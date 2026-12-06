package org.jenkinsci.plugins.cortexcloud.publisher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;
import org.jenkinsci.plugins.cortexcloud.publisher.CodeScanReport.Column;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParser;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParserTest;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;
import org.junit.jupiter.api.Test;

/** View-model methods the results page and build summary render: columns, status classes, unknown counts. */
class ReportViewModelTest {

    private static List<String> headers(CodeScanReport.Tab tab) {
        return tab.getColumns().stream().map(Column::getHeader).collect(Collectors.toList());
    }

    private static CodeScanReport codeReport(boolean passed) throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), null);
        return new CodeScanReport(1, "/ws", "o/r", "main", "upload", "HIGH", 0, passed, r, null);
    }

    @Test
    void columnsPerTabMatchTheFixture() throws Exception {
        CodeScanReport cs = codeReport(false);
        for (CodeScanReport.Tab tab : cs.getTabs()) {
            List<String> h = headers(tab);
            switch (tab.getId()) {
                case "sca":
                    // No KEV finding in the fixture: the KEV column is left out.
                    assertEquals(List.of("Severity", "CVE", "Package", "Fixed in", "CVSS", "File"), h);
                    break;
                case "secrets":
                    // No commit and no resource are kept for secrets.
                    assertEquals(List.of("Severity", "Title", "File:Line"), h);
                    break;
                case "iac":
                    assertEquals(List.of("Severity", "Title", "Resource", "File:Line", "Type"), h);
                    break;
                case "license":
                    assertEquals(List.of("Severity", "License", "Package", "Title", "File"), h);
                    break;
                default:
                    throw new AssertionError("unexpected tab " + tab.getId());
            }
            assertEquals("severity", tab.getColumns().get(0).getId());
        }
        assertEquals("fixed_in", Column.FIXED_IN.getId());
        assertEquals("file_line", Column.FILE_LINE.getId());
    }

    @Test
    void codeStatusClass() throws Exception {
        assertEquals("cx-status-pass", codeReport(true).getStatusClass());
        CodeScanReport failed = codeReport(false);
        assertEquals("cx-status-fail", failed.getStatusClass());
        failed.setUnstable(true);
        assertEquals("cx-status-unstable", failed.getStatusClass());
        CodeScanReport err = new CodeScanReport(1, "/ws", "o/r", null, "upload", "HIGH", 2, false, null, "boom");
        assertEquals("cx-status-error", err.getStatusClass());
    }

    @Test
    void imageStatusClass() {
        assertEquals("cx-status-pass", new ImageScanReport("a", 0, true, null).getStatusClass());
        assertEquals("cx-status-fail", new ImageScanReport("a", 0, false, null).getStatusClass());
        assertEquals("cx-status-fail", new ImageScanReport("a", 1, false, null).getStatusClass());
        assertEquals("cx-status-error", new ImageScanReport("a", 2, false, null).getStatusClass());
    }

    @Test
    void imageUnknownCountMakesChipsAddUpToTheTotal() {
        List<Vulnerability> v = List.of(
                Vulnerability.create().cve("CVE-1").severity("critical"),
                Vulnerability.create().cve("CVE-2").severity("low"),
                Vulnerability.create().cve("CVE-3").severity(""));
        List<Vulnerability> c = List.of(
                Vulnerability.create().title("root user"),
                Vulnerability.create().title("no healthcheck").severity("high"));
        ImageScanReport r = new ImageScanReport(
                "alpine", 0, true, CortexScanResult.fromFindings("alpine", "sha256:x", v, c, "", true));
        assertEquals(1, r.getCriticalCount());
        assertEquals(1, r.getHighCount());
        assertEquals(1, r.getLowCount());
        assertEquals(2, r.getUnknownCount());
        assertEquals(5, r.getFindingCount());
        assertEquals(
                r.getFindingCount(),
                r.getCriticalCount() + r.getHighCount() + r.getMediumCount() + r.getLowCount() + r.getUnknownCount());
        assertEquals(0, new ImageScanReport("alpine", 0, true, null).getUnknownCount());
    }

    @Test
    void complianceSeverityChip() {
        Vulnerability withCompliance = Vulnerability.create().title("t").complianceSeverity("Medium");
        assertEquals("MEDIUM", withCompliance.getDisplaySeverityLabel());
        assertEquals("medium", withCompliance.getDisplaySeverityClass());
        Vulnerability none = Vulnerability.create().title("t");
        assertEquals("UNKNOWN", none.getDisplaySeverityLabel());
        assertEquals("unknown", none.getDisplaySeverityClass());
        Vulnerability odd = Vulnerability.create().title("t").complianceSeverity("informational");
        assertEquals("INFORMATIONAL", odd.getDisplaySeverityLabel());
        assertEquals("unknown", odd.getDisplaySeverityClass());
    }
}
