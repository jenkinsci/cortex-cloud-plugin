package org.jenkinsci.plugins.cortexcloud.builder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import hudson.Functions;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.AccessDeniedException3;
import hudson.util.FormValidation;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlSelect;
import org.jenkinsci.plugins.cortexcloud.scanner.RepoInfo;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** JenkinsRule tests for the {@link CodeBuildScanner} build step. */
@WithJenkins
class CodeBuildScannerTest {

    private static CodeBuildScanner.DescriptorImpl descriptor(JenkinsRule j) {
        return j.jenkins.getDescriptorByType(CodeBuildScanner.DescriptorImpl.class);
    }

    @Test
    void descriptorIsRegistered(JenkinsRule j) {
        assertNotNull(descriptor(j));
        assertEquals("Scan code with Cortex Cloud", descriptor(j).getDisplayName());
    }

    @Test
    void defaults() {
        CodeBuildScanner s = new CodeBuildScanner();
        assertEquals(".", s.getDirectory());
        assertEquals("upload", s.getUploadMode());
        assertEquals(Severity.NONE, s.getSeverityThreshold());
        assertTrue(s.isFailOnUnparseableResults());
        assertNull(s.getRepoId());
        assertNull(s.getBranch());
        assertTrue(s.isFailBuildOnPolicyViolation());
        assertFalse(s.isKeepReport());
    }

    @Test
    void configRoundTrip(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        CodeBuildScanner step = new CodeBuildScanner();
        step.setDirectory("src");
        step.setRepoId("owner/repo");
        step.setBranch("main");
        step.setUploadMode("no-upload");
        step.setFrameworks("TERRAFORM,KUBERNETES");
        step.setSkipFrameworks("HELM");
        step.setSkipPath("vendor");
        step.setSeverityThreshold(Severity.HIGH);
        step.setTimeout(300);
        step.setFailBuildOnPolicyViolation(false);
        step.setFailOnUnparseableResults(false);
        step.setKeepReport(true);
        p.getBuildersList().add(step);

        j.configRoundtrip(p);

        CodeBuildScanner r = p.getBuildersList().get(CodeBuildScanner.class);
        assertNotNull(r);
        assertEquals("src", r.getDirectory());
        assertEquals("owner/repo", r.getRepoId());
        assertEquals("main", r.getBranch());
        assertEquals("no-upload", r.getUploadMode());
        assertEquals("TERRAFORM,KUBERNETES", r.getFrameworks());
        assertEquals("HELM", r.getSkipFrameworks());
        assertEquals("vendor", r.getSkipPath());
        assertEquals(Severity.HIGH, r.getSeverityThreshold());
        assertEquals(300, r.getTimeout());
        assertFalse(r.isFailBuildOnPolicyViolation());
        assertFalse(r.isFailOnUnparseableResults());
        assertTrue(r.isKeepReport());
    }

    @Test
    void severityDropdownLabels(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        CodeBuildScanner code = new CodeBuildScanner();
        p.getBuildersList().add(code);
        p.getBuildersList().add(new ImageBuildScanner("alpine:3.19"));
        // The options are rendered on the server, so the page is read without running its JavaScript.
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setJavaScriptEnabled(false);
        HtmlPage page = wc.getPage(p, "configure");
        List<String> noneLabels = new ArrayList<>();
        for (DomElement e : page.getElementsByName("severityThreshold")) {
            HtmlSelect select = (HtmlSelect) e;
            // Values stay the enum names; only the NONE label differs per step.
            noneLabels.add(select.getOptionByValue("NONE").getText().trim());
            assertEquals(
                    "Critical only",
                    select.getOptionByValue("CRITICAL").getText().trim());
        }
        // Builders render in order: code step, then image step.
        assertEquals(List.of("None (report only)", "None (use CLI exit code only)"), noneLabels);
    }

    @Test
    void uploadModeAndOptionValidation() {
        assertEquals("upload", CodeBuildScanner.normalizeUploadMode(null));
        assertEquals("no-code", CodeBuildScanner.normalizeUploadMode(" NO-CODE "));
        assertNull(CodeBuildScanner.normalizeUploadMode("all"));
        assertNull(CodeBuildScanner.normalizeUploadMode("--upload"));
        assertNull(CodeBuildScanner.checkNoLeadingDash("frameworks", "TERRAFORM,SECRETS", true));
        assertEquals(
                "frameworks must not start with '-' (got 'TERRAFORM,--x')",
                CodeBuildScanner.checkNoLeadingDash("frameworks", "TERRAFORM,--x", true));
        assertNotNull(CodeBuildScanner.checkNoLeadingDash("skipPath", "--output-file-path", false));
        assertNull(CodeBuildScanner.checkNoLeadingDash("skipPath", "a/-b", false));
        assertNull(CodeBuildScanner.checkNoLeadingDash("branch", null, false));
    }

    @Test
    void resolutionWarnings() {
        RepoInfo.GitProbe refused = new RepoInfo.GitProbe() {
            @Override
            public String run(String... args) {
                return null;
            }

            @Override
            public boolean isRefused() {
                return true;
            }
        };
        RepoInfo.Resolved fromJob = RepoInfo.resolveRepoIdWithSource(null, null, Map.of("JOB_NAME", "job"));
        List<String> w = CodeBuildScanner.resolutionWarnings(refused, "/ws", fromJob, "upload");
        assertEquals(2, w.size());
        assertTrue(w.get(0).startsWith("git refused to read /ws (dubious ownership)."));
        assertEquals(
                "WARNING: Repository not detected; results will be uploaded as jenkins/job. Set repoId on the step"
                        + " to change this.",
                w.get(1));
        assertEquals(
                1,
                CodeBuildScanner.resolutionWarnings(args -> null, "/ws", fromJob, "no-code")
                        .size());
        assertTrue(CodeBuildScanner.resolutionWarnings(args -> null, "/ws", fromJob, "no-upload")
                .isEmpty());
        RepoInfo.Resolved explicit = RepoInfo.resolveRepoIdWithSource("o/r", null, Map.of("JOB_NAME", "job"));
        assertTrue(CodeBuildScanner.resolutionWarnings(args -> null, "/ws", explicit, "upload")
                .isEmpty());
    }

    @Test
    void uploadModeItemsNeedNoPermissionWithoutItem(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(
                new MockAuthorizationStrategy().grant(Jenkins.READ).everywhere().to("reader"));
        FreeStyleProject p = j.createFreeStyleProject();
        User reader = User.getById("reader", true);
        try (ACLContext ignored = ACL.as2(reader.impersonate2())) {
            assertEquals(3, descriptor(j).doFillUploadModeItems(null).size());
            assertThrows(AccessDeniedException3.class, () -> descriptor(j).doFillUploadModeItems(p));
        }
    }

    @Test
    void reportFileNamesAreUnique() {
        String a = CodeBuildScanner.reportFileName(7, 1);
        String b = CodeBuildScanner.reportFileName(7, 1);
        assertTrue(a.startsWith("code-scan-7-1-") && a.endsWith(".json"));
        assertFalse(a.equals(b));
    }

    @Test
    void dropdownsAndValidation(JenkinsRule j) {
        assertEquals(3, descriptor(j).doFillUploadModeItems(null).size());
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckDirectory(null, "src").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckDirectory(null, "/abs").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckDirectory(null, "../x").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckDirectory(null, "C:\\x").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckDirectory(null, "a/../b").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckDirectory(null, "${DIR}").kind);
    }

    @Test
    void repoIdValidation(JenkinsRule j) {
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckRepoId(null, "").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckRepoId(null, null).kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckRepoId(null, "my-org/my-repo").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckRepoId(null, "${REPO}").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckRepoId(null, "codescan-noupload").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckRepoId(null, "/repo").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckRepoId(null, "org/").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckRepoId(null, "org//repo").kind);
    }

    @Test
    void invalidRepoIdFailsBeforeRunningCli(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("codescan-noupload");
        CodeBuildScanner step = new CodeBuildScanner();
        step.setRepoId("codescan-noupload");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("repoId must be in owner/repo format, e.g. my-org/my-repo", b);
        j.assertLogNotContains("Downloading Cortex CLI", b);
    }

    @Test
    void directoryEscapeRules() {
        assertNull(CodeBuildScanner.checkRelativeDirectory("."));
        assertNull(CodeBuildScanner.checkRelativeDirectory("src/infra"));
        assertNull(CodeBuildScanner.checkRelativeDirectory("a/../b"));
        assertNull(CodeBuildScanner.checkRelativeDirectory("./a/./b/.."));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory("/etc"));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory("~/x"));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory("C:/Windows"));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory("..\\x"));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory("a/../../x"));
        assertNotNull(CodeBuildScanner.checkRelativeDirectory(".."));

        hudson.FilePath ws = new hudson.FilePath(new java.io.File("/ws/job"));
        assertTrue(CodeBuildScanner.isInside(ws, new hudson.FilePath(new java.io.File("/ws/job/src"))));
        assertTrue(CodeBuildScanner.isInside(ws, new hudson.FilePath(new java.io.File("/ws/job"))));
        assertFalse(CodeBuildScanner.isInside(ws, new hudson.FilePath(new java.io.File("/ws/job2"))));
        assertFalse(CodeBuildScanner.isInside(ws, new hudson.FilePath(new java.io.File("/ws/job/../other"))));
    }

    @Test
    void directoryOutsideWorkspaceFailsBeforeRunningCli(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        CodeBuildScanner step = new CodeBuildScanner();
        step.setDirectory("../../etc");
        step.setRepoId("owner/repo");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("must be inside the workspace", b);
        j.assertLogNotContains("Downloading Cortex CLI", b);
    }

    @Test
    void realPathCheckRejectsSymlinkOutOfWorkspace(@TempDir Path tmp) throws Exception {
        assumeFalse(Functions.isWindows(), "symlinks");
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.createDirectories(ws.resolve("src/inner"));
        Files.createSymbolicLink(ws.resolve("escape"), outside);
        Files.createSymbolicLink(ws.resolve("ok-link"), ws.resolve("src"));

        CodeBuildScanner.RealPathInside check = new CodeBuildScanner.RealPathInside(ws.toString());
        assertTrue(check.invoke(ws.toFile(), null));
        assertTrue(check.invoke(ws.resolve("src/inner").toFile(), null));
        assertTrue(check.invoke(ws.resolve("ok-link").toFile(), null));
        assertFalse(check.invoke(ws.resolve("escape").toFile(), null));
        // Missing target: left to the existence check.
        assertTrue(check.invoke(ws.resolve("missing").toFile(), null));

        // Workspace reached through a symlink: still compared by real path.
        Path wsLink = Files.createSymbolicLink(tmp.resolve("ws-link"), ws);
        CodeBuildScanner.RealPathInside viaLink = new CodeBuildScanner.RealPathInside(wsLink.toString());
        assertTrue(viaLink.invoke(wsLink.resolve("src").toFile(), null));
        assertFalse(viaLink.invoke(wsLink.resolve("escape").toFile(), null));
    }

    @Test
    void symlinkOutsideWorkspaceFailsBeforeRunningCli(JenkinsRule j, @TempDir Path tmp) throws Exception {
        assumeFalse(Functions.isWindows(), "symlinks");
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.createSymbolicLink(ws.resolve("escape"), outside);

        FreeStyleProject p = j.createFreeStyleProject();
        p.setCustomWorkspace(ws.toString());
        CodeBuildScanner step = new CodeBuildScanner();
        step.setDirectory("escape");
        step.setRepoId("owner/repo");
        step.setBranch("main");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
        j.assertLogContains("the code scan directory must be inside the workspace (got 'escape')", b);
        j.assertLogNotContains("Downloading Cortex CLI", b);
        assertTrue(new File(outside.toString()).isDirectory());
    }

    @Test
    void frameworkValidation(JenkinsRule j) {
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckFrameworks(null, "").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckFrameworks(null, "TERRAFORM,SECRETS,SCA").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckFrameworks(null, "terraform, kubernetes").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckFrameworks(null, "${FW},HELM").kind);
        FormValidation bad = descriptor(j).doCheckFrameworks(null, "TERRAFORM,TERRAFROM");
        assertEquals(FormValidation.Kind.ERROR, bad.kind);
        assertTrue(bad.getMessage().contains("TERRAFROM"));
        assertEquals(FormValidation.Kind.ERROR, descriptor(j).doCheckSkipFrameworks(null, "python").kind);
        assertEquals(FormValidation.Kind.OK, descriptor(j).doCheckSkipFrameworks(null, "git").kind);
    }
}
