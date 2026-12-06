package org.jenkinsci.plugins.cortexcloud.scanner;

import hudson.AbortException;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cortexcloud.api.CortexCliApi;
import org.jenkinsci.plugins.cortexcloud.global.Config;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;

/**
 * Abstract base for Cortex CLI scanners.
 *
 * This is the integration-layer analogue of the legacy plugin's Scanner: it
 * provisions the CLI, assembles the command, launches it on the build node via
 * the Jenkins Launcher, and turns the result into a ScanOutcome. The key
 * differences from the legacy implementation reflect the Cortex CLI contract:
 *
 * - Authentication is injected as environment variables (CORTEX_API_BASE_URL,
 *   CORTEX_API_KEY, CORTEX_API_KEY_ID) rather than a Base64 basic-auth blob.
 * - Gating is driven by the process exit code, not by re-deriving pass/fail from
 *   the JSON, so it works even on CLI versions that don't emit JSON.
 *
 * Subclasses build the concrete argument list (e.g. image scan) via buildCommand.
 */
public abstract class Scanner {

    protected final Run<?, ?> run;
    protected final FilePath workspace;
    protected final Launcher launcher;
    protected final TaskListener listener;
    protected final Config config;

    /** Step environment (withEnv, tool and nodejs wrappers); null when the step does not set one. */
    private EnvVars stepEnv;

    protected Scanner(Run<?, ?> run, FilePath workspace, Launcher launcher, TaskListener listener, Config config) {
        this.run = run;
        this.workspace = workspace;
        this.launcher = launcher;
        this.listener = listener;
        this.config = config;
    }

    /**
     * Sets the environment Jenkins passed to the step ({@code perform(..., env, ...)}).
     * It is overlaid on the run environment, so withEnv, tool and nodejs(...)
     * wrappers reach the CLI (for example the Node.js on PATH that SCA needs).
     */
    public Scanner withStepEnv(EnvVars env) {
        this.stepEnv = env;
        return this;
    }

    /**
     * Run environment overlaid with the step environment ({@link EnvVars#overrideAll},
     * which also applies {@code PATH+XYZ} entries). The step environment Pipeline
     * passes is already expanded, so no further expansion is done. Used both for
     * the CLI process environment and by the code scan step to resolve its
     * parameters, so the two always agree.
     */
    public static EnvVars mergeEnv(EnvVars runEnv, EnvVars stepEnv) {
        EnvVars merged = new EnvVars(runEnv == null ? new EnvVars() : runEnv);
        if (stepEnv != null) {
            merged.overrideAll(stepEnv);
        }
        return merged;
    }

    /**
     * Builds the concrete CLI argument list given the resolved CLI path.
     * The first element must be the CLI executable path.
     */
    protected abstract List<String> buildCommand(String cliPath) throws IOException, InterruptedException;

    /** Human-readable description of what is being scanned (for logs). */
    protected abstract String describeTarget();

    /** Timeout in seconds for the scan process, or null/non-positive for none. */
    protected abstract Integer getTimeoutSeconds();

    /**
     * Provisions the CLI, runs the scan, and returns its outcome.
     *
     * @throws IOException          on I/O failure
     * @throws InterruptedException if the build is aborted
     */
    public ScanOutcome run() throws IOException, InterruptedException {
        ProcessResult pr = execute();
        int exitCode = pr.exitCode;

        CortexScanResult parsed = ScanOutputParser.parse(pr.rawStdout);
        if (parsed == null && exitCode != CortexConstants.EXIT_ERROR) {
            log("No JSON results parsed from CLI output; gating will rely on the exit code");
        }

        log("Cortex CLI exited with code " + exitCode + " (" + verdictLabel(exitCode) + ")");

        // Store the masked output so the secret cannot leak via the build UI's
        // raw-output view either.
        return new ScanOutcome(exitCode, parsed, pr.stdout);
    }

    /** Result of one CLI process run. */
    protected static final class ProcessResult {
        final int exitCode;
        /** Secret-masked stdout. */
        final String stdout;
        /** Secret-masked stderr. */
        final String stderr;
        /** Unmasked stdout, only parsed (image scan JSON), never logged or stored. */
        final String rawStdout;
        /** True when the process was still running at the plugin-side timeout and was killed. */
        final boolean timedOut;

        ProcessResult(int exitCode, String rawStdout, String rawStderr, SecretMasker masker, boolean timedOut) {
            this.exitCode = exitCode;
            this.rawStdout = Util.fixNull(rawStdout);
            this.stdout = masker.mask(this.rawStdout);
            this.stderr = masker.mask(Util.fixNull(rawStderr));
            this.timedOut = timedOut;
        }
    }

    /**
     * Provisions the CLI, builds the command, injects the credentials as
     * environment variables, launches the CLI on the build node and captures its
     * output. Shared by all scan types; subclasses interpret the result.
     */
    protected ProcessResult execute() throws IOException, InterruptedException {
        requireConfig();

        String cliPath = provisionCli();
        List<String> cmd = buildCommand(cliPath);
        EnvVars env = buildScanEnvironment();

        log("Scanning " + describeTarget());
        if (config.isDebug()) {
            // Secrets are passed via environment variables, never as command
            // arguments; the masker is applied as defense-in-depth.
            log("Command: "
                    + SecretMasker.forSecrets(config.getApiKeyPlainText())
                            .mask(String.join(" ", cmd))); // Check if this log shows the key
        }

        // Bounded so a CLI that prints without limit cannot exhaust controller memory.
        // The tail is kept: the error reason is printed last.
        BoundedOutputStream out = BoundedOutputStream.tail(maxStdoutBytes());
        BoundedOutputStream err = BoundedOutputStream.tail(MAX_CAPTURE_BYTES);
        long started = System.nanoTime();
        int exitCode = launch(cmd, env, out, err);
        Integer timeout = getTimeoutSeconds();
        boolean timedOut =
                timeout != null && timeout > 0 && System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(timeout);

        String stdout = out.toUtf8();
        String stderr = err.toUtf8();
        if (out.isTruncated()) {
            log("WARNING: CLI output was longer than " + maxStdoutBytes() / (1024 * 1024)
                    + " MB; only the last part was kept");
        }

        // Defensively redact the API key from anything echoed to the build log,
        // in case a CLI version or error path prints it back.
        SecretMasker masker = SecretMasker.forSecrets(config.getApiKeyPlainText());
        emitCliOutput(masker, stdout, stderr, exitCode);

        return new ProcessResult(exitCode, stdout, stderr, masker, timedOut);
    }

    /** Max bytes of stderr kept (and of stdout for code scans), about 1 MB. */
    protected static final int MAX_CAPTURE_BYTES = 1024 * 1024;

    /**
     * Max bytes of stdout kept (the last part). Image scans print the JSON report
     * on stdout, so they keep up to 64 MB; output beyond that cannot be parsed.
     */
    protected int maxStdoutBytes() {
        return 64 * 1024 * 1024;
    }

    /**
     * Whether to always print the CLI's stdout for this exit code. Image scan:
     * any non-zero code (policy fail or error).
     */
    protected boolean isFailureExit(int exitCode) {
        return exitCode != CortexConstants.EXIT_PASS;
    }

    /**
     * Called with the (masked) stdout when it is not printed in full (success
     * path without debug). Default: nothing. Code scan prints the CLI's notices.
     */
    protected void emitQuietOutput(String stdout) {
        // nothing by default
    }

    /**
     * Adjusts the merged environment before the credentials are added. Default:
     * nothing (image scan). Code scan removes variables that would change the scan.
     */
    protected void filterEnvironment(EnvVars env) {
        // nothing by default
    }

    /** Provisions (downloads or reuses) the cortexcli binary and returns its path on the agent. */
    private String provisionCli() throws IOException, InterruptedException {
        CortexCliApi api = new CortexCliApi(config.getApiBaseUrl(), config.getApiKeyPlainText(), config.getApiKeyId());
        CliProvisioner provisioner = new CliProvisioner(api, listener, config.isDebug());
        FilePath nodeRoot = nodeRootFor(workspace);
        return provisioner.resolve(nodeRoot, workspace, config.getCliPath());
    }

    /**
     * Builds the process environment, injecting the Cortex credentials as
     * environment variables (the CLI's authentication contract) on top of the
     * build's own environment.
     */
    private EnvVars buildScanEnvironment() throws IOException, InterruptedException {
        EnvVars env = mergeEnv(run.getEnvironment(listener), stepEnv);
        filterEnvironment(env);
        env.put(CortexConstants.ENV_API_BASE_URL, Util.fixNull(config.getApiBaseUrl()));
        env.put(CortexConstants.ENV_API_KEY, Util.fixNull(config.getApiKeyPlainText()));
        env.put(CortexConstants.ENV_API_KEY_ID, Util.fixNull(config.getApiKeyId()));
        return env;
    }

    /**
     * Launches the CLI on the build node, capturing stdout/stderr, and honouring
     * the optional scan timeout. Returns the process exit code.
     */
    private int launch(List<String> cmd, EnvVars env, OutputStream out, OutputStream err)
            throws IOException, InterruptedException {
        Launcher.ProcStarter starter =
                launcher.launch().cmds(cmd).envs(env).pwd(workspace).stdout(out).stderr(err);

        Integer timeout = getTimeoutSeconds();
        if (timeout != null && timeout > 0) {
            return starter.start().joinWithTimeout(timeout, TimeUnit.SECONDS, listener);
        }
        return starter.join();
    }

    /**
     * Writes the (secret-masked) CLI output to the build log.
     *
     * Output handling mirrors the legacy Prisma Cloud Compute plugin:
     * - on the success path, verbose stdout is gated behind debug mode;
     * - on a failure exit (see isFailureExit), the CLI's own output is
     *   ALWAYS surfaced so the user can see why the scan failed without having to
     *   re-run with debug enabled.
     */
    private void emitCliOutput(SecretMasker masker, String stdout, String stderr, int exitCode) {
        boolean failed = isFailureExit(exitCode);
        if ((config.isDebug() || failed) && !stdout.isEmpty()) {
            listener.getLogger().println(masker.mask(stdout));
        } else {
            emitQuietOutput(masker.mask(stdout));
        }
        if (!stderr.isEmpty()) {
            listener.getLogger().println(masker.mask(stderr));
        }
    }

    /** @return a human-readable label for a CLI exit code (PASS / POLICY FAIL / ERROR). */
    private static String verdictLabel(int exitCode) {
        if (exitCode == CortexConstants.EXIT_PASS) {
            return "PASS";
        }
        if (exitCode == CortexConstants.EXIT_FAIL) {
            return "POLICY FAIL";
        }
        return "ERROR";
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private void requireConfig() throws AbortException {
        if (config == null
                || Util.fixEmptyAndTrim(config.getApiBaseUrl()) == null
                || Util.fixEmptyAndTrim(config.getApiKeyPlainText()) == null
                || Util.fixEmptyAndTrim(config.getApiKeyId()) == null) {
            throw new AbortException("Cortex Cloud global configuration is incomplete. "
                    + "Set the API base URL, API key, and API key ID under Manage Jenkins -> System.");
        }
    }

    /** Best-effort node root for the agent owning workspace (for the CLI cache). */
    private static FilePath nodeRootFor(FilePath workspace) {
        try {
            hudson.model.Computer computer = workspace.toComputer();
            if (computer != null) {
                Node node = computer.getNode();
                if (node != null && node.getRootPath() != null) {
                    return node.getRootPath();
                }
            }
            Jenkins j = Jenkins.getInstanceOrNull();
            if (j != null && j.getRootPath() != null) {
                return j.getRootPath();
            }
        } catch (Exception ignored) {
            // fall back to workspace-based cache
        }
        return null;
    }

    protected void log(String msg) {
        listener.getLogger().println("[Cortex] " + msg);
    }
}
