package org.jenkinsci.plugins.cortexcloud.builder;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.AbstractProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import hudson.slaves.WorkspaceList;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.Builder;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import jenkins.MasterToSlaveFileCallable;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.cortexcloud.global.Config;
import org.jenkinsci.plugins.cortexcloud.publisher.CodeScanReport;
import org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction;
import org.jenkinsci.plugins.cortexcloud.scanner.AgentGitProbe;
import org.jenkinsci.plugins.cortexcloud.scanner.CliNotices;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanOutcome;
import org.jenkinsci.plugins.cortexcloud.scanner.CodeScanner;
import org.jenkinsci.plugins.cortexcloud.scanner.RepoInfo;
import org.jenkinsci.plugins.cortexcloud.scanner.Scanner;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;
import org.jenkinsci.plugins.cortexcloud.shared.CortexErrors;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Build step that scans source code with "cortexcli code scan" (IaC, secrets,
 * SCA vulnerabilities and licenses). Works in freestyle jobs and in Pipeline:
 *
 *     cortexScanCode()
 *     cortexScanCode directory: 'infra', severityThreshold: 'HIGH'
 *
 * Gating is done by the plugin from the findings: the CLI exits 0 in upload
 * modes even when there are findings, so the step counts findings at or above
 * the severity threshold. A CLI error (exit 2, a SCAN_ERROR block, or exit 1
 * without a report) always fails the build. Results are added to the build's
 * single ScanResultAction, next to any image scans.
 */
public class CodeBuildScanner extends AbstractBuildScanner {

    public static final String DEFAULT_DIRECTORY = ".";

    /** Directory to scan, relative to the workspace. Supports env-var expansion. */
    private String directory = DEFAULT_DIRECTORY;

    /** Repository ID (owner/repo) for --repo-id; derived from GIT_URL, the git remote, or JOB_NAME when blank. */
    private String repoId;

    /**
     * Branch for --branch. When blank: BRANCH_NAME ({@code PR-<n>}) for a pull request from a fork
     * (CHANGE_FORK set), else CHANGE_BRANCH (PR builds), BRANCH_NAME, GIT_BRANCH, or git.
     */
    private String branch;

    /** --upload-mode: upload (default), no-code or no-upload. */
    private String uploadMode = CortexConstants.UPLOAD_MODE_UPLOAD;

    /** Comma-separated --framework values. */
    private String frameworks;

    /** Comma-separated --skip-framework values. */
    private String skipFrameworks;

    /** One file or directory for --skip-path. */
    private String skipPath;

    /** Fail (or mark unstable) when any finding is at or above this severity. NONE never gates on findings. */
    private Severity severityThreshold = Severity.NONE;

    /** When true, a copy of the raw JSON report is kept in {@code <workspace>@tmp/cortex/}. */
    private boolean keepReport;

    /**
     * When true (default), findings at or above {@link #severityThreshold} fail the
     * build; when false they mark it UNSTABLE. There is no tenant-policy gate in
     * the code step (cortexcli does not report one), so this is the only gate.
     */
    private boolean failOnThresholdBreach = true;

    @DataBoundConstructor
    public CodeBuildScanner() {
        super();
    }

    public String getDirectory() {
        return Util.fixEmptyAndTrim(directory) == null ? DEFAULT_DIRECTORY : directory;
    }

    @DataBoundSetter
    public void setDirectory(String directory) {
        this.directory = Util.fixEmptyAndTrim(directory);
    }

    public String getRepoId() {
        return repoId;
    }

    @DataBoundSetter
    public void setRepoId(String repoId) {
        this.repoId = Util.fixEmptyAndTrim(repoId);
    }

    public String getBranch() {
        return branch;
    }

    @DataBoundSetter
    public void setBranch(String branch) {
        this.branch = Util.fixEmptyAndTrim(branch);
    }

    public String getUploadMode() {
        return Util.fixEmptyAndTrim(uploadMode) == null ? CortexConstants.UPLOAD_MODE_UPLOAD : uploadMode;
    }

    @DataBoundSetter
    public void setUploadMode(String uploadMode) {
        this.uploadMode = Util.fixEmptyAndTrim(uploadMode);
    }

    public String getFrameworks() {
        return frameworks;
    }

    @DataBoundSetter
    public void setFrameworks(String frameworks) {
        this.frameworks = Util.fixEmptyAndTrim(frameworks);
    }

    public String getSkipFrameworks() {
        return skipFrameworks;
    }

    @DataBoundSetter
    public void setSkipFrameworks(String skipFrameworks) {
        this.skipFrameworks = Util.fixEmptyAndTrim(skipFrameworks);
    }

    public String getSkipPath() {
        return skipPath;
    }

    @DataBoundSetter
    public void setSkipPath(String skipPath) {
        this.skipPath = Util.fixEmptyAndTrim(skipPath);
    }

    public Severity getSeverityThreshold() {
        return severityThreshold == null ? Severity.NONE : severityThreshold;
    }

    @DataBoundSetter
    public void setSeverityThreshold(Severity severityThreshold) {
        this.severityThreshold = severityThreshold;
    }

    public boolean isFailOnThresholdBreach() {
        return failOnThresholdBreach;
    }

    @DataBoundSetter
    public void setFailOnThresholdBreach(boolean failOnThresholdBreach) {
        this.failOnThresholdBreach = failOnThresholdBreach;
    }

    public boolean isKeepReport() {
        return keepReport;
    }

    @DataBoundSetter
    public void setKeepReport(boolean keepReport) {
        this.keepReport = keepReport;
    }

    /** Allowed uploadMode values. */
    static final List<String> UPLOAD_MODES = List.of(
            CortexConstants.UPLOAD_MODE_UPLOAD,
            CortexConstants.UPLOAD_MODE_NO_CODE,
            CortexConstants.UPLOAD_MODE_NO_UPLOAD);

    /** Prefix of kept reports, so the stale-report cleanup (code-scan-*.json) leaves them alone. */
    static final String KEPT_REPORT_PREFIX = "kept-";

    /** @return the allowed upload mode in lowercase, or null when {@code value} is not one of them. */
    static String normalizeUploadMode(String value) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return CortexConstants.UPLOAD_MODE_UPLOAD;
        }
        v = v.toLowerCase(Locale.ROOT);
        return UPLOAD_MODES.contains(v) ? v : null;
    }

    /**
     * A value that starts with {@code -} would be read by the CLI as an option.
     *
     * @param list check each comma-separated entry too
     * @return an error message, or null when the value is acceptable
     */
    static String checkNoLeadingDash(String name, String value, boolean list) {
        if (value == null) {
            return null;
        }
        boolean bad = value.trim().startsWith("-");
        if (!bad && list) {
            for (String part : value.split(",")) {
                if (part.trim().startsWith("-")) {
                    bad = true;
                    break;
                }
            }
        }
        return bad ? name + " must not start with '-' (got '" + value + "')" : null;
    }

    /** Unique report file name: build number, scan index and a short random id. */
    static String reportFileName(int buildNumber, int index) {
        return "code-scan-" + buildNumber + "-" + index + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".json";
    }

    /** Step inputs after env expansion, validation and repository/branch detection. */
    record Inputs(
            String mode,
            String dir,
            FilePath scanDir,
            String repoId,
            String repoUrl,
            String branch,
            String frameworks,
            String skipFrameworks,
            String skipPath,
            Severity threshold) {}

    /** How a completed scan ends the step: the build result and the line to log or abort with. */
    record GateDecision(boolean passed, boolean unstable, String breach) {
        /** @return true when the step must abort the build. */
        boolean fails() {
            return !passed && !unstable;
        }
    }

    /**
     * Gating rules for a completed scan (no CLI error): findings at or above the
     * threshold fail the build, or mark it UNSTABLE when {@code failOnThresholdBreach}
     * is false. Findings with an unknown or empty severity never gate.
     */
    static GateDecision gate(
            CodeScanOutcome outcome, Severity threshold, String repoId, boolean failOnThresholdBreach) {
        String breach = outcome.breachMessage(threshold, repoId);
        boolean passed = breach == null;
        return new GateDecision(passed, !passed && !failOnThresholdBreach, breach);
    }

    @Override
    public void perform(
            @NonNull Run<?, ?> run,
            @NonNull FilePath workspace,
            @NonNull EnvVars env,
            @NonNull Launcher launcher,
            @NonNull TaskListener listener)
            throws InterruptedException, IOException {

        Config config = Config.get();
        if (config == null) {
            abort("Cortex: global configuration is not available");
        }

        // Pipeline passes the step's env (withEnv, checkout values); overlay it on
        // the run environment so GIT_* from either source is used. Same merge as
        // the environment the CLI process gets (Scanner.mergeEnv).
        EnvVars all = Scanner.mergeEnv(run.getEnvironment(listener), env);
        Inputs in = resolve(all, workspace, launcher, listener);
        FilePath cortexTmp = prepareReportDir(workspace);

        // The action is attached here, after the checks above, and every path below records a report,
        // so a build never shows an empty results page.
        ScanResultAction action = ScanResultAction.forRun(run);
        int index = action.reserveCodeIndex();
        CodeScanOutcome outcome =
                runScan(run, workspace, env, launcher, listener, config, in, cortexTmp, action, index);
        for (String w : outcome.getWarnings()) {
            listener.getLogger().println("[Cortex] WARNING: " + w);
        }

        if (outcome.isError()) {
            action.addCodeReport(
                    newReport(index, in, outcome.getExitCode(), false, outcome, outcome.getErrorMessage()));
            // Errors always fail the build: there are no results to trust.
            throw new AbortException(outcome.getErrorMessage());
        }

        listener.getLogger().println("[Cortex] " + outcome.consoleSummary().replace("\n", "\n[Cortex] "));
        // Findings with an unknown or empty severity are not a breach: they are reported, never gated.
        int unevaluated = outcome.unevaluated(in.threshold());
        if (unevaluated > 0) {
            listener.getLogger().println("[Cortex] WARNING: " + CodeScanOutcome.unevaluatedMessage(unevaluated));
        }

        GateDecision decision = gate(outcome, in.threshold(), in.repoId(), isFailOnThresholdBreach());
        record(action, index, in, outcome, decision, unevaluated);

        if (decision.fails()) {
            throw new AbortException(decision.breach());
        }
        if (decision.unstable()) {
            listener.getLogger()
                    .println("[Cortex] " + decision.breach()
                            + " (marking the build UNSTABLE: failOnThresholdBreach is false)");
            run.setResult(Result.UNSTABLE);
        }
    }

    /** Expands, validates and detects every step input. Aborts before the CLI runs on any bad value. */
    private Inputs resolve(EnvVars all, FilePath workspace, Launcher launcher, TaskListener listener)
            throws IOException, InterruptedException {
        String mode = normalizeUploadMode(all.expand(getUploadMode()));
        if (mode == null) {
            abort("Cortex: uploadMode must be one of " + String.join(", ", UPLOAD_MODES) + " (got '"
                    + all.expand(getUploadMode()) + "')");
        }

        String dir = all.expand(getDirectory());
        FilePath scanDir = resolveScanDir(workspace, dir);

        // Git metadata of the scanned directory fills in what the env does not
        // provide (a Pipeline git step does not set env.GIT_BRANCH / GIT_URL).
        RepoInfo.GitProbe git = new AgentGitProbe(launcher, scanDir, workspace, all);
        RepoInfo.Resolved url = RepoInfo.resolveRepoUrlWithSource(all, git);
        String repoUrl = url == null ? null : url.getValue();

        RepoInfo.Resolved repo = RepoInfo.resolveRepoIdWithSource(all.expand(Util.fixNull(repoId)), url, all);
        if (repo == null || Util.fixEmptyAndTrim(repo.getValue()) == null) {
            abort("Cortex: could not determine the repository ID. Set 'repoId' (e.g. owner/repo).");
        }
        if (!RepoInfo.isValidRepoId(repo.getValue())) {
            // Fail before running the CLI, which rejects it with exit 2.
            abort("Cortex: " + RepoInfo.INVALID_REPO_ID_MESSAGE + " (got '" + repo.getValue() + "')");
        }
        String resolvedRepoId = repo.getValue();

        RepoInfo.Resolved br = RepoInfo.resolveBranchWithSource(all.expand(Util.fixNull(branch)), all, git, mode);
        String resolvedBranch = br == null ? null : br.getValue();
        for (String w : resolutionWarnings(git, scanDir.getRemote(), repo, mode)) {
            listener.getLogger().println("[Cortex] " + w);
        }
        listener.getLogger().println("[Cortex] " + describeResolution(repo, url, resolvedBranch == null ? null : br));
        if (br != null && br.getNote() != null) {
            listener.getLogger().println("[Cortex] " + br.getNote());
        }
        if (resolvedBranch == null && RepoInfo.isBranchRequired(mode)) {
            // cortexcli exits 2 ("Input `branch` is missing") in upload modes; fail before downloading it.
            String several = br == null || br.getCandidates().isEmpty()
                    ? ""
                    : " Several branches point at this commit: " + String.join(", ", br.getCandidates()) + ".";
            abort("Cortex: " + RepoInfo.BRANCH_REQUIRED_MESSAGE + several);
        }

        String frameworksValue = expandOrNull(frameworks, all);
        String skipFrameworksValue = expandOrNull(skipFrameworks, all);
        String skipPathValue = expandOrNull(skipPath, all);
        String optionError = firstNonNull(
                checkNoLeadingDash("frameworks", frameworksValue, true),
                checkNoLeadingDash("skipFrameworks", skipFrameworksValue, true),
                checkNoLeadingDash("skipPath", skipPathValue, false),
                checkNoLeadingDash("repoId", resolvedRepoId, false),
                checkNoLeadingDash("branch", resolvedBranch, false));
        if (optionError != null) {
            abort("Cortex: " + optionError);
        }
        return new Inputs(
                mode,
                dir,
                scanDir,
                resolvedRepoId,
                repoUrl,
                resolvedBranch,
                frameworksValue,
                skipFrameworksValue,
                skipPathValue,
                getSeverityThreshold());
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** @return the scan directory, after checking it is a directory inside the workspace (symlinks resolved). */
    private static FilePath resolveScanDir(FilePath workspace, String dir) throws IOException, InterruptedException {
        String dirError = checkRelativeDirectory(dir);
        if (dirError != null) {
            abort("Cortex: " + dirError + " (got '" + dir + "')");
        }
        FilePath scanDir = workspace.child(dir);
        if (!isInside(workspace, scanDir) || !scanDir.act(new RealPathInside(workspace.getRemote()))) {
            // The second check resolves symlinks on the agent, so a link that points
            // outside the workspace is rejected too.
            abort("Cortex: the code scan directory must be inside the workspace (got '" + dir + "')");
        }
        if (!scanDir.isDirectory()) {
            abort("Cortex: code scan directory does not exist: " + scanDir.getRemote());
        }
        return scanDir;
    }

    /** @return {@code <workspace>@tmp/cortex}, created, after checking it does not resolve outside {@code @tmp}. */
    private static FilePath prepareReportDir(FilePath workspace) throws IOException, InterruptedException {
        FilePath tempDir = WorkspaceList.tempDir(workspace);
        if (tempDir == null) {
            abort("Cortex: cannot determine a temporary directory for workspace " + workspace.getRemote());
        }
        FilePath cortexTmp = tempDir.child(CortexConstants.TEMP_DIR);
        cortexTmp.mkdirs();
        // Resolved on the agent before every scan: the temporary report, the stale-report
        // cleanup and keepReport all use this directory, so a symlink out of @tmp is refused.
        if (!cortexTmp.act(new RealPathInside(tempDir.getRemote()))) {
            abort("Cortex: not running the code scan: " + cortexTmp.getRemote() + " resolves outside "
                    + tempDir.getRemote() + ". Remove the symbolic link and run the build again.");
        }
        return cortexTmp;
    }

    /**
     * Runs the CLI. When it ends with an exception, an error report is recorded
     * before the exception is rethrown, so the results page always shows the scan.
     */
    private CodeScanOutcome runScan(
            Run<?, ?> run,
            FilePath workspace,
            EnvVars stepEnv,
            Launcher launcher,
            TaskListener listener,
            Config config,
            Inputs in,
            FilePath cortexTmp,
            ScanResultAction action,
            int index)
            throws IOException, InterruptedException {
        String reportName = reportFileName(run.getNumber(), index);
        FilePath reportFile = cortexTmp.child(reportName);
        FilePath keepCopy = keepReport ? cortexTmp.child(KEPT_REPORT_PREFIX + reportName) : null;

        CodeScanner scanner = new CodeScanner(
                run,
                workspace,
                launcher,
                listener,
                config,
                in.scanDir(),
                reportFile,
                in.repoId(),
                in.repoUrl(),
                in.branch(),
                in.mode(),
                in.frameworks(),
                in.skipFrameworks(),
                in.skipPath(),
                timeoutSecondsOrNull());
        scanner.withStepEnv(stepEnv);

        // failOnUnparseableResults=false turns "threshold set but no usable report"
        // into a warning; CLI crashes and errors still fail the build.
        Severity missingReportGate = isFailOnUnparseableResults() ? in.threshold() : Severity.NONE;
        String prefix = "Cortex: code scan of " + in.repoId();
        try {
            return scanner.scan(missingReportGate, keepCopy);
        } catch (InterruptedException e) {
            action.addCodeReport(errorReport(index, in, prefix + " was interrupted"));
            throw e;
        } catch (AbortException e) {
            action.addCodeReport(errorReport(index, in, e.getMessage()));
            throw e;
        } catch (RuntimeException e) {
            action.addCodeReport(errorReport(index, in, prefix + " failed: " + CortexErrors.describe(e)));
            throw e;
        } catch (IOException e) {
            if (config.isDebug()) {
                e.printStackTrace(listener.getLogger());
            }
            String message = Util.fixEmptyAndTrim(e.getMessage());
            if (message == null || "null".equalsIgnoreCase(message)) {
                message = CortexErrors.describe(e);
            }
            String full = prefix + " failed: " + message;
            action.addCodeReport(errorReport(index, in, full));
            throw new AbortException(full);
        }
    }

    /** Adds the report of a completed scan, with its notices and gating result, to the build. */
    private static void record(
            ScanResultAction action,
            int index,
            Inputs in,
            CodeScanOutcome outcome,
            GateDecision decision,
            int unevaluated) {
        CodeScanReport report = newReport(index, in, outcome.getExitCode(), decision.passed(), outcome, null);
        boolean scaSkipped = CliNotices.isScaSkippedForNode(outcome.getStdout());
        List<String> notices = new ArrayList<>();
        if (scaSkipped) {
            notices.add(CliNotices.SCA_SKIPPED_NOTICE);
        }
        notices.addAll(outcome.getWarnings());
        report.setNotices(notices);
        report.setScaSkipped(scaSkipped);
        report.setUnevaluatedCount(unevaluated);
        report.setUnstable(decision.unstable());
        action.addCodeReport(report);
    }

    private static CodeScanReport newReport(
            int index, Inputs in, int exitCode, boolean passed, CodeScanOutcome outcome, String errorMessage) {
        CodeScanReport r = new CodeScanReport(
                index,
                in.scanDir().getRemote(),
                in.repoId(),
                in.branch(),
                in.mode(),
                in.threshold().name(),
                exitCode,
                passed,
                errorMessage == null && outcome != null ? outcome.getResult() : null,
                errorMessage);
        r.setRelativeDirectory(in.dir());
        return r;
    }

    /** Exit code recorded when the step failed before the CLI returned one. */
    static final int NO_EXIT_CODE = -1;

    /** Error report for a scan that ended before the CLI produced an outcome. */
    private static CodeScanReport errorReport(int index, Inputs in, String message) {
        String m = Util.fixEmptyAndTrim(message);
        return newReport(
                index,
                in,
                NO_EXIT_CODE,
                false,
                null,
                m == null ? "Cortex: code scan of " + in.repoId() + " failed" : m);
    }

    /**
     * Log lines about repository detection: git refused the directory
     * (safe.directory), or, in the upload modes, the repo id fell back to the job
     * name because no repository was detected.
     */
    static List<String> resolutionWarnings(RepoInfo.GitProbe git, String dir, RepoInfo.Resolved repo, String mode) {
        List<String> out = new ArrayList<>();
        if (git != null && git.isRefused()) {
            out.add(RepoInfo.safeDirectoryMessage(dir));
        }
        if (RepoInfo.isBranchRequired(mode) && repo != null && RepoInfo.SOURCE_JOB_NAME.equals(repo.getSource())) {
            out.add("WARNING: " + RepoInfo.repoNotDetectedMessage(repo.getValue()));
        }
        return out;
    }

    /**
     * One log line with what was resolved and where it came from, for example
     * {@code Repository: owner/repo (from git remote), URL: https://github.com/owner/repo.git
     * (from git remote), branch: main (from git)}. The URL is already free of user-info.
     */
    static String describeResolution(RepoInfo.Resolved repo, RepoInfo.Resolved url, RepoInfo.Resolved branch) {
        StringBuilder sb = new StringBuilder("Repository: ")
                .append(repo.getValue())
                .append(" (from ")
                .append(repo.getSource())
                .append(')');
        if (url != null && url.getValue() != null) {
            sb.append(", URL: ")
                    .append(url.getValue())
                    .append(" (from ")
                    .append(url.getSource())
                    .append(')');
        } else if (url != null) {
            sb.append(", URL: ").append(RepoInfo.URL_OMITTED_NOTE);
        }
        sb.append(", branch: ");
        if (branch == null) {
            sb.append("not detected");
        } else {
            sb.append(branch.getValue())
                    .append(" (from ")
                    .append(branch.getSource())
                    .append(')');
        }
        return sb.toString();
    }

    /**
     * Checks a workspace-relative directory: absolute paths (Unix, Windows drive
     * or home) and ".." segments that climb above the workspace are rejected.
     *
     * @return an error message, or null when the path is acceptable
     */
    static String checkRelativeDirectory(String dir) {
        if (Util.fixEmptyAndTrim(dir) == null) {
            return null;
        }
        String d = dir.trim().replace('\\', '/');
        if (d.startsWith("/") || d.matches("^[A-Za-z]:.*") || d.startsWith("~")) {
            return "the code scan directory must be relative to the workspace";
        }
        int depth = 0;
        for (String seg : d.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                depth--;
                if (depth < 0) {
                    return "the code scan directory must be inside the workspace";
                }
            } else {
                depth++;
            }
        }
        return null;
    }

    /** Compares normalized remote paths: child equals or is below parent. */
    static boolean isInside(FilePath parent, FilePath child) {
        String p = normalize(parent.getRemote());
        String c = normalize(child.getRemote());
        return c.equals(p) || c.startsWith(p.endsWith("/") ? p : p + "/");
    }

    /**
     * Runs on the agent: true when the real path (symlinks resolved) of the
     * target directory is the real path of the workspace or below it. A target
     * that does not exist yet returns true; the existence check reports it.
     */
    static final class RealPathInside extends MasterToSlaveFileCallable<Boolean> {
        private static final long serialVersionUID = 1L;
        private final String workspace;

        RealPathInside(String workspace) {
            this.workspace = workspace;
        }

        @Override
        public Boolean invoke(File target, VirtualChannel channel) throws IOException {
            Path t = target.toPath();
            if (!Files.exists(t)) {
                return Boolean.TRUE;
            }
            Path realWs = Paths.get(workspace).toRealPath();
            Path realTarget = t.toRealPath();
            return realTarget.startsWith(realWs);
        }
    }

    private static String normalize(String path) {
        String s = path.replace('\\', '/');
        Deque<String> out = new ArrayDeque<>();
        boolean abs = s.startsWith("/");
        for (String seg : s.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!out.isEmpty()) {
                    out.removeLast();
                }
            } else {
                out.addLast(seg);
            }
        }
        return (abs ? "/" : "") + String.join("/", out);
    }

    /**
     * Returns the comma/space-separated entries of value that are not known
     * frameworks (case-insensitive). Entries containing $ are skipped (expanded at
     * build time).
     */
    static List<String> unknownFrameworks(String value) {
        List<String> bad = new ArrayList<>();
        if (Util.fixEmptyAndTrim(value) == null) {
            return bad;
        }
        for (String part : value.split("[,\\s]+")) {
            if (part.isEmpty() || part.contains("$")) {
                continue;
            }
            if (!CortexConstants.CODE_FRAMEWORKS.contains(part.toUpperCase(Locale.ROOT))) {
                bad.add(part);
            }
        }
        return bad;
    }

    static FormValidation checkFrameworkList(String value) {
        List<String> bad = unknownFrameworks(value);
        if (bad.isEmpty()) {
            return FormValidation.ok();
        }
        return FormValidation.error("Unknown framework: " + String.join(", ", bad) + ". Valid values: "
                + String.join(", ", CortexConstants.CODE_FRAMEWORKS));
    }

    private static String expandOrNull(String value, EnvVars env) {
        return Util.fixEmptyAndTrim(value) == null ? null : env.expand(value);
    }

    /**
     * Descriptor for CodeBuildScanner. Registers the step for freestyle and
     * Pipeline jobs and provides form validation.
     */
    @Extension
    @Symbol("cortexScanCode")
    public static final class DescriptorImpl extends BuildStepDescriptor<Builder> {

        /**
         * Requires the caller to be allowed to configure the job (or, when there
         * is no job in context, to administer Jenkins) before returning any form
         * feedback, so these endpoints cannot be probed without authority.
         */
        private static void checkConfigurePermission(Item item) {
            if (item == null) {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            } else {
                item.checkPermission(Item.CONFIGURE);
            }
        }

        /** Static list: no permission is needed without a job; with one, the caller must be able to configure it. */
        @POST
        public ListBoxModel doFillUploadModeItems(@AncestorInPath Item item) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            ListBoxModel items = new ListBoxModel();
            items.add("Upload results to Cortex Cloud", CortexConstants.UPLOAD_MODE_UPLOAD);
            items.add("Upload results without code blocks", CortexConstants.UPLOAD_MODE_NO_CODE);
            items.add("Do not upload (results in Jenkins only)", CortexConstants.UPLOAD_MODE_NO_UPLOAD);
            return items;
        }

        @POST
        public FormValidation doCheckDirectory(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            if (value != null && value.contains("$")) {
                return FormValidation.ok(); // expanded and checked at build time
            }
            if (checkRelativeDirectory(value) != null) {
                return FormValidation.error("Use a path inside the workspace, e.g. . or src");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckRepoId(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            if (Util.fixEmptyAndTrim(value) == null || value.contains("$")) {
                return FormValidation.ok(); // blank is derived; $VAR is expanded and validated at build time
            }
            if (!RepoInfo.isValidRepoId(value)) {
                return FormValidation.error(RepoInfo.INVALID_REPO_ID_MESSAGE);
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckFrameworks(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            return checkFrameworkList(value);
        }

        @POST
        public FormValidation doCheckSkipFrameworks(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            return checkFrameworkList(value);
        }

        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        @Override
        @NonNull
        public String getDisplayName() {
            return "Scan code with Cortex Cloud";
        }
    }
}
