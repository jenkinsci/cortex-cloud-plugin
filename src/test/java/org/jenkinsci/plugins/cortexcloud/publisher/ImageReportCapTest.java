package org.jenkinsci.plugins.cortexcloud.publisher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Run;
import java.util.ArrayList;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Image findings are capped in build.xml with exact counts; raw output is not stored. */
@WithJenkins
class ImageReportCapTest {

    static CortexScanResult big(int vulns, int compliance) {
        List<Vulnerability> v = new ArrayList<>();
        String[] sev = {"critical", "high", "medium", "low"};
        for (int i = 0; i < vulns; i++) {
            v.add(Vulnerability.create().cve("CVE-2024-" + (10000 + i)).severity(sev[i % 4]));
        }
        List<Vulnerability> c = new ArrayList<>();
        for (int i = 0; i < compliance; i++) {
            c.add(Vulnerability.create().title("rule " + i));
        }
        return CortexScanResult.fromFindings("alpine:3.19", "sha256:x", v, c, "", true);
    }

    @Test
    void capsAtOneThousandAndKeepsExactCounts() {
        ImageScanReport r = new ImageScanReport("alpine:3.19", 0, true, big(1500, 1200));
        assertEquals(1500, r.getVulnerabilityCount());
        assertEquals(1000, r.getVulnerabilitiesShownCount());
        assertTrue(r.isVulnerabilitiesTruncated());
        assertEquals(1200, r.getComplianceIssueCount());
        assertEquals(1000, r.getComplianceShownCount());
        assertTrue(r.isComplianceTruncated());
        assertEquals(375, r.getCriticalCount());
        assertEquals(375, r.getLowCount());

        // Counts survive XStream.
        ImageScanReport back = (ImageScanReport) Run.XSTREAM2.fromXML(Run.XSTREAM2.toXML(r));
        assertEquals(1500, back.getVulnerabilityCount());
        assertEquals(1000, back.getVulnerabilities().size());
        assertEquals(375, back.getHighCount());
    }

    @Test
    void smallReportIsNotTruncated() {
        ImageScanReport r = new ImageScanReport("a", 0, true, big(3, 2));
        assertEquals(3, r.getVulnerabilityCount());
        assertFalse(r.isVulnerabilitiesTruncated());
        assertFalse(r.isComplianceTruncated());
    }

    @Test
    void pageShowsTruncationNotes(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        ScanResultAction.forRun(b).addImageReport(new ImageScanReport("alpine:3.19", 0, true, big(1001, 1002)));
        b.save();
        String page = j.createWebClient()
                .getPage(b, "cortexCloudScan")
                .getWebResponse()
                .getContentAsString();
        assertTrue(page.contains("Showing the first 1000 of 1001 vulnerabilities."));
        assertTrue(page.contains("Showing the first 1000 of 1002 compliance issues."));
        String buildXml = new String(
                java.nio.file.Files.readAllBytes(new java.io.File(b.getRootDir(), "build.xml").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(buildXml.contains("rawOutput"));
        assertFalse(buildXml.contains("CVE-2024-11000")); // index 1000, beyond the cap
        assertTrue(buildXml.contains("CVE-2024-10999"));
    }
}
