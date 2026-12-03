package org.jenkinsci.plugins.cortexcloud.scanner;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import jenkins.MasterToSlaveFileCallable;
import jenkins.util.SystemProperties;
import org.jenkinsci.plugins.cortexcloud.global.Config;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;
import org.jenkinsci.plugins.cortexcloud.shared.CortexErrors;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;

/**
 * Scans a source directory with "cortexcli code scan".
 *
 * The CLI writes its JSON report to the workspace temp directory
 * ({@code <workspace>@tmp/cortex/code-scan-<build>-<n>-<id>.json}). The report is
 * parsed on the agent and deleted afterwards, so nothing is left in the
 * workspace unless the step's keepReport option keeps a copy
 * ({@code kept-code-scan-*.json}) in the same directory.
 */
public class CodeScanner extends Scanner {

    /** Extra seconds given to the process after the CLI's own --timeout. */
    public static final int PROCESS_TIMEOUT_GRACE_SECONDS = 60;

    private final FilePath scanDir;
    private final FilePath reportFile;
    private final String repoId;
    private final String repoUrl;
    private final String branch;
    private final String uploadMode;
    private final String frameworks;
    private final String skipFrameworks;
    private final String skipPath;
    private final Integer timeoutSeconds;

    public CodeScanner(
            Run<?, ?> run,
            FilePath workspace,
            Launcher launcher,
            TaskListener listener,
            Config config,
            FilePath scanDir,
            FilePath reportFile,
            String repoId,
            String repoUrl,
            String branch,
            String uploadMode,
            String frameworks,
            String skipFrameworks,
            String skipPath,
            Integer timeoutSeconds) {
        super(run, workspace, launcher, listener, config);
        this.scanDir = scanDir;
        this.reportFile = reportFile;
        this.repoId = repoId;
        this.repoUrl = repoUrl;
        this.branch = branch;
        this.uploadMode = uploadMode;
        this.frameworks = frameworks;
        this.skipFrameworks = skipFrameworks;
        this.skipPath = skipPath;
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Runs the scan, parses the report on the agent and deletes it.
     *
     * @param threshold severity threshold (a missing report is an error unless NONE)
     * @param keepCopy  when non-null, the raw report is copied here before it is deleted
     */
    public CodeScanOutcome scan(Severity threshold, FilePath keepCopy) throws IOException, InterruptedException {
        FilePath parent = reportFile.getParent();
        if (parent != null) {
            parent.mkdirs();
            deleteStaleReports(parent);
        }
        try {
            if (reportFile.exists()) {
                reportFile.delete();
            }

            ProcessResult pr = execute();
            if (pr.timedOut) {
                // Returned as an error outcome so the step records an error report before failing.
                return CodeScanOutcome.error(
                        pr.exitCode, timeoutMessage(timeoutSeconds == null ? 0 : timeoutSeconds), pr.stdout);
            }
            if (CliNotices.isScaSkippedForNode(pr.stdout)) {
                log(CliNotices.SCA_SKIPPED_WARNING);
            }

            String scanDirName = CodeScanOutputParser.baseName(scanDir.getRemote());
            // Parse on the agent: only the compact model crosses the channel. The
            // agent is not trusted to bound it, so the limits are applied again here.
            ReportData report =
                    reportFile.act(new ParseReportCallable(scanDirName)).limited();
            if (keepCopy != null && reportFile.exists()) {
                reportFile.copyTo(keepCopy);
                log("Report kept at " + keepCopy.getRemote());
            }
            CodeScanOutcome outcome = CodeScanOutcome.evaluate(pr.exitCode, pr.stdout, pr.stderr, report, threshold);
            log("Cortex CLI exited with code " + pr.exitCode + (outcome.isError() ? " (ERROR)" : " (completed)"));
            return outcome;
        } finally {
            String warning = "WARNING: could not delete the temporary report " + reportFile.getRemote();
            runClearingInterrupt(
                    () -> {
                        if (reportFile.exists()) {
                            reportFile.delete();
                        }
                    },
                    () -> log(warning));
        }
    }

    /** An I/O action that may be interrupted. */
    @FunctionalInterface
    interface InterruptibleAction {
        void run() throws IOException, InterruptedException;
    }

    /**
     * Runs a cleanup action, also on an aborted build. The interrupt flag is
     * cleared so the action can run, and set again afterwards if it was set
     * before or if the action itself was interrupted, so it is never lost.
     *
     * @param onFailure called when the action throws
     */
    static void runClearingInterrupt(InterruptibleAction action, Runnable onFailure) {
        boolean interrupted = Thread.interrupted();
        try {
            action.run();
        } catch (InterruptedException e) {
            interrupted = true;
            onFailure.run();
        } catch (IOException e) {
            onFailure.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Prefix of temporary report files; also used to find stale ones. */
    static final String REPORT_PREFIX = "code-scan-";

    /** Temporary reports older than this are left over from killed builds and are deleted. */
    static final long STALE_REPORT_MILLIS = 60L * 60 * 1000;

    /** Best effort: deletes {@code code-scan-*.json} files older than one hour in {@code dir}. */
    private void deleteStaleReports(FilePath dir) throws InterruptedException {
        try {
            int n = dir.act(new DeleteStaleReports(STALE_REPORT_MILLIS));
            if (n > 0 && config.isDebug()) {
                log("Deleted " + n + " stale temporary report(s) in " + dir.getRemote());
            }
        } catch (IOException e) {
            // ignore: cleanup is best effort
        }
    }

    /** Runs on the agent: deletes stale temporary reports in the directory, returns how many. */
    static final class DeleteStaleReports extends MasterToSlaveFileCallable<Integer> {
        private static final long serialVersionUID = 1L;
        private final long maxAgeMillis;

        DeleteStaleReports(long maxAgeMillis) {
            this.maxAgeMillis = maxAgeMillis;
        }

        @Override
        public Integer invoke(File dir, VirtualChannel channel) {
            File[] files = dir.listFiles((d, name) -> name.startsWith(REPORT_PREFIX) && name.endsWith(".json"));
            if (files == null) {
                return 0;
            }
            long cutoff = System.currentTimeMillis() - maxAgeMillis;
            int n = 0;
            for (File f : files) {
                Path p = f.toPath();
                try {
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS)
                                            .toMillis()
                                    < cutoff
                            && Files.deleteIfExists(p)) {
                        n++;
                    }
                } catch (IOException | SecurityException e) {
                    // best effort
                }
            }
            return n;
        }
    }

    /**
     * Reads and parses the report file on the node that holds it. Read and parse
     * failures become {@link ReportData#invalid(String)}, so the normal gating runs.
     */
    static final class ParseReportCallable extends MasterToSlaveFileCallable<ReportData> {
        private static final long serialVersionUID = 1L;
        private final String scanDirName;

        ParseReportCallable(String scanDirName) {
            this.scanDirName = scanDirName;
        }

        @Override
        public ReportData invoke(File f, VirtualChannel channel) {
            if (!f.isFile()) {
                return ReportData.missing();
            }
            String json;
            try {
                // Decoding with replacement: invalid UTF-8 cannot throw.
                json = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return ReportData.invalid("could not read the report: " + CortexErrors.describe(e));
            }
            return ReportData.fromJson(json, scanDirName);
        }
    }

    @Override
    protected List<String> buildCommand(String cliPath) {
        return new CodeScanCommandBuilder(cliPath)
                .directory(scanDir.getRemote())
                .repoId(repoId)
                .repoUrl(repoUrl)
                .branch(branch)
                .source(CortexConstants.SOURCE_JENKINS)
                .outputFilePath(reportFile.getRemote())
                .uploadMode(uploadMode)
                .frameworks(frameworks)
                .skipFrameworks(skipFrameworks)
                .skipPath(skipPath)
                .timeoutSeconds(timeoutSeconds)
                .build();
    }

    @Override
    protected String describeTarget() {
        return "code in " + scanDir.getRemote() + " (repo " + repoId + (branch == null ? "" : ", branch " + branch)
                + ", upload mode " + uploadMode + ")";
    }

    /**
     * Drops variables the CLI reads as scan settings ({@code CORTEX_CODE_*},
     * {@code CAS_*}, other {@code CORTEX_*}), so a withEnv block or the agent
     * cannot change what the step configured. Proxy and CA settings
     * ({@code HTTP_PROXY}, {@code HTTPS_PROXY}, {@code ALL_PROXY}, {@code NO_PROXY},
     * {@code SSL_CERT_FILE}, {@code SSL_CERT_DIR}) pass through. The plugin's own
     * API variables are set afterwards.
     */
    @Override
    protected void filterEnvironment(EnvVars env) {
        List<String> removed = removeScanOverrides(env);
        if (!removed.isEmpty()) {
            log("Ignoring CORTEX_* and CAS_* environment variables so they cannot change the scan: "
                    + String.join(", ", removed));
        }
    }

    /**
     * Blanks the variables described in {@link #filterEnvironment} and returns their
     * names. An empty value makes the launcher remove the variable from the
     * environment it inherits from the agent process too ({@link EnvVars#override}).
     */
    static List<String> removeScanOverrides(EnvVars env) {
        List<String> removed = new ArrayList<>();
        for (String name : env.keySet()) {
            if (isScanOverride(name)) {
                removed.add(name);
            }
        }
        for (String name : removed) {
            env.put(name, "");
        }
        return removed;
    }

    static boolean isScanOverride(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (n.equals(CortexConstants.ENV_API_BASE_URL)
                || n.equals(CortexConstants.ENV_API_KEY)
                || n.equals(CortexConstants.ENV_API_KEY_ID)) {
            return false;
        }
        return n.startsWith("CORTEX_") || n.startsWith("CAS_");
    }

    /** Lets the CLI hit its own --timeout first so it can report a proper error. */
    @Override
    protected Integer getTimeoutSeconds() {
        if (timeoutSeconds == null || timeoutSeconds <= 0) {
            return null;
        }
        return timeoutSeconds
                + SystemProperties.getInteger(
                        CodeScanner.class.getName() + ".processTimeoutGraceSeconds", PROCESS_TIMEOUT_GRACE_SECONDS);
    }

    /** The report goes to a file, so stdout only holds log lines; the errors are at the end. */
    @Override
    protected int maxStdoutBytes() {
        return MAX_CAPTURE_BYTES;
    }

    /** Exit 1 means "findings" for code scan, not a failure, so stdout is only always printed on errors. */
    @Override
    protected boolean isFailureExit(int exitCode) {
        return exitCode != CortexConstants.EXIT_PASS && exitCode != CortexConstants.EXIT_FAIL;
    }

    /** CLI notices (skipped scanners, missing tools) are shown even when full output is hidden. */
    @Override
    protected void emitQuietOutput(String stdout) {
        for (String line : CliNotices.noticeLines(stdout)) {
            log("CLI: " + line);
        }
    }

    /** Message used when the plugin-side process timeout fires (rounded CLI --timeout in minutes). */
    static String timeoutMessage(int cliTimeoutSeconds) {
        long minutes = Math.max(1, Math.round(cliTimeoutSeconds / 60.0));
        return "Cortex CLI timed out after " + minutes + " minute" + (minutes == 1 ? "" : "s");
    }
}
