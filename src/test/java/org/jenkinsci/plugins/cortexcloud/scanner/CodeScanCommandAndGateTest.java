package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;

/** Command builder (code scan) and client-side gating. */
class CodeScanCommandAndGateTest {

    private static CodeScanOutcome outcome(CodeScanResult r) {
        return CodeScanOutcome.evaluate(0, "", null, ReportData.ok(r), Severity.NONE);
    }

    private static String valueAfter(List<String> cmd, String flag) {
        int i = cmd.indexOf(flag);
        return i >= 0 && i + 1 < cmd.size() ? cmd.get(i + 1) : null;
    }

    @Test
    void buildsCodeScanCommand() {
        List<String> cmd = new CodeScanCommandBuilder("/opt/cortexcli")
                .directory("/ws/job")
                .repoId("owner/repo")
                .repoUrl("https://github.com/owner/repo.git")
                .branch("main")
                .outputFilePath("/ws/job/.cortex/code-scan-7-1.json")
                .uploadMode("no-upload")
                .frameworks("terraform, Kubernetes")
                .skipFrameworks("helm")
                .skipPath("vendor")
                .timeoutSeconds(300)
                .build();

        assertEquals("/opt/cortexcli", cmd.get(0));
        assertEquals("--log-level", cmd.get(1));
        assertEquals("error", cmd.get(2));
        assertEquals("code", cmd.get(3));
        assertEquals("scan", cmd.get(4));
        assertEquals("/ws/job", valueAfter(cmd, "--directory"));
        assertEquals("owner/repo", valueAfter(cmd, "--repo-id"));
        assertEquals("https://github.com/owner/repo.git", valueAfter(cmd, "--repo-url"));
        assertEquals("main", valueAfter(cmd, "--branch"));
        // Uppercase enum: "Jenkins" fails with exit 2.
        assertEquals("JENKINS", valueAfter(cmd, "--source"));
        // Exactly one output format.
        assertEquals("json", valueAfter(cmd, "--output"));
        assertEquals("/ws/job/.cortex/code-scan-7-1.json", valueAfter(cmd, "--output-file-path"));
        assertEquals("no-upload", valueAfter(cmd, "--upload-mode"));
        assertEquals("TERRAFORM,KUBERNETES", valueAfter(cmd, "--framework"));
        assertEquals("HELM", valueAfter(cmd, "--skip-framework"));
        assertEquals("vendor", valueAfter(cmd, "--skip-path"));
        assertEquals("300", valueAfter(cmd, "--timeout"));
        assertFalse(cmd.contains("--output-format"));
        assertFalse(cmd.contains("--create-repo-if-missing"));
    }

    @Test
    void codeScanUploadModeAndSourceAreSubcommandFlags() {
        // "code scan" defines its own --upload-mode and --source (cortexcli 0.111.0 --help), unlike
        // "image scan", where --upload-mode is global. Keep both after the subcommand.
        List<String> cmd = new CodeScanCommandBuilder("cortexcli")
                .directory(".")
                .repoId("owner/repo")
                .outputFilePath("out.json")
                .uploadMode("no-upload")
                .build();
        int scan = cmd.indexOf("scan");
        assertEquals(List.of("cortexcli", "--log-level", "error", "code", "scan"), cmd.subList(0, scan + 1));
        assertTrue(cmd.indexOf("--upload-mode") > scan);
        assertTrue(cmd.indexOf("--source") > scan);
    }

    @Test
    void codeScanOmitsOptionalFlagsAndDefaultsToUpload() {
        List<String> cmd = new CodeScanCommandBuilder("cortexcli")
                .directory(".")
                .repoId("job")
                .outputFilePath("out.json")
                .build();
        assertEquals("upload", valueAfter(cmd, "--upload-mode"));
        assertFalse(cmd.contains("--branch"));
        assertFalse(cmd.contains("--repo-url"));
        assertFalse(cmd.contains("--framework"));
        assertFalse(cmd.contains("--skip-framework"));
        assertFalse(cmd.contains("--skip-path"));
        assertFalse(cmd.contains("--timeout"));
    }

    @Test
    void codeScanRequiresDirectoryRepoAndOutput() {
        assertThrows(
                IllegalStateException.class,
                () -> new CodeScanCommandBuilder("c")
                        .repoId("r")
                        .outputFilePath("o")
                        .build());
        assertThrows(
                IllegalStateException.class,
                () -> new CodeScanCommandBuilder("c")
                        .directory(".")
                        .outputFilePath("o")
                        .build());
        assertThrows(
                IllegalStateException.class,
                () -> new CodeScanCommandBuilder("c").directory(".").repoId("r").build());
    }

    @Test
    void gatingOnFixture() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), null);
        // 1 critical, 4 high, 2 medium, 4 low
        assertEquals(0, outcome(r).offending(Severity.NONE));
        assertEquals(1, outcome(r).offending(Severity.CRITICAL));
        assertEquals(5, outcome(r).offending(Severity.HIGH));
        assertEquals(7, outcome(r).offending(Severity.MEDIUM));
        assertEquals(11, outcome(r).offending(Severity.LOW));

        assertNull(outcome(r).breachMessage(Severity.NONE, "owner/repo"));
        String msg = outcome(r).breachMessage(Severity.HIGH, "owner/repo");
        assertTrue(msg.contains("has 5 finding(s)"));
        assertTrue(msg.contains("HIGH"));

        assertNull(outcome(CodeScanResult.empty()).breachMessage(Severity.LOW, "x"));
        assertNull(CodeScanOutcome.error(2, "boom", "").breachMessage(Severity.LOW, "x"));
    }

    @Test
    void unknownSeveritiesAreCountedAsUnevaluatedNotAsOffending() {
        CodeScanResult r = new CodeScanResult(
                Arrays.asList(
                        CodeFinding.create().category(CodeCategory.IAC).severity("HIGH"),
                        CodeFinding.create().category(CodeCategory.IAC).severity("INFO"),
                        CodeFinding.create().category(CodeCategory.SECRETS).severity(null),
                        CodeFinding.create().category(CodeCategory.SCA).severity("LOW")),
                null);
        // Unknown severities are not compared with the threshold...
        assertEquals(1, outcome(r).offending(Severity.HIGH));
        assertEquals(2, outcome(r).offending(Severity.LOW));
        // ...they are counted as unevaluated when a threshold is set (warned about, never gated;
        // see FakeCliEndToEndTest).
        assertEquals(2, outcome(r).unevaluated(Severity.HIGH));
        assertEquals(0, outcome(r).unevaluated(Severity.NONE));
        assertEquals(0, outcome(r).unevaluated(null));
        assertEquals(0, CodeScanOutcome.error(2, "boom", "").unevaluated(Severity.HIGH));
        assertEquals(
                "2 finding(s) have an unknown severity and were not evaluated against the threshold",
                CodeScanOutcome.unevaluatedMessage(2));
        assertNull(CodeScanOutcome.unevaluatedMessage(0));
        assertEquals(0, outcome(CodeScanResult.empty()).unevaluated(Severity.CRITICAL));
    }

    @Test
    void severityClassIsRestrictedToKnownValues() {
        assertEquals("critical", CodeFinding.create().severity("Critical").getSeverityClass());
        assertEquals("high", CodeFinding.create().severity("HIGH").getSeverityClass());
        assertEquals("medium", CodeFinding.create().severity("moderate").getSeverityClass());
        assertEquals("low", CodeFinding.create().severity("low").getSeverityClass());
        assertEquals("unknown", CodeFinding.create().severity(null).getSeverityClass());
        assertEquals("unknown", CodeFinding.create().severity("INFO").getSeverityClass());
        assertEquals(
                "unknown", CodeFinding.create().severity("x\" onmouseover=\"y").getSeverityClass());
        assertEquals("unknown", CodeFinding.create().severity("high cx-evil").getSeverityClass());
    }

    @Test
    void consoleSummary() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), null);
        String s = outcome(r).consoleSummary();
        assertTrue(s.contains("Code scan findings: 11 (IaC 6, Secrets 2, SCA 2, Licenses 1)"));
        assertTrue(s.contains("Critical 1, High 4, Medium 2, Low 4"));
        assertTrue(s.contains("Cortex Cloud: https://"));
    }

    @Test
    void consoleSummaryDropsEmptyCategories() {
        CodeScanResult r = new CodeScanResult(
                Arrays.asList(
                        CodeFinding.create().category(CodeCategory.SECRETS).severity("HIGH"),
                        CodeFinding.create().category(CodeCategory.SCA).severity("LOW")),
                null,
                CodeScanResult.MAX_FINDINGS_PER_CATEGORY);
        assertTrue(outcome(r).consoleSummary().startsWith("Code scan findings: 2 (Secrets 1, SCA 1)\n"));
        assertTrue(outcome(CodeScanResult.empty()).consoleSummary().startsWith("Code scan findings: 0\n"));
    }
}
