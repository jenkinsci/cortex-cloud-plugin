package org.jenkinsci.plugins.cortexcloud.publisher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Run;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jenkinsci.plugins.cortexcloud.scanner.CliNotices;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParser;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParserTest;
import org.jenkinsci.plugins.cortexcloud.scanner.ScanOutputParser;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Tests for {@link ScanResultAction}: status labels, one action holding image and
 * code scans, and loading builds recorded by the published plugin.
 */
@WithJenkins
class ScanResultActionTest {

    private static ScanResultAction action(int exitCode, boolean passed) {
        return new ScanResultAction("myrepo/app:1.0", exitCode, passed, null, "");
    }

    // ---- Status labels (single image scan) ----

    @Test
    void passedLabel() {
        ScanResultAction a = action(0, true);
        assertTrue(a.isPassed());
        assertEquals("PASSED", a.getStatusLabel());
    }

    @Test
    void severityFailureLabelWhenExitZeroButNotPassed() {
        // CLI passed (exit 0) but the plugin failed the build on a severity threshold.
        ScanResultAction a = action(0, false);
        assertFalse(a.isPassed());
        assertEquals("FAILED (severity)", a.getStatusLabel());
    }

    @Test
    void policyFailureLabelForExitOne() {
        ScanResultAction a = action(1, false);
        assertEquals("FAILED (policy)", a.getStatusLabel());
    }

    @Test
    void errorLabelForOtherExitCodes() {
        assertEquals("ERROR", action(2, false).getStatusLabel());
        assertEquals("ERROR", action(137, false).getStatusLabel());
    }

    @Test
    void safeDefaultsWhenNoParsedResult() {
        ScanResultAction a = action(0, true);
        assertFalse(a.hasResult());
        assertEquals(0, a.getVulnerabilityCount());
        assertEquals(0, a.getComplianceIssueCount());
        assertEquals("", a.getConsoleUrl());
    }

    // ---- Compatibility with builds recorded by the published plugin ----

    /** ScanResultAction XML copied from a real build.xml written by the published plugin. */
    private static String publishedActionXml() throws Exception {
        try (InputStream in =
                ScanResultActionTest.class.getResourceAsStream("published-12.v15e9985a_0545-action.xml")) {
            assertNotNull(in, "missing fixture");
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return xml.substring(xml.indexOf("<org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction"));
        }
    }

    @Test
    void publishedActionLoadsAsOneImageScan() throws Exception {
        ScanResultAction a = (ScanResultAction) Run.XSTREAM2.fromXML(publishedActionXml());
        List<ImageScanReport> images = a.getImages();
        assertEquals(1, images.size());
        assertFalse(a.hasCodeScans());

        ImageScanReport img = images.get(0);
        assertEquals("alpine:3.2", img.getScanTarget());
        assertEquals(0, img.getExitCode());
        assertTrue(img.isPassed());
        assertEquals("PASSED", img.getStatusLabel());
        assertTrue(img.hasResult());
        assertEquals(4, img.getVulnerabilityCount());
        assertEquals(3, img.getComplianceIssueCount());
        assertEquals(1, img.getCriticalCount());
        assertEquals(2, img.getHighCount());
        assertEquals(1, img.getMediumCount());
        assertEquals("", img.getConsoleUrl());
        assertEquals("CVE-2016-2148", img.getVulnerabilities().get(0).getCve());

        // Legacy single-scan getters still answer from the migrated report.
        assertEquals("alpine:3.2", a.getScanTarget());
        assertEquals(4, a.getVulnerabilityCount());

        // Re-saved with the small legacy fields (rollback) but no legacy result / rawOutput,
        // and loads the same again without a duplicate image.
        String xml = Run.XSTREAM2.toXML(a);
        assertFalse(xml.contains("<rawOutput>"));
        assertTrue(xml.contains(
                "\n  <scanTarget>alpine:3.2</scanTarget>\n  <exitCode>0</exitCode>\n" + "  <passed>true</passed>"));
        assertFalse(xml.contains("\n  <result"));
        ScanResultAction again = (ScanResultAction) Run.XSTREAM2.fromXML(xml);
        assertEquals(1, again.getImages().size());
        assertEquals(4, again.getImages().get(0).getVulnerabilityCount());
    }

    // ---- Rollback-friendly persistence ----

    private static final String SRA = "org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction";

    private static ScanResultAction load(String body) {
        return (ScanResultAction) Run.XSTREAM2.fromXML("<" + SRA + ">" + body + "</" + SRA + ">");
    }

    @Test
    void newStyleWritesLegacyFieldsAndReloadsWithoutDuplicates() throws Exception {
        ScanResultAction a = new ScanResultAction();
        CodeScanResult r =
                CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), "workspace");
        a.addCodeReport(new CodeScanReport(1, "/ws", "owner/repo", "main", "upload", "HIGH", 0, false, r, null));
        String xml = Run.XSTREAM2.toXML(a);
        // Code scan only: legacy fields come from the code scan.
        assertTrue(xml.contains(
                "\n  <scanTarget>owner/repo</scanTarget>\n  <exitCode>0</exitCode>\n" + "  <passed>false</passed>"));
        assertFalse(xml.contains("\n  <result"));
        ScanResultAction once = (ScanResultAction) Run.XSTREAM2.fromXML(xml);
        assertEquals(0, once.getImages().size());
        assertEquals(1, once.getCodeScans().size());

        // An image scan takes over the legacy fields.
        a.addImageReport(new ImageScanReport("alpine:3.19", 1, false, null));
        xml = Run.XSTREAM2.toXML(a);
        assertTrue(xml.contains(
                "\n  <scanTarget>alpine:3.19</scanTarget>\n  <exitCode>1</exitCode>\n" + "  <passed>false</passed>"));
        ScanResultAction first = (ScanResultAction) Run.XSTREAM2.fromXML(xml);
        String xml2 = Run.XSTREAM2.toXML(first);
        ScanResultAction second = (ScanResultAction) Run.XSTREAM2.fromXML(xml2);
        assertEquals(xml, xml2);
        assertEquals(xml2, Run.XSTREAM2.toXML(second));
        assertEquals(1, second.getImages().size());
        assertEquals(1, second.getCodeScans().size());
        assertEquals("FAILED (policy)", second.getImages().get(0).getStatusLabel());
    }

    @Test
    void codeOnlyLegacyTargetFallsBackToDirectory() {
        ScanResultAction a = new ScanResultAction();
        a.addCodeReport(new CodeScanReport(1, "/ws/src", null, null, "no-upload", "NONE", 0, true, null, null));
        assertTrue(Run.XSTREAM2.toXML(a).contains("\n  <scanTarget>/ws/src</scanTarget>"));
    }

    @Test
    void legacyPolicyFailureLoads() {
        ScanResultAction a = load("<scanTarget>app:1</scanTarget><exitCode>1</exitCode><passed>false</passed>");
        assertEquals(1, a.getImages().size());
        assertEquals("FAILED (policy)", a.getImages().get(0).getStatusLabel());
        assertFalse(a.isPassed());
    }

    @Test
    void legacySeverityFailureLoads() {
        ScanResultAction a = load("<scanTarget>app:1</scanTarget><exitCode>0</exitCode><passed>false</passed>");
        assertEquals("FAILED (severity)", a.getImages().get(0).getStatusLabel());
    }

    @Test
    void legacyWithoutScanTargetLoads() {
        ScanResultAction a = load("<exitCode>2</exitCode><passed>false</passed>");
        assertEquals(1, a.getImages().size());
        assertEquals("", a.getImages().get(0).getScanTarget());
        assertEquals("ERROR", a.getImages().get(0).getStatusLabel());
    }

    @Test
    void legacyEntityWithoutFindingListsLoads() {
        ScanResultAction a = load("<scanTarget>app:1</scanTarget><exitCode>0</exitCode><passed>true</passed>"
                + "<result><results><org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult_-Result>"
                + "<entityInfo><id>sha256:x</id></entityInfo>"
                + "</org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult_-Result></results></result>");
        ImageScanReport img = a.getImages().get(0);
        assertTrue(img.hasResult());
        assertEquals(0, img.getVulnerabilityCount());
        assertEquals(0, img.getComplianceIssueCount());
        assertEquals(0, img.getCriticalCount());
        assertTrue(img.getVulnerabilities().isEmpty());
    }

    @Test
    void emptyActionLoads() {
        ScanResultAction a = (ScanResultAction) Run.XSTREAM2.fromXML("<" + SRA + "/>");
        assertTrue(a.getImages().isEmpty());
        assertTrue(a.getCodeScans().isEmpty());
        assertTrue(a.isPassed());
        assertEquals("", a.getScanTarget());
        assertFalse(Run.XSTREAM2.toXML(a).contains("<scanTarget>"));
    }

    @Test
    void legacyWithoutPassedLoadsAsNotPassed() {
        ScanResultAction a = load("<scanTarget>app:1</scanTarget><exitCode>0</exitCode>");
        assertEquals(1, a.getImages().size());
        assertFalse(a.getImages().get(0).isPassed());
    }

    /** Builds from the published plugin hold one action per image step. */
    @Test
    void twoLegacyActionsInOneBuild(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        File buildXml = new File(b.getRootDir(), "build.xml");
        String xml = Files.readString(buildXml.toPath(), StandardCharsets.UTF_8);
        String one = "<" + SRA + "><scanTarget>first:1</scanTarget><exitCode>0</exitCode><passed>true</passed>"
                + "<rawOutput></rawOutput></" + SRA + ">";
        String two = "<" + SRA + "><scanTarget>second:2</scanTarget><exitCode>1</exitCode><passed>false</passed>"
                + "<rawOutput></rawOutput></" + SRA + ">";
        xml = xml.replaceFirst("<actions>", "<actions>\n" + one + "\n" + two);
        Files.writeString(buildXml.toPath(), xml, StandardCharsets.UTF_8);
        b.reload();

        FreeStyleBuild loaded = p.getBuildByNumber(b.getNumber());
        List<ScanResultAction> actions = loaded.getActions(ScanResultAction.class);
        assertEquals(2, actions.size());
        assertEquals("first:1", actions.get(0).getImages().get(0).getScanTarget());
        assertEquals("second:2", actions.get(1).getImages().get(0).getScanTarget());
        assertSame(actions.get(0), ScanResultAction.forRun(loaded));

        JenkinsRule.WebClient wc = j.createWebClient();
        String buildPage =
                wc.getPage(loaded).asNormalizedText().replace('\u00a0', ' ').replaceAll(" +", " ");
        // The build page shows both summaries.
        assertTrue(buildPage.contains("Cortex Cloud Image Scan: PASSED"));
        assertTrue(buildPage.contains("first:1"));
        assertTrue(buildPage.contains("Cortex Cloud Image Scan: FAILED (policy)"));
        assertTrue(buildPage.contains("second:2"));
        // Both share the URL name, so the results page shows the first action (same as the published plugin).
        String page = wc.getPage(loaded, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("first:1"));
        assertFalse(page.contains("second:2"));
    }

    @Test
    void publishedErrorActionWithoutResultLoads() {
        // d-pipeline-badimage #1 as written by the published plugin (no <result>).
        String xml =
                "<org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction plugin=\"cortex-cloud@12.v15e9985a_0545\">"
                        + "<scanTarget>nonexistent-repo-xyz/doesnotexist:0.0.0</scanTarget>"
                        + "<exitCode>2</exitCode><passed>false</passed><rawOutput>x</rawOutput>"
                        + "</org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction>";
        ScanResultAction a = (ScanResultAction) Run.XSTREAM2.fromXML(xml);
        assertEquals(1, a.getImages().size());
        assertEquals("ERROR", a.getImages().get(0).getStatusLabel());
        assertFalse(a.getImages().get(0).hasResult());
        assertFalse(a.isPassed());
    }

    @Test
    void publishedBuildXmlRendersOneImageSection(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);

        // Inject the published action into the build's build.xml, then reload from disk.
        File buildXml = new File(b.getRootDir(), "build.xml");
        String xml = Files.readString(buildXml.toPath(), StandardCharsets.UTF_8);
        String action = publishedActionXml();
        // Also give it a console URL and a hostile CVE link to check that hrefs are filtered.
        action = action.replace("<consoleUrl></consoleUrl>", "<consoleUrl>javascript:alert(1)</consoleUrl>")
                .replace(
                        "<link>https://nvd.nist.gov/vuln/detail/CVE-2016-6301</link>",
                        "<link>javascript:alert(2)</link>");
        xml = xml.replaceFirst("<actions>", "<actions>\n" + java.util.regex.Matcher.quoteReplacement(action));
        Files.writeString(buildXml.toPath(), xml, StandardCharsets.UTF_8);
        b.reload();

        FreeStyleBuild loaded = p.getBuildByNumber(b.getNumber());
        assertEquals(1, loaded.getActions(ScanResultAction.class).size());
        ScanResultAction a = loaded.getAction(ScanResultAction.class);
        assertNotNull(a);
        assertEquals(1, a.getImages().size());
        assertEquals("", a.getImages().get(0).getConsoleUrl());

        JenkinsRule.WebClient wc = j.createWebClient();
        String html = wc.getPage(loaded, "cortexCloudScan").getWebResponse().getContentAsString();
        String page = wc.getPage(loaded, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("Image Scan"));
        assertFalse(page.contains("Code Scan"));
        assertEquals(1, countOccurrences(html, "<h2>Image Scan</h2>"));
        assertTrue(page.contains("alpine:3.2"));
        assertTrue(page.contains("Vulnerabilities (4)"));
        assertTrue(page.contains("Compliance issues (3)"));
        assertTrue(page.contains("CVE-2016-2148"));
        assertTrue(html.contains("href=\"https://nvd.nist.gov/vuln/detail/CVE-2016-2148\""));
        assertFalse(html.contains("javascript:alert"));
        assertFalse(page.contains("View in Cortex"));

        String buildPage =
                wc.getPage(loaded).asNormalizedText().replace('\u00a0', ' ').replaceAll(" +", " ");
        assertTrue(buildPage.contains("Cortex Cloud Image Scan: PASSED"));
        assertTrue(buildPage.contains("(4 vulnerabilities, 3 compliance issues)"));
    }

    private static int countOccurrences(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    // ---- One action for image + code scans ----

    @Test
    void oneActionHoldsImageAndCodeScans(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);

        ScanResultAction a = ScanResultAction.forRun(b);
        assertSame(a, ScanResultAction.forRun(b));

        a.addImageReport(new ImageScanReport("alpine:3.2", 0, true, null));
        CodeScanResult r =
                CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), "workspace");
        int idx = a.reserveCodeIndex();
        a.addCodeReport(new CodeScanReport(idx, "/ws", "owner/repo", "main", "upload", "HIGH", 0, false, r, null));
        a.addCodeReport(new CodeScanReport(
                a.reserveCodeIndex(),
                "/ws",
                "owner/repo",
                null,
                "upload",
                "NONE",
                2,
                false,
                null,
                "Cortex code scan failed: boom"));
        b.save();

        assertEquals(1, b.getActions(ScanResultAction.class).size());
        assertEquals(1, a.getImages().size());
        assertEquals(2, a.getCodeScans().size());
        assertFalse(a.isPassed());

        CodeScanReport cs = a.getCodeScans().get(0);
        assertEquals(1, cs.getIndex());
        assertEquals(11, cs.getTotal());
        assertEquals(4, cs.getTabs().size());
        assertEquals("iac", cs.getTabs().get(0).getId());
        assertTrue(cs.getTabs().get(0).isFirst());
        assertEquals("CRITICAL", cs.getTabs().get(2).getFindings().get(0).getSeverity());
        assertEquals("FAILED: 5 findings at or above HIGH", cs.getStatusLabel());
        assertEquals("FAILED: 5 at or above HIGH", cs.getSummaryLabel());
        assertEquals("ERROR: boom", a.getCodeScans().get(1).getStatusLabel());
        assertEquals(2, a.getCodeScans().get(1).getIndex());

        // Survives a reload from disk.
        FreeStyleBuild reloaded = p.getBuildByNumber(b.getNumber());
        reloaded.reload();
        ScanResultAction loaded = reloaded.getAction(ScanResultAction.class);
        assertNotNull(loaded);
        assertEquals(1, loaded.getImages().size());
        assertEquals(2, loaded.getCodeScans().size());
        assertEquals(11, loaded.getCodeScans().get(0).getTotal());

        // Results page and build page render.
        JenkinsRule.WebClient wc = j.createWebClient();
        String page = wc.getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("Image Scan"));
        assertTrue(page.contains("Code Scan"));
        assertTrue(page.contains("Open in Cortex Cloud"));
        assertTrue(page.contains("boom"));
        // Stylesheet is linked under the plugin short name and actually served.
        String html = wc.getPage(b, "cortexCloudScan").getWebResponse().getContentAsString();
        assertTrue(html.contains(">SCA<span class=\"cx-count\">"));
        assertTrue(html.contains("/plugin/cortex-cloud/css/cortex-scan.css"));
        assertEquals(
                200,
                wc.goTo("plugin/cortex-cloud/css/cortex-scan.css", "text/css")
                        .getWebResponse()
                        .getStatusCode());
        // No inline JavaScript (CSP).
        assertFalse(html.contains("onclick"));
        String body = html.substring(html.indexOf("<h1>Cortex Cloud Scan</h1>"), html.lastIndexOf("</table>"));
        assertFalse(body.contains("<script"));

        String buildPage =
                wc.getPage(b).asNormalizedText().replace('\u00a0', ' ').replaceAll(" +", " ");
        assertTrue(buildPage.contains("Cortex Cloud Code Scan:"));
        assertTrue(buildPage.contains("Cortex Cloud Image Scan:"));
        assertTrue(buildPage.contains("11 findings"));
        assertTrue(buildPage.contains("Cortex Cloud Code Scan: FAILED: 5 at or above HIGH"));
        // Status is the first row of the code summary table.
        String codeMeta = html.substring(html.indexOf("cx-meta-code"));
        assertTrue(codeMeta.indexOf(">Status<") < codeMeta.indexOf(">Repository<"));
        assertTrue(page.contains("FAILED: 5 findings at or above HIGH"));

        // Per-tab columns. The fixture has no KEV finding and no commit, so those columns are hidden.
        assertTrue(html.contains(
                "<th>Severity</th><th>CVE</th><th>Package</th><th>Fixed in</th><th>CVSS</th><th>File</th>"));
        assertTrue(html.contains("<th>Severity</th><th>Title</th><th>File:Line</th></tr>"));
        assertTrue(html.contains("<th>Severity</th><th>Title</th><th>Resource</th><th>File:Line</th><th>Type</th>"));
        assertFalse(html.contains("<th>KEV</th>"));
        assertFalse(html.contains("<th>Commit</th>"));
        // IaC titles drop the CLI's trailing "misconfiguration detected in code".
        assertTrue(page.contains("Last USER is root"));
        assertFalse(page.contains("misconfiguration detected in code"));
        assertTrue(cs.getTabs().get(0).getFindings().stream()
                .anyMatch(f -> f.getTitle().endsWith(" misconfiguration detected in code")));
    }

    @Test
    void scaSortedBySeverityThenCvss() throws Exception {
        CodeScanResult r =
                CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), "workspace");
        CodeScanReport cs = new CodeScanReport(1, "/ws/src", "o/r", null, "upload", "NONE", 0, true, r, null);
        for (CodeScanReport.Tab t : cs.getTabs()) {
            if (!t.isSca()) {
                continue;
            }
            List<CodeFinding> f = t.getFindings();
            for (int i = 1; i < f.size(); i++) {
                int a = f.get(i - 1).getSeverityLevel().ordinal();
                int b = f.get(i).getSeverityLevel().ordinal();
                assertTrue(a >= b);
                if (a == b) {
                    assertTrue(f.get(i - 1).getCvssScore() >= f.get(i).getCvssScore());
                }
            }
        }
    }

    @Test
    void codeStatusLabels() throws Exception {
        CodeScanResult r =
                CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), "workspace");
        assertEquals(
                "PASSED",
                new CodeScanReport(1, "/ws", "o/r", null, "upload", "NONE", 0, true, r, null).getStatusLabel());
        CodeScanReport medium = new CodeScanReport(1, "/ws", "o/r", null, "upload", "MEDIUM", 0, false, r, null);
        assertEquals("FAILED: 7 findings at or above MEDIUM", medium.getStatusLabel());
        assertEquals("FAILED: 7 at or above MEDIUM", medium.getSummaryLabel());
        medium.setUnstable(true);
        assertEquals("UNSTABLE: 7 findings at or above MEDIUM", medium.getStatusLabel());
        assertEquals("UNSTABLE: 7 at or above MEDIUM", medium.getSummaryLabel());
        // Failed only on unrecognized severities.
        CodeScanReport unknown = new CodeScanReport(1, "/ws", "o/r", null, "upload", "CRITICAL", 0, false, null, null);
        unknown.setUnevaluatedCount(2);
        assertEquals("FAILED: 2 with an unrecognized severity", unknown.getStatusLabel());
        // Errors: short message without prefix and exit code; the build page says ERROR.
        CodeScanReport err = new CodeScanReport(
                1,
                "/ws",
                "o/r",
                null,
                "upload",
                "HIGH",
                2,
                false,
                null,
                "Cortex code scan failed: boom (CLI exit code 2)");
        assertEquals("ERROR: boom", err.getStatusLabel());
        assertEquals("ERROR", err.getSummaryLabel());
        String longMessage = "Cortex: " + "x".repeat(500);
        assertTrue(new CodeScanReport(1, "/ws", "o/r", null, "upload", "HIGH", 2, false, null, longMessage)
                        .getStatusLabel()
                        .length()
                < 140);
    }

    @Test
    void imageSummaryLabelIncludesThresholdReason() {
        CortexScanResult result =
                ScanOutputParser.parse("{\"asset_name\":\"a\",\"analysis\":[{\"type\":\"Vulnerability\","
                        + "\"findings\":[" + vuln("CVE-1", "critical") + "," + vuln("CVE-2", "high") + ","
                        + vuln("CVE-3", "low") + "]}]}");
        assertNotNull(result);
        ImageScanReport breach = new ImageScanReport("a", 0, false, result);
        breach.setSeverityThreshold("HIGH");
        assertEquals("FAILED: 2 at or above HIGH", breach.getSummaryLabel());
        assertEquals("FAILED (severity)", breach.getStatusLabel());
        // Old builds (no threshold recorded) and policy failures keep the existing labels.
        assertEquals("FAILED (severity)", new ImageScanReport("a", 0, false, result).getSummaryLabel());
        ImageScanReport policy = new ImageScanReport("a", 1, false, result);
        policy.setSeverityThreshold("HIGH");
        assertEquals("FAILED (policy)", policy.getSummaryLabel());
        assertEquals(
                "CRITICAL",
                result.getResults()[0]
                        .getEntityInfo()
                        .getVulnerabilities()
                        .get(0)
                        .getSeverityLabel());
        assertEquals(
                "critical",
                result.getResults()[0]
                        .getEntityInfo()
                        .getVulnerabilities()
                        .get(0)
                        .getSeverityClass());
        assertEquals(
                "unknown", new Vulnerability().severity("x\" onmouseover=\"y").getSeverityClass());
        assertEquals("UNKNOWN", new Vulnerability().getSeverityLabel());
    }

    private static String vuln(String cve, String severity) {
        return "{\"xdm.finding.normalized_fields\":{\"xdm.vulnerability.cve_id\":\"" + cve
                + "\",\"xdm.vulnerability.severity\":\"" + severity + "\"}}";
    }

    @Test
    void iacTitleSuffixIsHiddenAndEmptyColumnsAreDropped() {
        CodeFinding iac = CodeFinding.create()
                .category(org.jenkinsci.plugins.cortexcloud.shared.CodeCategory.IAC)
                .title("Last USER is root misconfiguration detected in code")
                .severity("HIGH");
        assertEquals("Last USER is root", iac.getDisplayTitle());
        assertEquals("Last USER is root misconfiguration detected in code", iac.getTitle());
        assertEquals(
                " misconfiguration detected in code",
                CodeFinding.create().title(" misconfiguration detected in code").getDisplayTitle());
        CodeScanResult r = new CodeScanResult(List.of(iac), null, CodeScanResult.MAX_FINDINGS_PER_CATEGORY);
        CodeScanReport.Tab tab = new CodeScanReport(1, "/ws", "o/r", null, "upload", "NONE", 0, true, r, null)
                .getTabs()
                .get(0);
        assertFalse(tab.isHasResource());
        assertFalse(tab.isHasType());
        assertFalse(tab.isHasCommit());
        assertFalse(tab.isHasKev());
        iac.resource("aws_s3_bucket.b").checkType("TERRAFORM");
        assertTrue(tab.isHasResource());
        assertTrue(tab.isHasType());
    }

    @Test
    void displayDirectory() {
        CodeScanReport old = new CodeScanReport(1, "/ws/src", "o/r", null, "upload", "NONE", 0, true, null, null);
        assertEquals("/ws/src", old.getDisplayDirectory());
        old.setRelativeDirectory(".");
        assertEquals(".", old.getDisplayDirectory());
        old.setRelativeDirectory("./src/");
        assertEquals("src", old.getDisplayDirectory());
        old.setRelativeDirectory("");
        assertEquals(".", old.getDisplayDirectory());
    }

    /** An aggregate saved with plain ArrayList fields is converted to copy-on-write lists. */
    @Test
    void arrayListFieldsConvertToCopyOnWrite() throws Exception {
        String xml = "<org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction>"
                + "<images class=\"java.util.ArrayList\">"
                + "<org.jenkinsci.plugins.cortexcloud.publisher.ImageScanReport>"
                + "<scanTarget>alpine:3.19</scanTarget><exitCode>1</exitCode><passed>false</passed>"
                + "</org.jenkinsci.plugins.cortexcloud.publisher.ImageScanReport>"
                + "</images>"
                + "<codeScans class=\"java.util.ArrayList\"/>"
                + "</org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction>";
        ScanResultAction a = (ScanResultAction) Run.XSTREAM2.fromXML(xml);
        assertEquals(1, a.getImages().size());
        assertEquals("alpine:3.19", a.getImages().get(0).getScanTarget());
        Field f = ScanResultAction.class.getDeclaredField("images");
        f.setAccessible(true);
        assertTrue(f.get(a) instanceof CopyOnWriteArrayList);
        Field c = ScanResultAction.class.getDeclaredField("codeScans");
        c.setAccessible(true);
        assertTrue(c.get(a) instanceof CopyOnWriteArrayList);
        ScanResultAction again = (ScanResultAction) Run.XSTREAM2.fromXML(Run.XSTREAM2.toXML(a));
        assertEquals(1, again.getImages().size());
    }

    @Test
    void concurrentAddsWhileSerializing() throws Exception {
        int threads = 8;
        int perThread = 100;
        ScanResultAction a = new ScanResultAction();
        Set<Integer> indexes = ConcurrentHashMap.newKeySet();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        a.addImageReport(new ImageScanReport("img" + id + "-" + i, 0, true, null));
                        indexes.add(a.reserveCodeIndex());
                        a.addCodeReport(new CodeScanReport(
                                0, "/ws", "o/r", null, "upload", "NONE", 0, true, CodeScanResult.empty(), null));
                    }
                    return null;
                }));
            }
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 50; i++) {
                    Run.XSTREAM2.toXML(a); // must not throw ConcurrentModificationException
                }
                return null;
            }));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads * perThread, a.getImages().size());
        assertEquals(threads * perThread, a.getCodeScans().size());
        // Every reserved index is unique.
        assertEquals(threads * perThread, indexes.size());
        ScanResultAction again = (ScanResultAction) Run.XSTREAM2.fromXML(Run.XSTREAM2.toXML(a));
        assertEquals(threads * perThread, again.getImages().size());
        assertEquals(threads * perThread, again.getCodeScans().size());
    }

    @Test
    void deserializedActionAcceptsReports() {
        ScanResultAction a = new ScanResultAction();
        a.addImageReport(new ImageScanReport("img", 0, true, null));
        ScanResultAction again = (ScanResultAction) Run.XSTREAM2.fromXML(Run.XSTREAM2.toXML(a));
        again.addImageReport(new ImageScanReport("img2", 1, false, null));
        again.addCodeReport(
                new CodeScanReport(1, "/ws", "o/r", null, "upload", "NONE", 0, true, CodeScanResult.empty(), null));
        assertEquals(2, again.getImages().size());
        assertEquals(1, again.getCodeScans().size());
        assertEquals(2, again.reserveCodeIndex());
    }

    @Test
    void forRunFromParallelThreadsAttachesOneAction(JenkinsRule j) throws Exception {
        FreeStyleBuild b = j.buildAndAssertSuccess(j.createFreeStyleProject());
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ScanResultAction>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    ScanResultAction a = ScanResultAction.forRun(b);
                    a.addImageReport(new ImageScanReport("img", 0, true, null));
                    return a;
                }));
            }
            start.countDown();
            ScanResultAction first = futures.get(0).get(60, TimeUnit.SECONDS);
            for (Future<ScanResultAction> f : futures) {
                assertSame(first, f.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, b.getActions(ScanResultAction.class).size());
        assertEquals(threads, b.getAction(ScanResultAction.class).getImages().size());
    }

    @Test
    void scaSkippedNoticeRenders(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        ScanResultAction a = ScanResultAction.forRun(b);
        CodeScanReport cs = new CodeScanReport(
                a.reserveCodeIndex(),
                "/ws",
                "owner/repo",
                null,
                "upload",
                "NONE",
                0,
                true,
                CodeScanResult.empty(),
                null);
        cs.setScaSkipped(true);
        cs.setNotices(Collections.singletonList(CliNotices.SCA_SKIPPED_NOTICE));
        a.addCodeReport(cs);
        b.save();
        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("SCA skipped: Node.js 22+ not found on the agent"));
    }

    @Test
    void complianceTitleAndRuleRender(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        Vulnerability c = Vulnerability.create()
                .type("Compliance")
                .title("Docker container running with root user found")
                .ruleName("Ensure that a user for the container has been created")
                .category("CONFIGURATION")
                .description("Containers should run as a non-root user.");
        ScanResultAction.forRun(b)
                .addImageReport(new ImageScanReport(
                        "alpine:3.2",
                        0,
                        true,
                        org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult.fromFindings(
                                "alpine:3.2", "sha256:x", null, List.of(c), "", true)));
        b.save();
        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("Docker container running with root user found"));
        assertTrue(page.contains("Ensure that a user for the container has been created"));
        assertTrue(page.contains("CONFIGURATION"));
    }
}
