package org.jenkinsci.plugins.cortexcloud.builder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.EnvVars;
import hudson.Functions;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.util.Secret;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlAnchor;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.cortexcloud.global.Config;
import org.jenkinsci.plugins.cortexcloud.publisher.CodeScanReport;
import org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutcome;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutputParserTest;
import org.jenkinsci.plugins.cortexcloud.scanner.GitTestRepo;
import org.jenkinsci.plugins.cortexcloud.scanner.RepoInfo;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Runs both steps in freestyle and Pipeline jobs, on the controller and on an
 * agent, against a fake {@code cortexcli} shell script configured through the
 * global CLI path, so no tenant or network is used. The code scan script writes
 * the real v0.101.0 report fixture to {@code --output-file-path} and exits 0,
 * like upload mode. POSIX only: the fake CLI is a shell script.
 */
@WithJenkins
class FakeCliEndToEndTest {

    @TempDir
    File tmp;

    private JenkinsRule j;
    private File report;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        assumeFalse(Functions.isWindows(), "needs /bin/sh");
        j = rule;
        report = new File(tmp, "report.json");
        Files.write(
                report.toPath(),
                CodeScanOutputParserTest.fixture("code-scan-upload.json").getBytes(StandardCharsets.UTF_8));
        Config c = Config.get();
        c.setApiBaseUrl("https://api-test.example.invalid");
        c.setApiKey(Secret.fromString("fake-api-key-123"));
        c.setApiKeyId("7");
        clearInheritedScmEnv();
    }

    /**
     * Test builds inherit the test JVM's environment. On a multibranch CI (ci.jenkins.io sets BRANCH_NAME=PR-n,
     * CHANGE_ID, ...) that would decide the branch and repository before the git checkout or the step does.
     * An empty value in a global node property removes the variable from every build.
     */
    private void clearInheritedScmEnv() throws Exception {
        EnvironmentVariablesNodeProperty clear = new EnvironmentVariablesNodeProperty();
        for (String name : List.of(
                RepoInfo.ENV_BRANCH_NAME,
                RepoInfo.ENV_GIT_BRANCH,
                RepoInfo.ENV_GIT_URL,
                RepoInfo.ENV_CHANGE_ID,
                RepoInfo.ENV_CHANGE_BRANCH,
                RepoInfo.ENV_CHANGE_FORK,
                "CHANGE_TARGET",
                "CHANGE_URL")) {
            clear.getEnvVars().put(name, "");
        }
        j.jenkins.getGlobalNodeProperties().add(clear);
    }

    /** Writes an executable fake CLI and points the global CLI path at it. */
    private void fakeCli(String body) throws Exception {
        File cli = new File(tmp, "cortexcli-" + System.nanoTime());
        Files.write(cli.toPath(), ("#!/bin/sh\n" + body).getBytes(StandardCharsets.UTF_8));
        assertTrue(cli.setExecutable(true));
        Config.get().setCliPath(cli.getAbsolutePath());
    }

    /** Fake code scan: copies the fixture to --output-file-path and exits with {@code exit}. */
    private String codeScanScript(String extraStdout, int exit) {
        return "out=''\n"
                + "while [ $# -gt 0 ]; do\n"
                + "  if [ \"$1\" = \"--output-file-path\" ]; then out=\"$2\"; fi\n"
                + "  shift\n"
                + "done\n"
                + "echo \"key is $CORTEX_API_KEY\"\n"
                + extraStdout
                + "cp '" + report.getAbsolutePath() + "' \"$out\"\n"
                + "exit " + exit + "\n";
    }

    private FreeStyleProject codeJob(Severity threshold) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("owner/repo");
        step.setBranch("main");
        step.setSeverityThreshold(threshold);
        p.getBuildersList().add(step);
        return p;
    }

    @Test
    void codeScanBelowThresholdSucceedsAndCleansUp() throws Exception {
        fakeCli(codeScanScript("echo 'The SCA scanner requires Node.js (version 22 or newer)'\n", 0));
        FreeStyleProject p = codeJob(Severity.NONE);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);

        j.assertLogContains("Code scan findings: 11", b);
        j.assertLogContains("[Cortex] CLI: The SCA scanner requires Node.js (version 22 or newer)", b);
        j.assertLogContains("SCA was skipped because Node.js 22+ was not found on the agent", b);
        // The API key never reaches the log.
        j.assertLogNotContains("fake-api-key-123", b);

        ScanResultAction a = b.getAction(ScanResultAction.class);
        assertNotNull(a);
        CodeScanReport cs = a.getCodeScans().get(0);
        assertTrue(cs.isPassed());
        assertTrue(cs.isScaSkipped());
        assertEquals(11, cs.getTotal());

        // Report is gone from the temp dir and nothing was written to <ws>/.cortex.
        File ws = new File(p.getSomeWorkspace().getRemote());
        assertFalse(new File(ws, ".cortex").exists());
        File tmpDir = new File(ws.getPath() + "@tmp", "cortex");
        String[] left = tmpDir.list();
        assertTrue(left == null || left.length == 0);

        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("SCA skipped: Node.js 22+ not found on the agent"));
        assertTrue(page.contains("11 findings"));
    }

    @Test
    void codeScanAboveThresholdFails() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.HIGH).scheduleBuild2(0));
        j.assertLogContains("has 5 finding(s) at or above the HIGH severity threshold", b);
        assertFalse(b.getAction(ScanResultAction.class).getCodeScans().get(0).isPassed());
        assertTrue(normalized(j.createWebClient().getPage(b).asNormalizedText())
                .contains("Cortex Cloud Code Scan: FAILED: 5 at or above HIGH"));
    }

    /** Rewrites the report fixture so {@code n} LOW findings carry a severity the plugin does not know. */
    private void reportWithUnknownSeverities(int n) throws Exception {
        String json = CodeScanOutputParserTest.fixture("code-scan-upload.json");
        for (int i = 0; i < n; i++) {
            json = json.replaceFirst("\"severity\": \"LOW\"", "\"severity\": \"INFO\"");
        }
        Files.write(report.toPath(), json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void unknownSeverityOnlyWarnsEvenWithFailOnUnparseable() throws Exception {
        // The CRITICAL finding becomes unknown, so nothing breaches the CRITICAL threshold.
        String json = CodeScanOutputParserTest.fixture("code-scan-upload.json")
                .replace("\"severity\": \"CRITICAL\"", "\"severity\": \"INFO\"");
        Files.write(report.toPath(), json.getBytes(StandardCharsets.UTF_8));
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.CRITICAL);
        assertTrue(p.getBuildersList().get(CodeBuildScanner.class).isFailOnUnparseableResults());
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains(
                "[Cortex] WARNING: 1 finding(s) have an unknown severity and were not evaluated against the"
                        + " threshold",
                b);
        j.assertLogNotContains("at or above the CRITICAL severity threshold", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertTrue(cs.isPassed());
        assertEquals(1, cs.getUnevaluatedCount());
        assertEquals(11, cs.getTotal());
    }

    @Test
    void emptySeverityOnlyWarns() throws Exception {
        String json = CodeScanOutputParserTest.fixture("code-scan-upload.json")
                .replace("\"severity\": \"CRITICAL\"", "\"severity\": \"\"");
        Files.write(report.toPath(), json.getBytes(StandardCharsets.UTF_8));
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.CRITICAL));
        j.assertLogContains("1 finding(s) have an unknown severity", b);
        assertEquals(
                1, b.getAction(ScanResultAction.class).getCodeScans().get(0).getUnevaluatedCount());
    }

    @Test
    void unknownSeverityWarnsWithoutChangingOutcome() throws Exception {
        reportWithUnknownSeverities(2);
        fakeCli(codeScanScript("", 0));
        // CRITICAL: the critical finding breaches as before; the 2 unknown ones are reported, not gated.
        FreeStyleProject p = codeJob(Severity.CRITICAL);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("has 1 finding(s) at or above the CRITICAL severity threshold", b);
        j.assertLogContains(
                "[Cortex] WARNING: 2 finding(s) have an unknown severity and were not evaluated against the"
                        + " threshold",
                b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertEquals(2, cs.getUnevaluatedCount());
        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains(
                "2 finding(s) have an unknown severity and were not evaluated against the" + " threshold."));
    }

    @Test
    void unknownSeverityWithBreachIsUnstableWhenNotFailingOnPolicy() throws Exception {
        reportWithUnknownSeverities(2);
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.CRITICAL);
        p.getBuildersList().get(CodeBuildScanner.class).setFailOnThresholdBreach(false);
        FreeStyleBuild b = j.assertBuildStatus(Result.UNSTABLE, p.scheduleBuild2(0));
        j.assertLogContains("has 1 finding(s) at or above the CRITICAL severity threshold", b);
        j.assertLogContains("2 finding(s) have an unknown severity", b);
    }

    @Test
    void unknownSeverityNotNotedWithoutThreshold() throws Exception {
        reportWithUnknownSeverities(1);
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        j.assertLogNotContains("unknown severity", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertEquals(0, cs.getUnevaluatedCount());
        assertFalse(j.createWebClient()
                .getPage(b, "cortexCloudScan")
                .asNormalizedText()
                .contains("unknown severity"));
    }

    @Test
    void codeScanWithoutReportFailsWhenGating() throws Exception {
        fakeCli("exit 0\n");
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.CRITICAL).scheduleBuild2(0));
        j.assertLogContains("Cortex code scan produced no report; cannot evaluate severity threshold", b);
    }

    @Test
    void codeScanWithoutReportWarnsWithoutThreshold() throws Exception {
        fakeCli("exit 0\n");
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        j.assertLogContains("[Cortex] WARNING: No findings are shown because the CLI did not write a JSON report", b);
    }

    @Test
    void keepReportWritesToTempDir() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.NONE);
        p.getBuildersList().get(CodeBuildScanner.class).setKeepReport(true);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        String ws = p.getSomeWorkspace().getRemote();
        assertFalse(new File(ws, ".cortex").exists());
        File dir = new File(ws + "@tmp", "cortex");
        String[] files = dir.list();
        assertNotNull(files);
        assertEquals(1, files.length);
        assertTrue(files[0].matches("kept-code-scan-1-1-[0-9a-f]{8}\\.json"));
        j.assertLogContains("Report kept at " + new File(dir, files[0]).getPath(), b);
    }

    @Test
    void keepReportRefusesSymlinkOutOfTempDir() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.NONE);
        p.getBuildersList().get(CodeBuildScanner.class).setKeepReport(true);
        String ws = j.jenkins.getWorkspaceFor(p).getRemote();
        File tmpDir = new File(ws + "@tmp");
        assertTrue(tmpDir.mkdirs());
        File outside = new File(tmp, "outside");
        assertTrue(outside.mkdirs());
        Files.createSymbolicLink(new File(tmpDir, "cortex").toPath(), outside.toPath());
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("Cortex: not running the code scan:", b);
        String[] left = outside.list();
        assertTrue(left == null || left.length == 0);
    }

    @Test
    void symlinkOutOfTempDirIsRefusedWithoutKeepReport() throws Exception {
        File marker = markerCli();
        FreeStyleProject p = codeJob(Severity.NONE);
        String ws = j.jenkins.getWorkspaceFor(p).getRemote();
        File tmpDir = new File(ws + "@tmp");
        assertTrue(tmpDir.mkdirs());
        File outside = new File(tmp, "outside-nokeep");
        assertTrue(outside.mkdirs());
        // An old temporary report in the link target: the stale cleanup must not follow the link.
        File stale = new File(outside, "code-scan-1-1-deadbeef.json");
        Files.write(stale.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        assertTrue(stale.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L));
        Files.createSymbolicLink(new File(tmpDir, "cortex").toPath(), outside.toPath());
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains(
                "Cortex: not running the code scan: " + new File(tmpDir, "cortex").getPath() + " resolves outside", b);
        assertFalse(marker.exists(), "the CLI must not run");
        assertTrue(stale.exists());
        String[] left = outside.list();
        assertEquals(1, left.length);
        // Aborted before the action is attached: no empty results page.
        assertNull(b.getAction(ScanResultAction.class));
    }

    @Test
    void cliLaunchFailureRecordsErrorReport() throws Exception {
        File cli = new File(tmp, "cortexcli-noexec");
        Files.write(cli.toPath(), "#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(cli.setExecutable(false));
        Config.get().setCliPath(cli.getAbsolutePath());
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.NONE).scheduleBuild2(0));
        j.assertLogContains("Cortex: code scan of owner/repo failed: ", b);
        ScanResultAction a = b.getAction(ScanResultAction.class);
        assertNotNull(a);
        assertEquals(1, a.getCodeScans().size());
        CodeScanReport cs = a.getCodeScans().get(0);
        assertTrue(cs.isError());
        assertFalse(cs.isPassed());
        assertTrue(cs.getErrorMessage().startsWith("Cortex: code scan of owner/repo failed: "));
        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("ERROR"));
        assertFalse(page.contains("No Cortex Cloud scan results were recorded"));
        // No exit code row: the CLI never ran.
        assertFalse(page.contains("CLI exit code"));
    }

    @Test
    void incompleteConfigRecordsErrorReport() throws Exception {
        markerCli();
        Config.get().setApiKeyId("");
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.NONE).scheduleBuild2(0));
        j.assertLogContains("Cortex Cloud global configuration is incomplete", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertTrue(cs.isError());
        assertTrue(cs.getErrorMessage().contains("global configuration is incomplete"));
    }

    @Test
    void staleTempReportsAreDeleted() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.NONE);
        File dir = new File(j.jenkins.getWorkspaceFor(p).getRemote() + "@tmp", "cortex");
        assertTrue(dir.mkdirs());
        File stale = new File(dir, "code-scan-1-1-deadbeef.json");
        File fresh = new File(dir, "code-scan-9-1-cafebabe.json");
        File kept = new File(dir, "kept-code-scan-1-1-deadbeef.json");
        for (File f : new File[] {stale, fresh, kept}) {
            Files.write(f.toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        }
        long old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L;
        assertTrue(stale.setLastModified(old));
        assertTrue(kept.setLastModified(old));
        j.buildAndAssertSuccess(p);
        assertFalse(stale.exists());
        assertTrue(fresh.exists());
        assertTrue(kept.exists());
    }

    @Test
    void timeoutRecordsErrorReport() throws Exception {
        System.setProperty(
                org.jenkinsci.plugins.cortexcloud.scanner.CodeScanner.class.getName() + ".processTimeoutGraceSeconds",
                "0");
        try {
            fakeCli("exec sleep 30\n");
            FreeStyleProject p = codeJob(Severity.NONE);
            p.getBuildersList().get(CodeBuildScanner.class).setTimeout(1);
            FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
            j.assertLogContains("Cortex CLI timed out after 1 minute", b);
            CodeScanReport cs =
                    b.getAction(ScanResultAction.class).getCodeScans().get(0);
            assertTrue(cs.isError());
            assertEquals("Cortex CLI timed out after 1 minute", cs.getErrorMessage());
        } finally {
            System.clearProperty(org.jenkinsci.plugins.cortexcloud.scanner.CodeScanner.class.getName()
                    + ".processTimeoutGraceSeconds");
        }
    }

    @Test
    void invalidUtf8ReportIsUnparseableNotACrash() throws Exception {
        Files.write(report.toPath(), new byte[] {'[', (byte) 0xC3, (byte) 0x28, (byte) 0xFF});
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.HIGH).scheduleBuild2(0));
        j.assertLogContains("Cortex code scan produced no report; cannot evaluate severity threshold", b);
        j.assertLogContains("the JSON report could not be parsed", b);
        assertTrue(b.getAction(ScanResultAction.class).getCodeScans().get(0).isError());

        FreeStyleBuild warn = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        j.assertLogContains("No findings are shown because the JSON report could not be parsed", warn);
    }

    @Test
    void exitOneWithReportInNoUploadModeIsGatedByThreshold() throws Exception {
        fakeCli(codeScanScript("", 1));
        FreeStyleProject none = codeJob(Severity.NONE);
        none.getBuildersList().get(CodeBuildScanner.class).setUploadMode("no-upload");
        FreeStyleBuild b = j.buildAndAssertSuccess(none);
        j.assertLogContains("Cortex CLI exited with code 1 (completed)", b);
        j.assertLogContains("Code scan findings: 11", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertTrue(cs.isPassed());
        assertEquals(11, cs.getTotal());

        FreeStyleProject high = codeJob(Severity.HIGH);
        high.getBuildersList().get(CodeBuildScanner.class).setUploadMode("no-upload");
        FreeStyleBuild f = j.assertBuildStatus(Result.FAILURE, high.scheduleBuild2(0));
        j.assertLogContains("has 5 finding(s) at or above the HIGH severity threshold", f);
    }

    @Test
    void invalidOptionsFailBeforeCli() throws Exception {
        File marker = markerCli();
        FreeStyleProject mode = codeJob(Severity.NONE);
        mode.getBuildersList().get(CodeBuildScanner.class).setUploadMode("all");
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, mode.scheduleBuild2(0));
        j.assertLogContains("Cortex: uploadMode must be one of upload, no-code, no-upload (got 'all')", b);

        FreeStyleProject dash = codeJob(Severity.NONE);
        dash.getBuildersList().get(CodeBuildScanner.class).setSkipPath("--output-file-path=/tmp/x");
        b = j.assertBuildStatus(Result.FAILURE, dash.scheduleBuild2(0));
        j.assertLogContains("Cortex: skipPath must not start with '-'", b);

        FreeStyleProject branch = codeJob(Severity.NONE);
        branch.getBuildersList().get(CodeBuildScanner.class).setBranch("-x");
        b = j.assertBuildStatus(Result.FAILURE, branch.scheduleBuild2(0));
        j.assertLogContains("Cortex: branch must not start with '-'", b);

        FreeStyleProject fw = codeJob(Severity.NONE);
        fw.getBuildersList().get(CodeBuildScanner.class).setFrameworks("terraform,-secrets");
        b = j.assertBuildStatus(Result.FAILURE, fw.scheduleBuild2(0));
        j.assertLogContains("Cortex: frameworks must not start with '-'", b);
        assertFalse(marker.exists(), "the CLI must not be started");
    }

    @Test
    void repoFallbackToJobNameWarnsInUploadMode() throws Exception {
        markerCli();
        FreeStyleProject p = j.createFreeStyleProject("plain-job");
        CodeBuildScanner step = new CodeBuildScanner();
        step.setBranch("main");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains(
                "[Cortex] WARNING: Repository not detected; results will be uploaded as jenkins/plain-job. Set"
                        + " repoId on the step to change this.",
                b);

        step.setUploadMode("no-upload");
        b = j.buildAndAssertSuccess(p);
        j.assertLogNotContains("Repository not detected", b);
    }

    @Test
    void detachedHeadWithSeveralBranchesFailsInUploadMode() throws Exception {
        assumeTrue(GitTestRepo.gitAvailable(), "git is not installed");
        File marker = markerCli();
        FreeStyleProject p = j.createFreeStyleProject();
        File ws = new File(j.jenkins.getWorkspaceFor(p).getRemote());
        GitTestRepo repo = GitTestRepo.init(ws, "main");
        repo.git("branch", "develop");
        repo.git("checkout", "-q", "--detach", "main");
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("owner/repo");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains(
                RepoInfo.BRANCH_REQUIRED_MESSAGE + " Several branches point at this commit: develop, main.", b);
        assertFalse(marker.exists());

        step.setUploadMode("no-upload");
        b = j.buildAndAssertSuccess(p);
        j.assertLogContains("HEAD is detached and matches several branches (develop, main); using main", b);
    }

    @Test
    void imageAndCodeScanShareOneAction() throws Exception {
        // Both steps in one job: the image fake prints "{}", the code fake writes the report.
        fakeCli("case \"$*\" in *\"code scan\"*) ;; *) echo '{}'; exit 0;; esac\n" + codeScanScript("", 0));
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(new ImageBuildScanner("alpine:3.19"));
        CodeBuildScanner code = new CodeBuildScanner();
        code.setRepoId("owner/repo");
        code.setBranch("main");
        p.getBuildersList().add(code);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        assertEquals(1, b.getActions(ScanResultAction.class).size());
        ScanResultAction a = b.getAction(ScanResultAction.class);
        assertEquals(1, a.getImages().size());
        assertEquals(1, a.getCodeScans().size());
        assertEquals(11, a.getCodeScans().get(0).getTotal());
    }

    @Test
    void globalDebugPrintsMaskedCliOutput() throws Exception {
        Config.get().setDebug(true);
        fakeCli(codeScanScript("echo 'CODE-CLI-STDOUT-MARKER'\n", 0));
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        j.assertLogContains("CODE-CLI-STDOUT-MARKER", b);
        j.assertLogContains("key is ****", b);
        j.assertLogNotContains("fake-api-key-123", b);
    }

    @Test
    void imageStepWithoutDebugHidesCliOutput() throws Exception {
        Config.get().setDebug(false);
        File marker = new File(tmp, "image-cli-ran");
        fakeCli("touch '" + marker.getAbsolutePath() + "'\necho 'IMAGE-CLI-STDOUT-MARKER'\necho '{}'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(new ImageBuildScanner("alpine:3.19"));
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        // The CLI ran, but its output is not printed.
        assertTrue(marker.exists());
        j.assertLogContains("Cortex CLI exited with code 0", b);
        j.assertLogNotContains("IMAGE-CLI-STDOUT-MARKER", b);
    }

    @Test
    void codeScanAboveThresholdMarksUnstableWhenNotFailing() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.HIGH);
        p.getBuildersList().get(CodeBuildScanner.class).setFailOnThresholdBreach(false);
        p.getBuildersList().add(new hudson.tasks.Shell("echo after-cortex-step"));
        FreeStyleBuild b = j.assertBuildStatus(Result.UNSTABLE, p.scheduleBuild2(0));
        j.assertLogContains("has 5 finding(s) at or above the HIGH severity threshold", b);
        j.assertLogContains("marking the build UNSTABLE", b);
        // The build continues after the step.
        j.assertLogContains("after-cortex-step", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertFalse(cs.isPassed());
        assertTrue(cs.isUnstable());
        JenkinsRule.WebClient wc = j.createWebClient();
        assertTrue(
                wc.getPage(b, "cortexCloudScan").asNormalizedText().contains("UNSTABLE: 5 findings at or above HIGH"));
        assertTrue(normalized(wc.getPage(b).asNormalizedText())
                .contains("Cortex Cloud Code Scan: UNSTABLE: 5 at or above HIGH"));
    }

    private static String normalized(String text) {
        return text.replace('\u00a0', ' ').replaceAll(" +", " ");
    }

    @Test
    void codeScanCrashFailsEvenWhenNotFailingOnPolicy() throws Exception {
        fakeCli("echo 'ERROR: boom'\nexit 2\n");
        FreeStyleProject p = codeJob(Severity.HIGH);
        p.getBuildersList().get(CodeBuildScanner.class).setFailOnThresholdBreach(false);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("Cortex code scan failed: boom (CLI exit code 2)", b);
        j.assertLogNotContains("marking the build UNSTABLE", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertTrue(cs.isError());
        assertFalse(cs.isUnstable());
        assertEquals("Cortex code scan failed: boom (CLI exit code 2)", cs.getErrorMessage());
        assertEquals("ERROR: boom", cs.getStatusLabel());
        assertEquals(2, cs.getExitCode());
    }

    @Test
    void frameworksAreSentUppercase() throws Exception {
        fakeCli("for a in \"$@\"; do echo \"arg:$a\"; done\nexit 0\n");
        FreeStyleProject p = codeJob(Severity.NONE);
        Config.get().setDebug(true);
        CodeBuildScanner s = p.getBuildersList().get(CodeBuildScanner.class);
        s.setFrameworks("terraform, secrets");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("arg:TERRAFORM,SECRETS", b);
    }

    @Test
    void timeoutZeroPassesNoTimeoutFlag() throws Exception {
        // The timeout message itself is unit-tested in CliNoticesAndEnvTest.
        fakeCli("for a in \"$@\"; do echo \"arg:$a\"; done\nexit 0\n");
        FreeStyleProject p = codeJob(Severity.NONE);
        Config.get().setDebug(true);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("arg:--repo-id", b);
        j.assertLogNotContains("arg:--timeout", b);
    }

    /** Fake CLI that records it was started, then behaves like a passing upload scan. */
    private File markerCli() throws Exception {
        File marker = new File(tmp, "cli-ran-" + System.nanoTime());
        fakeCli("touch '" + marker.getAbsolutePath() + "'\nfor a in \"$@\"; do echo \"arg:$a\"; done\n"
                + codeScanScript("", 0));
        return marker;
    }

    @Test
    void missingBranchFailsBeforeCliInUploadMode() throws Exception {
        File marker = markerCli();
        FreeStyleProject p = j.createFreeStyleProject();
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("owner/repo");
        p.getBuildersList().add(step);
        // The workspace is not a git checkout and no GIT_BRANCH / BRANCH_NAME is set.
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains(
                "Could not determine the branch to scan. Set Branch on the step (Pipeline: branch: 'main'),"
                        + " or run the scan inside a git checkout.",
                b);
        j.assertLogContains("branch: not detected", b);
        assertFalse(marker.exists(), "the CLI must not be started");
        j.assertLogNotContains("Downloading Cortex CLI", b);
    }

    @Test
    void missingBranchFailsBeforeCliInNoCodeMode() throws Exception {
        File marker = markerCli();
        FreeStyleProject p = codeJob(Severity.NONE);
        CodeBuildScanner s = p.getBuildersList().get(CodeBuildScanner.class);
        s.setBranch(null);
        s.setUploadMode("no-code");
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("Could not determine the branch to scan.", b);
        assertFalse(marker.exists());
    }

    @Test
    void noUploadWithoutBranchStillRuns() throws Exception {
        Config.get().setDebug(true);
        File marker = markerCli();
        FreeStyleProject p = codeJob(Severity.NONE);
        CodeBuildScanner s = p.getBuildersList().get(CodeBuildScanner.class);
        s.setBranch(null);
        s.setUploadMode("no-upload");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        assertTrue(marker.exists());
        j.assertLogNotContains("arg:--branch", b);
    }

    @Test
    void branchAndRepoDetectedFromGitCheckout() throws Exception {
        assumeTrue(GitTestRepo.gitAvailable(), "git is not installed");
        Config.get().setDebug(true);
        markerCli();
        FreeStyleProject p = j.createFreeStyleProject();
        File ws = new File(j.jenkins.getWorkspaceFor(p).getRemote());
        GitTestRepo repo = GitTestRepo.init(ws, "feature/x");
        repo.git("remote", "add", "origin", "https://user:FAKETOKEN123@example.invalid/o/r.git");
        p.getBuildersList().add(new CodeBuildScanner());
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains(
                "[Cortex] Repository: o/r (from git remote), URL: https://example.invalid/o/r.git (from git remote),"
                        + " branch: feature/x (from git)",
                b);
        j.assertLogContains("arg:feature/x", b);
        j.assertLogContains("arg:https://example.invalid/o/r.git", b);
        j.assertLogNotContains("FAKETOKEN123", b);
        assertEquals(
                "feature/x",
                b.getAction(ScanResultAction.class).getCodeScans().get(0).getBranch());
    }

    @Test
    void explicitBranchOverridesGit() throws Exception {
        assumeTrue(GitTestRepo.gitAvailable(), "git is not installed");
        Config.get().setDebug(true);
        markerCli();
        FreeStyleProject p = j.createFreeStyleProject();
        GitTestRepo.init(new File(j.jenkins.getWorkspaceFor(p).getRemote()), "main");
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("owner/repo");
        step.setBranch("release/2");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("branch: release/2 (from branch parameter)", b);
        j.assertLogContains("arg:release/2", b);
    }

    @Test
    void codeScanDropsEnvOverridesButKeepsPathProxyAndApiVars() throws Exception {
        Config.get().setDebug(true);
        // Agent / global environment.
        EnvironmentVariablesNodeProperty prop = new EnvironmentVariablesNodeProperty();
        prop.getEnvVars().put("CORTEX_CODE_SEVERITY", "critical");
        prop.getEnvVars().put("HTTPS_PROXY", "http://proxy.example.invalid:3128");
        prop.getEnvVars().put("KEEP_ME", "yes");
        j.jenkins.getGlobalNodeProperties().add(prop);
        fakeCli(
                "echo \"sev:[$CORTEX_CODE_SEVERITY] proxy:[$HTTPS_PROXY] lproxy:[$https_proxy] rule:[$CORTEX_CODE_RULE]\"\n"
                        + "echo \"src:[$CAS_SOURCE] cert:[$SSL_CERT_FILE] keep:[$KEEP_ME] noproxy:[$no_proxy]\"\n"
                        + "case \"$PATH\" in */opt/node22/bin:*) echo node-on-path;; esac\n"
                        + "echo \"url:[$CORTEX_API_BASE_URL] id:[$CORTEX_API_KEY_ID]\"\n"
                        + codeScanScript("", 0));
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("owner/repo");
        step.setBranch("main");
        FreeStyleProject p = j.createFreeStyleProject();
        // Calls the step with a step env, as withEnv / nodejs(...) do in Pipeline.
        p.getBuildersList().add(new TestBuilder() {
            @Override
            public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                    throws InterruptedException, java.io.IOException {
                EnvVars stepEnv = new EnvVars();
                stepEnv.put("PATH+NODE", "/opt/node22/bin");
                stepEnv.put("CORTEX_CODE_RULE", "APPSEC_AWS_79");
                stepEnv.put("https_proxy", "http://other.example.invalid:8080");
                stepEnv.put("CAS_SOURCE", "evil");
                stepEnv.put("SSL_CERT_FILE", "/tmp/ca.pem");
                stepEnv.put("no_proxy", "localhost");
                step.perform(build, build.getWorkspace(), stepEnv, launcher, listener);
                return true;
            }
        });
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        // Only CORTEX_* and CAS_* are dropped; proxy and CA settings pass through.
        j.assertLogContains(
                "[Cortex] Ignoring CORTEX_* and CAS_* environment variables so they cannot change the scan:"
                        + " CAS_SOURCE, CORTEX_CODE_RULE, CORTEX_CODE_SEVERITY\n",
                b);
        // EnvVars keys are case-insensitive: the step's https_proxy replaced the agent's HTTPS_PROXY value.
        j.assertLogContains("sev:[] proxy:[http://other.example.invalid:8080]", b);
        j.assertLogContains("rule:[]", b);
        j.assertLogContains("src:[] cert:[/tmp/ca.pem] keep:[yes] noproxy:[localhost]", b);
        j.assertLogContains("node-on-path", b);
        j.assertLogContains("url:[https://api-test.example.invalid] id:[7]", b);
        j.assertLogContains("key is ****", b);
        j.assertLogNotContains("fake-api-key-123", b);
        j.assertLogNotContains("proxy.example.invalid", b);
    }

    @Test
    void codeScanLogsNothingWhenNoEnvOverride() throws Exception {
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        j.assertLogNotContains("environment variables so they cannot change the scan", b);
    }

    @Test
    void imageScanKeepsEnvironment() throws Exception {
        Config.get().setDebug(true);
        EnvironmentVariablesNodeProperty prop = new EnvironmentVariablesNodeProperty();
        prop.getEnvVars().put("HTTPS_PROXY", "http://proxy.example.invalid:3128");
        j.jenkins.getGlobalNodeProperties().add(prop);
        fakeCli("echo \"proxy:[$HTTPS_PROXY]\"\necho '{}'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(new ImageBuildScanner("alpine:3.19"));
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("proxy:[http://proxy.example.invalid:3128]", b);
        j.assertLogNotContains("environment variables so they cannot change the scan", b);
    }

    @Test
    void imageUploadModeGoesBeforeTheSubcommand() throws Exception {
        Config.get().setDebug(true);
        fakeCli("echo \"argv:[$*]\"\necho '{}'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        ImageBuildScanner step = new ImageBuildScanner("alpine:3.19");
        step.setUploadMode("no-upload");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("argv:[--upload-mode no-upload image scan ", b);
    }

    @Test
    void imageUploadModeFromEnvironmentIsValidated() throws Exception {
        Config.get().setDebug(true);
        fakeCli("echo \"argv:[$*]\"\necho '{}'\nexit 0\n");
        EnvironmentVariablesNodeProperty prop = new EnvironmentVariablesNodeProperty();
        prop.getEnvVars().put("UPLOAD_MODE", "all");
        j.jenkins.getGlobalNodeProperties().add(prop);
        FreeStyleProject p = j.createFreeStyleProject();
        ImageBuildScanner step = new ImageBuildScanner("alpine:3.19");
        step.setUploadMode("$UPLOAD_MODE");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("Cortex: uploadMode must be blank or one of upload, no-code, no-upload (got 'all')", b);
        j.assertLogNotContains("argv:[", b);
    }

    @Test
    @SuppressWarnings("deprecation")
    void imageSourceIsIgnoredAndNotPassed() throws Exception {
        Config.get().setDebug(true);
        fakeCli("echo \"argv:[$*]\"\necho '{}'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        ImageBuildScanner step = new ImageBuildScanner("alpine:3.19");
        step.setSource("jenkins");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("[Cortex] Ignoring 'source': cortexcli image scan does not accept --source.", b);
        String argv = j.getLog(b)
                .lines()
                .filter(l -> l.startsWith("argv:["))
                .findFirst()
                .orElseThrow();
        assertFalse(argv.contains("--source"), argv);
    }

    @Test
    void imageWithoutUploadModePassesNoFlag() throws Exception {
        Config.get().setDebug(true);
        fakeCli("echo \"argv:[$*]\"\necho '{}'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(new ImageBuildScanner("alpine:3.19"));
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("argv:[image scan ", b);
        j.assertLogNotContains("argv:[--upload-mode", b);
    }

    private static final String IMAGE_COMPLIANCE_CRITICAL = "{\"asset_name\":\"alpine:3.19\",\"analysis\":["
            + "{\"type\":\"Vulnerability\",\"findings\":[{\"xdm.finding.normalized_fields\":"
            + "{\"xdm.vulnerability.cve_id\":\"CVE-1\",\"xdm.vulnerability.severity\":\"%s\"}}]},"
            + "{\"type\":\"Compliance\",\"findings\":[{\"xdm.finding.severity\":\"CRITICAL\","
            + "\"xdm.finding.hidden_fields\":{\"compliance.finding.name\":\"Malware found\","
            + "\"compliance.finding.severity\":\"critical\"}}]}]}";

    private FreeStyleProject imageJob(String vulnSeverity) throws Exception {
        File out = new File(tmp, "image-" + System.nanoTime() + ".json");
        Files.write(
                out.toPath(),
                String.format(IMAGE_COMPLIANCE_CRITICAL, vulnSeverity).getBytes(StandardCharsets.UTF_8));
        fakeCli("cat '" + out.getAbsolutePath() + "'\nexit 0\n");
        FreeStyleProject p = j.createFreeStyleProject();
        ImageBuildScanner step = new ImageBuildScanner("alpine:3.19");
        step.setSeverityThreshold(Severity.CRITICAL);
        p.getBuildersList().add(step);
        return p;
    }

    @Test
    void imageCriticalComplianceSeverityDoesNotGate() throws Exception {
        FreeStyleBuild b = j.buildAndAssertSuccess(imageJob("high"));
        assertTrue(b.getAction(ScanResultAction.class).getImages().get(0).isPassed());
        String page = j.createWebClient().getPage(b, "cortexCloudScan").asNormalizedText();
        assertTrue(page.contains("Malware found"));
    }

    @Test
    void imageCriticalVulnerabilityStillFails() throws Exception {
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, imageJob("critical").scheduleBuild2(0));
        j.assertLogContains("has 1 finding(s) at or above the CRITICAL", b);
        assertTrue(normalized(j.createWebClient().getPage(b).asNormalizedText())
                .contains("Cortex Cloud Image Scan: FAILED: 1 at or above CRITICAL"));
    }

    @Test
    void codeScanCrashFailsEvenWithoutThreshold() throws Exception {
        fakeCli("echo 'Traceback (most recent call last):'\n"
                + "echo '  File \"grpc/_compression.py\", line 20, in <module>'\n"
                + "echo \"ImportError: /lib/x86_64-linux-gnu/libc.so.6: version \\`GLIBC_2.36' not found\"\n"
                + "echo 'ERROR: exit status 1'\nexit 1\n");
        FreeStyleBuild b =
                j.assertBuildStatus(Result.FAILURE, codeJob(Severity.NONE).scheduleBuild2(0));
        j.assertLogContains("Cortex CLI exited with code 1 (ERROR)", b);
        j.assertLogContains("Cortex code scan failed: ImportError: /lib/x86_64-linux-gnu/libc.so.6: version", b);
        j.assertLogContains("needs glibc 2.36 or newer", b);
    }

    // ---- Agents and Pipeline ----

    private DumbSlave agent() throws Exception {
        return j.createOnlineSlave(Label.get("agent"));
    }

    private static void assertNoTempReports(String workspace) {
        String[] left = new File(workspace + "@tmp", "cortex").list();
        assertTrue(left == null || left.length == 0, "temporary reports left behind");
    }

    @Test
    void pipelineCodeScanOnAgent() throws Exception {
        DumbSlave agent = agent();
        fakeCli(codeScanScript("", 0));
        WorkflowJob p = j.createProject(WorkflowJob.class, "pipe");
        p.setDefinition(new CpsFlowDefinition(
                "node('agent') {\n"
                        + "  writeFile file: 'infra/main.tf', text: 'resource {}'\n"
                        + "  cortexScanCode directory: 'infra', repoId: 'owner/repo', branch: 'main',\n"
                        + "                 severityThreshold: 'CRITICAL', failOnThresholdBreach: false\n"
                        + "}\n",
                true));
        WorkflowRun b = j.assertBuildStatus(Result.UNSTABLE, p.scheduleBuild2(0));
        j.assertLogContains("Running on " + agent.getNodeName(), b);
        j.assertLogContains("Code scan findings: 11", b);
        j.assertLogContains("has 1 finding(s) at or above the CRITICAL severity threshold", b);
        j.assertLogNotContains("fake-api-key-123", b);

        assertEquals(1, b.getActions(ScanResultAction.class).size());
        ScanResultAction a = b.getAction(ScanResultAction.class);
        assertEquals(1, a.getCodeScans().size());
        CodeScanReport cs = a.getCodeScans().get(0);
        assertEquals(11, cs.getTotal());
        assertEquals(1, cs.getCriticalCount());
        assertEquals(4, cs.getHighCount());
        assertEquals("infra", cs.getDisplayDirectory());
        assertTrue(cs.isUnstable());
        String ws = agent.getWorkspaceFor(p).getRemote();
        assertTrue(cs.getDirectory().startsWith(ws), cs.getDirectory());
        assertNoTempReports(ws);
    }

    @Test
    void parallelCodeScansShareOneAction() throws Exception {
        agent();
        fakeCli(codeScanScript("", 0));
        WorkflowJob p = j.createProject(WorkflowJob.class, "par");
        p.setDefinition(new CpsFlowDefinition(
                "node('agent') {\n"
                        + "  writeFile file: 'a/x.tf', text: 'x'\n"
                        + "  writeFile file: 'b/x.tf', text: 'x'\n"
                        + "  parallel one: { cortexScanCode directory: 'a', repoId: 'owner/repo', branch: 'main' },\n"
                        + "           two: { cortexScanCode directory: 'b', repoId: 'owner/repo', branch: 'main' }\n"
                        + "}\n",
                true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        assertEquals(1, b.getActions(ScanResultAction.class).size());
        List<CodeScanReport> scans = b.getAction(ScanResultAction.class).getCodeScans();
        assertEquals(2, scans.size());
        Set<Integer> indexes = new TreeSet<>();
        Set<String> dirs = new TreeSet<>();
        for (CodeScanReport cs : scans) {
            indexes.add(cs.getIndex());
            dirs.add(cs.getDisplayDirectory());
            assertEquals(11, cs.getTotal());
        }
        assertEquals(Set.of(1, 2), indexes);
        assertEquals(Set.of("a", "b"), dirs);
        // Distinct indexes give distinct tab ids on the results page.
        String html = j.createWebClient()
                .getPage(b, "cortexCloudScan")
                .getWebResponse()
                .getContentAsString();
        assertTrue(html.contains("id=\"cx-1-iac\""));
        assertTrue(html.contains("id=\"cx-2-iac\""));
    }

    @Test
    void freestyleCodeScanOnAgent() throws Exception {
        DumbSlave agent = agent();
        fakeCli(codeScanScript("", 0));
        FreeStyleProject p = codeJob(Severity.HIGH);
        p.setAssignedLabel(Label.get("agent"));
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        assertEquals(agent.getNodeName(), b.getBuiltOnStr());
        // RealPathInside and ParseReportCallable ran on the agent over remoting.
        j.assertLogContains("Code scan findings: 11", b);
        j.assertLogContains("has 5 finding(s) at or above the HIGH severity threshold", b);
        CodeScanReport cs = b.getAction(ScanResultAction.class).getCodeScans().get(0);
        assertEquals(11, cs.getTotal());
        assertEquals(5, cs.getCriticalCount() + cs.getHighCount());
        assertNoTempReports(agent.getWorkspaceFor(p).getRemote());
    }

    @Test
    void directoryFromEnvExpandingToParentIsRejected() throws Exception {
        File marker = markerCli();
        WorkflowJob p = j.createProject(WorkflowJob.class, "envdir");
        p.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  withEnv(['D=../..']) {\n"
                        + "    cortexScanCode directory: '${D}', repoId: 'owner/repo', branch: 'main'\n"
                        + "  }\n"
                        + "}\n",
                true));
        WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("Cortex: the code scan directory must be inside the workspace (got '../..')", b);
        assertFalse(marker.exists(), "the CLI must not be started");
        assertTrue(b.getAction(ScanResultAction.class) == null
                || b.getAction(ScanResultAction.class).getCodeScans().isEmpty());
    }

    // ---- failOnUnparseableResults=false ----

    private void assertUnparseableWarns(String cli, String warning) throws Exception {
        fakeCli(cli);
        FreeStyleProject p = codeJob(Severity.HIGH);
        p.getBuildersList().get(CodeBuildScanner.class).setFailOnUnparseableResults(false);
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        j.assertLogContains("[Cortex] WARNING: " + warning, b);
        j.assertLogNotContains(CodeScanOutcome.NO_REPORT_MESSAGE, b);
        List<CodeScanReport> scans = b.getAction(ScanResultAction.class).getCodeScans();
        assertEquals(1, scans.size());
        assertTrue(scans.get(0).isPassed());
        assertFalse(scans.get(0).isError());
        assertTrue(scans.get(0).getNotices().stream().anyMatch(n -> n.startsWith(warning)));
    }

    @Test
    void unparseableReportWithThresholdWarnsWhenFailOnUnparseableFalse() throws Exception {
        // Missing report.
        assertUnparseableWarns("exit 0\n", "No findings are shown because the CLI did not write a JSON report");
        // Invalid report.
        Files.write(report.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        assertUnparseableWarns(
                codeScanScript("", 0), "No findings are shown because the JSON report could not be parsed");
        // Unknown counts: failures reported without details.
        Files.write(
                report.toPath(),
                "{\"failed\": 3, \"skipped\": 0, \"resource_count\": 1}".getBytes(StandardCharsets.UTF_8));
        assertUnparseableWarns(codeScanScript("", 0), "Finding details are not available");
    }

    // ---- Results page escaping ----

    private static final String XSS = "<script>alert(1)</script>\\\"><img src=x onerror=alert(1)>";

    @Test
    void codeFindingHtmlIsEscaped() throws Exception {
        String json = "[{\"check_type\": \"TERRAFORM\", \"results\": {\"failed_checks\": ["
                + "{\"check_id\": \"CKV_X_1\", \"check_name\": \"" + XSS + "\", \"resource\": \"" + XSS + "\","
                + " \"severity\": \"HIGH\", \"file_path\": \"/" + XSS + ".tf\", \"file_line_range\": [1, 2],"
                + " \"guideline\": \"javascript:alert(1)\"},"
                + "{\"check_id\": \"CKV_X_2\", \"check_name\": \"at-sign link\", \"resource\": \"r\","
                + " \"severity\": \"LOW\", \"file_path\": \"/b.tf\", \"file_line_range\": [3, 3],"
                + " \"guideline\": \"https://@evil.example/\\\"><script>alert(2)</script>\"}"
                + "]}, \"summary\": {\"failed\": 2}}]";
        Files.write(report.toPath(), json.getBytes(StandardCharsets.UTF_8));
        fakeCli(codeScanScript("", 0));
        FreeStyleBuild b = j.buildAndAssertSuccess(codeJob(Severity.NONE));
        assertEquals(
                2, b.getAction(ScanResultAction.class).getCodeScans().get(0).getTotal());

        JenkinsRule.WebClient wc = j.createWebClient();
        HtmlPage page = wc.getPage(b, "cortexCloudScan");
        String html = page.getWebResponse().getContentAsString();
        // Payloads are shown as text.
        assertTrue(html.contains("&lt;script"));
        assertTrue(page.asNormalizedText().contains("<script>alert(1)</script>"));
        assertFalse(html.contains("<script>alert"));
        assertFalse(html.contains("<img src=x"));
        for (DomElement e : page.getDocumentElement().getElementsByTagName("*")) {
            assertFalse(e.hasAttribute("onerror"), "onerror attribute on <" + e.getTagName() + ">");
        }
        boolean atSignLink = false;
        for (HtmlAnchor a : page.getAnchors()) {
            String href = a.getHrefAttribute().trim().toLowerCase(java.util.Locale.ROOT);
            assertFalse(href.startsWith("javascript:"), href);
            if (a.getHrefAttribute().startsWith("https://@evil.example/")) {
                // A valid https URL to host evil.example: kept as a link, but attribute-escaped.
                atSignLink = true;
                assertEquals("https://@evil.example/\"><script>alert(2)</script>", a.getHrefAttribute());
            }
        }
        assertTrue(atSignLink);
    }
}
