package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link CodeScanOutputParser} against real {@code cortexcli code scan}
 * v0.101.0 output captured from a live tenant (fixtures under
 * {@code src/test/resources/.../scanner/codescan/}).
 */
public class CodeScanOutputParserTest {

    public static String fixture(String name) throws IOException {
        try (InputStream in = CodeScanOutputParserTest.class.getResourceAsStream("codescan/" + name)) {
            assertNotNull(in, "missing fixture " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * The no-upload report is the upload report with every block's {@code url}
     * set to null (the only difference the CLI makes for findings).
     */
    static String noUploadFixture() throws IOException {
        return fixture("code-scan-upload.json").replaceAll("\"url\": \"[^\"]*\"", "\"url\": null");
    }

    private static void assertFixtureCounts(CodeScanResult r) {
        assertEquals(11, r.getTotal());
        assertEquals(2, r.count(CodeCategory.SCA));
        assertEquals(1, r.count(CodeCategory.LICENSE));
        assertEquals(2, r.count(CodeCategory.SECRETS));
        // 2 TERRAFORM + 2 DOCKERFILE + 2 KUBERNETES
        assertEquals(6, r.count(CodeCategory.IAC));
        assertEquals(2, countCheckType(r, "TERRAFORM"));
        assertEquals(2, countCheckType(r, "DOCKERFILE"));
        assertEquals(2, countCheckType(r, "KUBERNETES"));

        // Severities across all blocks.
        assertEquals(1, r.countBySeverity(Severity.CRITICAL));
        assertEquals(4, r.countBySeverity(Severity.HIGH));
        assertEquals(2, r.countBySeverity(Severity.MEDIUM));
        assertEquals(4, r.countBySeverity(Severity.LOW));
        assertEquals(0, r.countBySeverity(Severity.NONE));
    }

    private static int countCheckType(CodeScanResult r, String type) {
        int n = 0;
        for (CodeFinding f : r.getFindings()) {
            if (type.equals(f.getCheckType())) {
                n++;
            }
        }
        return n;
    }

    @Test
    void parsesUploadFixture() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-upload.json"), "workspace");
        assertFixtureCounts(r);
        assertTrue(r.getConsoleUrl().startsWith("https://"));
        assertTrue(r.getConsoleUrl().contains("/modules/appsec/scans/cicd-scans?scan="));
    }

    @Test
    void parsesCrlfReport() throws Exception {
        String crlf = fixture("code-scan-upload.json").replace("\n", "\r\n");
        CodeScanResult r = CodeScanOutputParser.parse(crlf, "workspace");
        assertFixtureCounts(r);
        assertEquals(
                "terraform/main.tf:10-27",
                r.getFindings(CodeCategory.IAC).get(0).getFileLocation());
    }

    @Test
    void parsesNoUploadFixture() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(noUploadFixture(), "workspace");
        assertFixtureCounts(r);
        assertEquals("", r.getConsoleUrl());
    }

    @Test
    void mapsScaFinding() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-upload.json"), null);
        CodeFinding f = r.getFindings(CodeCategory.SCA).get(0);
        assertEquals("APPSEC_VULN_CVE_2026_4800", f.getCheckId());
        assertEquals("CVE-2026-4800 in lodash, version: 4.17.15", f.getTitle());
        assertEquals("CRITICAL", f.getSeverity());
        assertEquals("CVE-2026-4800", f.getCve());
        assertEquals("lodash", f.getPackageName());
        assertEquals("4.17.15", f.getPackageVersion());
        assertEquals("4.18.0", f.getFixedIn());
        assertEquals("9.8", f.getCvss());
        assertEquals("No", f.getKevLabel());
        assertEquals("package.json:5", f.getFileLocation());
        assertEquals("package.json.lodash", f.getResource());
        assertTrue(f.isGuidelineLink());
    }

    @Test
    void mapsLicenseFindingWithNullLineRange() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-upload.json"), null);
        CodeFinding f = r.getFindings(CodeCategory.LICENSE).get(0);
        // check_name is only the rule ID for licenses; title is short_description.
        assertEquals("Weak Copyleft Licenses", f.getTitle());
        assertEquals("APPSEC_LIC_MPL_2.0", f.getCheckId());
        assertEquals("MPL-2.0", f.getLicense());
        assertEquals("certifi", f.getPackageName());
        assertEquals("2026.10.23", f.getPackageVersion());
        // file_line_range is [null, null]
        assertNull(f.getLineStart());
        assertNull(f.getLineEnd());
        assertEquals("requirements.txt", f.getFileLocation());
        assertEquals("", f.getCve());
    }

    @Test
    void mapsSecretAndIacFindings() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-upload.json"), "workspace");
        CodeFinding s = r.getFindings(CodeCategory.SECRETS).get(0);
        assertEquals("AWS Credentials detected in code", s.getTitle());
        assertEquals("sample/app/config.py:2-3", s.getFileLocation());
        assertEquals("", s.getPackageName());
        // The secrets resource (a repository asset id) is never stored.
        for (CodeFinding secret : r.getFindings(CodeCategory.SECRETS)) {
            assertEquals("", secret.getResource());
        }

        List<CodeFinding> iac = r.getFindings(CodeCategory.IAC);
        CodeFinding tf = iac.get(0);
        assertEquals("TERRAFORM", tf.getCheckType());
        assertEquals("APPSEC_AWS_24", tf.getCheckId());
        assertEquals("terraform/main.tf:10-27", tf.getFileLocation());
        assertEquals("aws_security_group.open_ssh", tf.getResource());
    }

    @Test
    void scanDirPrefixIsStrippedFromSecretsPath() throws Exception {
        // Secrets paths include the scanned directory's name.
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-upload.json"), "sample");
        CodeFinding s = r.getFindings(CodeCategory.SECRETS).get(0);
        assertEquals("app/config.py", s.getFilePath());
    }

    @Test
    void cleanSummaryObjectHasNoFindings() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(fixture("code-scan-clean.json"), null);
        assertEquals(0, r.getTotal());
        assertEquals("", r.getConsoleUrl());
    }

    @Test
    void invalidJsonIsAnError() {
        assertThrows(CodeScanOutputParser.ParseException.class, () -> CodeScanOutputParser.parse("not json {", null));
        assertThrows(CodeScanOutputParser.ParseException.class, () -> CodeScanOutputParser.parse("   ", null));
    }

    @Test
    void parsesScanErrorFromStdout() throws Exception {
        assertEquals(
                "INVALID_INPUT: Invalid configuration \u2014 source: Input should be 'CORTEX_CLI', "
                        + "'IDE_VSCODE', 'JENKINS', 'GITHUB_ACTIONS', 'CIRCLE_CI', 'AWS_CODE_BUILD', "
                        + "'GIT_HOOK' or 'GIT_HOOK_COMMITS'",
                CodeScanOutputParser.parseError(fixture("code-scan-error-invalid-source-stdout.txt")));
        assertEquals(
                "INTERNAL_ERROR: 'bogus' is not a valid OutputFormat",
                CodeScanOutputParser.parseError(fixture("code-scan-error-invalid-output-stdout.txt")));
        assertNull(CodeScanOutputParser.parseError(fixture("code-scan-upload-stdout.txt")));
        assertNull(CodeScanOutputParser.parseError(fixture("code-scan-noupload-json-stdout.txt")));
        assertNull(CodeScanOutputParser.parseError(null));
    }

    @Test
    void normalizesPaths() {
        assertEquals("terraform/main.tf", CodeScanOutputParser.normalizePath("/terraform/main.tf", "repo"));
        assertEquals("package.json", CodeScanOutputParser.normalizePath("package.json", "repo"));
        assertEquals("app/config.py", CodeScanOutputParser.normalizePath("/sample/app/config.py", "sample"));
        // Only a leading "<dir>/" is stripped, never the whole path.
        assertEquals("sample", CodeScanOutputParser.normalizePath("/sample", "sample"));
        assertEquals("x/sample/a.py", CodeScanOutputParser.normalizePath("/x/sample/a.py", "sample"));
        assertEquals("a.tf", CodeScanOutputParser.normalizePath("/a.tf", null));
        assertEquals("", CodeScanOutputParser.normalizePath(null, null));
    }

    @Test
    void consoleUrlOnlyHttp() {
        assertEquals("https://x/y", new CodeScanResult(null, " https://x/y ").getConsoleUrl());
        assertEquals("", new CodeScanResult(null, "javascript:alert(1)").getConsoleUrl());
        assertEquals("", new CodeScanResult(null, null).getConsoleUrl());
    }

    @Test
    void baseNameOfScanDir() {
        assertEquals("sample", CodeScanOutputParser.baseName("/ws/job/sample"));
        assertEquals("sample", CodeScanOutputParser.baseName("/ws/job/sample/"));
        assertNull(CodeScanOutputParser.baseName("/ws/job/."));
        assertNull(CodeScanOutputParser.baseName("."));
        assertEquals("job", CodeScanOutputParser.baseName("C:\\ws\\job"));
    }

    @Test
    void outcomeDecisions() throws Exception {
        String upload = fixture("code-scan-upload.json");

        // Upload mode: exit 0 with findings is "completed".
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(upload, null), Severity.NONE);
        assertFalse(o.isError());
        assertEquals(11, o.getResult().getTotal());

        // No-upload mode: exit 1 with findings is "completed".
        o = CodeScanOutcome.evaluate(
                1,
                fixture("code-scan-noupload-json-stdout.txt"),
                null,
                ReportData.fromJson(noUploadFixture(), null),
                Severity.NONE);
        assertFalse(o.isError());
        assertEquals(11, o.getResult().getTotal());

        // Exit 0, no file, no threshold: completes with a warning (see CodeScanGatingFailClosedTest).
        o = CodeScanOutcome.evaluate(0, "", null, ReportData.missing(), Severity.NONE);
        assertFalse(o.isError());
        assertEquals(0, o.getResult().getTotal());
        assertEquals(1, o.getWarnings().size());

        // Exit 2 with SCAN_ERROR: error with the parsed message.
        o = CodeScanOutcome.evaluate(
                2, fixture("code-scan-error-invalid-output-stdout.txt"), null, ReportData.missing(), Severity.NONE);
        assertTrue(o.isError());
        assertTrue(o.getErrorMessage().contains("'bogus' is not a valid OutputFormat"));

        // Exit 2 without SCAN_ERROR or error line: generic error.
        o = CodeScanOutcome.evaluate(2, "boom", null, ReportData.fromJson(upload, null), Severity.NONE);
        assertTrue(o.isError());
        assertEquals("Cortex code scan errored (CLI exit code 2)", o.getErrorMessage());

        // Exit 2 with the CLI's logger.go error line: reason surfaced.
        o = CodeScanOutcome.evaluate(
                2, fixture("code-scan-error-invalid-repo-id-stdout.txt"), null, ReportData.missing(), Severity.NONE);
        assertTrue(o.isError());
        assertEquals("Cortex code scan failed: " + REPO_ID_ERROR + " (CLI exit code 2)", o.getErrorMessage());

        // Reason only on stderr.
        o = CodeScanOutcome.evaluate(
                2, "", fixture("code-scan-error-invalid-repo-id-stdout.txt"), ReportData.missing(), Severity.NONE);
        assertEquals("Cortex code scan failed: " + REPO_ID_ERROR + " (CLI exit code 2)", o.getErrorMessage());

        // Unparseable file with a threshold: error.
        assertTrue(CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson("{{{", null), Severity.LOW)
                .isError());
    }

    private static final String REPO_ID_ERROR =
            "Invalid repo-id format: 'codescan-noupload'. " + "Please use 'owner/repo' format (e.g., 'my-org/my-repo')";

    @Test
    void extractsErrorFromLoggerLine() throws Exception {
        // Real CLI v0.101.0 stdout (with --log-level error), traceback dropped.
        assertEquals(
                REPO_ID_ERROR,
                CodeScanOutputParser.extractErrorMessage(fixture("code-scan-error-invalid-repo-id-stdout.txt")));
    }

    @Test
    void scanErrorBlockWinsOverLoggerLine() throws Exception {
        String out = fixture("code-scan-error-invalid-output-stdout.txt")
                + fixture("code-scan-error-invalid-repo-id-stdout.txt");
        assertEquals(
                "INTERNAL_ERROR: 'bogus' is not a valid OutputFormat", CodeScanOutputParser.extractErrorMessage(out));
    }

    @Test
    void lastErrorOccurredLineWins() {
        String out = "x an error occurred: first\n"
                + "{\"message\":\"[ERROR]\\tT [r] an error occurred: second \\\"quoted\\\"\\nTraceback (most recent call last):\\n  File \\\"a.py\\\", line 3\"}\n";
        assertEquals("second \"quoted\"", CodeScanOutputParser.extractErrorMessage(out));
        // Non-JSON line with inline traceback junk.
        assertEquals(
                "boom happened",
                CodeScanOutputParser.extractErrorMessage(
                        "an error occurred: boom happened File \"x.py\", line 9, in run"));
    }

    @Test
    void fallsBackToErrorLevelLines() {
        assertEquals(
                "disk full",
                CodeScanOutputParser.extractErrorMessage("ok\n[ERROR] 2026-11-17T22:01:01.231Z disk full\nmore"));
        assertEquals(
                "token expired",
                CodeScanOutputParser.extractErrorMessage("{\"level\":\"error\",\"message\":\"token expired\"}"));
        // Generic process-exit line alone carries no reason.
        assertNull(CodeScanOutputParser.extractErrorMessage(
                "\u001B[31mERROR:\u001B[0m process exited with error: exit status 2\n"));
        assertNull(CodeScanOutputParser.extractErrorMessage(""));
        assertNull(CodeScanOutputParser.extractErrorMessage(null));
    }

    @Test
    void truncatesLongMessages() {
        StringBuilder sb = new StringBuilder("an error occurred: ");
        for (int i = 0; i < 500; i++) {
            sb.append('x');
        }
        String msg = CodeScanOutputParser.extractErrorMessage(sb.toString());
        assertEquals(CodeScanOutputParser.MAX_ERROR_LENGTH, msg.length());
        assertTrue(msg.endsWith("..."));
    }

    @Test
    void blockWithFailuresButNoFindingsMakesItsCategoryUnknown() throws Exception {
        String json = "[{\"check_type\":\"terraform\",\"results\":{\"failed_checks\":[{\"check_id\":\"C1\","
                + "\"severity\":\"LOW\"}]},\"summary\":{\"failed\":1}},"
                + "{\"check_type\":\"SECRETS SCAN\",\"results\":{\"failed_checks\":[]},\"summary\":{\"failed\":3}},"
                + "{\"check_type\":\"SCA PACKAGE SCAN\",\"results\":{},\"summary\":{\"failed\":0}}]";
        CodeScanResult r = CodeScanOutputParser.parse(json, null);
        assertEquals(1, r.getTotal());
        assertTrue(r.isCountsUnknown());
        assertEquals(java.util.List.of(CodeCategory.SECRETS), r.getUnlistedCategories());
        assertEquals("the CLI reported failed checks without details for Secrets (3)", r.getCountsUnknownReason());
        // Fail closed with a threshold; warn without one.
        assertTrue(CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(json, null), Severity.HIGH)
                .isError());
        CodeScanOutcome o = CodeScanOutcome.evaluate(0, "", null, ReportData.fromJson(json, null), Severity.NONE);
        assertFalse(o.isError());
        assertTrue(o.getWarnings().get(0).contains("Secrets (3)"));
        // Survives the controller-side limits.
        assertTrue(ReportData.ok(r).limited().getResult().isCountsUnknown());
        // All blocks listed their findings: counts known.
        assertFalse(CodeScanOutputParser.parse(fixture("code-scan-upload.json"), null)
                .isCountsUnknown());
    }
}
