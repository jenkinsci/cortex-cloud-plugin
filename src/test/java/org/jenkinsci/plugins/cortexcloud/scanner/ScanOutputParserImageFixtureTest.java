package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.publisher.ImageScanReport;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;
import org.junit.jupiter.api.Test;

/** Real {@code cortexcli image scan --output-format json} output for alpine:3.2. */
class ScanOutputParserImageFixtureTest {

    static String imageFixture(String name) throws IOException {
        try (InputStream in = ScanOutputParserImageFixtureTest.class.getResourceAsStream("image/" + name)) {
            assertNotNull(in, "missing fixture " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Regression for the published release: compliance rows showed Title
     * "Compliance". The CLI puts the name, rule and category in
     * xdm.finding.hidden_fields; it emits no compliance severity.
     */
    @Test
    void complianceFindingsUseHiddenFields() throws Exception {
        CortexScanResult r = ScanOutputParser.parse(imageFixture("image-scan-alpine-stdout.txt"));
        assertNotNull(r);
        ImageScanReport rep = new ImageScanReport("alpine:3.2", 0, true, r);
        assertEquals(4, rep.getVulnerabilityCount());
        List<Vulnerability> c = rep.getComplianceIssues();
        assertEquals(3, c.size());

        Vulnerability root = c.get(0);
        assertEquals("Docker container running with root user found", root.getTitle());
        assertEquals("Ensure that a user for the container has been created", root.getRuleName());
        assertEquals("00000000-0000-0000-0000-000000000041", root.getRuleId());
        assertEquals("CONFIGURATION", root.getCategory());
        assertTrue(root.getDescription().startsWith("Docker container running with the root user found"));
        assertEquals(
                "Docker container image without HEALTHCHECK instructions found",
                c.get(1).getTitle());
        assertEquals("Docker with setuid and setgid permissions found", c.get(2).getTitle());
        for (Vulnerability v : c) {
            assertNotEquals("Compliance", v.getTitle());
            assertEquals("Compliance", v.getType());
            // No severity in the CLI output: the column is hidden rather than shown empty.
            assertEquals("", v.getSeverity());
        }
        assertFalse(rep.isComplianceHasSeverity());
        assertTrue(rep.isComplianceHasCategory());
    }

    @Test
    void complianceTitleFallsBackToRuleNameThenType() {
        String out = "{\"asset_name\":\"x\",\"analysis\":[{\"type\":\"Compliance\",\"findings\":["
                + "{\"xdm.finding.hidden_fields\":{\"compliance.rule.name\":\"Rule only\"}},"
                + "{\"xdm.finding.normalized_fields\":{\"xdm.logic_id\":\"L-1\"}},"
                + "{\"xdm.finding.hidden_fields\":{\"compliance.finding.name\":\"N\","
                + "\"compliance.finding.severity\":\"high\"}}"
                + "]}]}";
        List<Vulnerability> c =
                ScanOutputParser.parse(out).getResults()[0].getEntityInfo().getComplianceIssues();
        assertEquals("Rule only", c.get(0).getTitle());
        assertEquals("Compliance", c.get(1).getTitle());
        assertEquals("L-1", c.get(1).getRuleId());
        assertEquals("N", c.get(2).getTitle());
        // A compliance severity is shown but not gated (same as main: only xdm.vulnerability.severity gates).
        assertEquals("", c.get(2).getSeverity());
        assertEquals("high", c.get(2).getDisplaySeverity());
    }

    @Test
    void criticalComplianceSeverityDoesNotGateImage() {
        String out = "{\"asset_name\":\"x\",\"analysis\":["
                + "{\"type\":\"Vulnerability\",\"findings\":[{\"xdm.finding.normalized_fields\":"
                + "{\"xdm.vulnerability.cve_id\":\"CVE-1\",\"xdm.vulnerability.severity\":\"high\"}}]},"
                + "{\"type\":\"Compliance\",\"findings\":[{\"xdm.finding.severity\":\"CRITICAL\","
                + "\"xdm.finding.hidden_fields\":{\"compliance.finding.name\":\"N\","
                + "\"compliance.finding.severity\":\"critical\"}}]}]}";
        CortexScanResult r = ScanOutputParser.parse(out);
        assertEquals(0, r.countBySeverity("critical"));
        ImageScanReport rep = new ImageScanReport("x", 0, true, r);
        assertEquals(0, rep.getCriticalCount());
        assertTrue(rep.isComplianceHasSeverity());
    }
}
