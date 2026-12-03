package org.jenkinsci.plugins.cortexcloud.builder;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.AbstractProject;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.Builder;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.cortexcloud.global.Config;
import org.jenkinsci.plugins.cortexcloud.publisher.ImageScanReport;
import org.jenkinsci.plugins.cortexcloud.publisher.ScanResultAction;
import org.jenkinsci.plugins.cortexcloud.scanner.ImageScanner;
import org.jenkinsci.plugins.cortexcloud.scanner.ScanOutcome;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;
import org.jenkinsci.plugins.cortexcloud.shared.CortexErrors;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Build step that scans a container image with the Cortex CLI.
 *
 * This is the Cortex replacement for the legacy prismaCloudScanImage step. It
 * works identically in freestyle jobs (added as a Build Step) and in Pipeline
 * via its @Symbol:
 *
 *     cortexScanImage image: 'myrepo/app:1.2.3'
 *
 * Pass/fail gating is driven by the CLI exit code (0 = pass, 1 = policy fail,
 * other = error); when isFailBuildOnPolicyViolation() is enabled (the default) a
 * policy fail or error aborts the build. Either way a ScanResultAction is
 * attached so the findings are visible on the build page.
 */
public class ImageBuildScanner extends AbstractBuildScanner {

    /** Image reference to scan, e.g. myrepo/app:1.2.3. Supports env-var expansion. */
    private final String image;

    /** Optional Docker daemon socket (maps to --docker-host). */
    private String dockerHost;

    /** Optional friendly name for the scan (maps to --name); defaults to the image ref. */
    private String scanName;

    /**
     * No longer used. --source is an AppSec (code scan) flag and "cortexcli image scan" rejects it
     * (exit 2), so the image step never passes it. Kept so saved jobs and Pipeline scripts that set
     * it still load; the step logs that it is ignored.
     */
    @Deprecated
    private String source;

    /**
     * Optional upload mode (maps to --upload-mode). Controls how much scan data is
     * uploaded to and retained by the tenant. Unset by default, deferring to the
     * CLI default. Free text so it tracks whatever values the current CLI accepts.
     */
    private String uploadMode;

    /**
     * Plugin-side severity threshold for gating (NONE, LOW, MEDIUM, HIGH, CRITICAL).
     * When set above NONE, the build fails if any parsed vulnerability is at or
     * above this severity - independent of the CLI exit code. Defaults to NONE
     * (exit-code-only gating, matching the legacy plugin).
     */
    private Severity severityThreshold = Severity.NONE;

    /**
     * When true (default), a tenant policy violation (CLI exit 1) fails the build.
     * Only the CLI exit-code gate: a severity-threshold breach always fails.
     */
    private boolean failBuildOnPolicyViolation = true;

    // Fields in config.jelly must match the parameter names in this constructor.
    @DataBoundConstructor
    public ImageBuildScanner(String image) {
        super();
        this.image = image;
    }

    public String getImage() {
        return image;
    }

    public String getDockerHost() {
        return dockerHost;
    }

    /** Upload modes cortexcli accepts for image scans (verified with cortexcli 0.111.0). */
    static final List<String> UPLOAD_MODES = List.of(
            CortexConstants.UPLOAD_MODE_UPLOAD,
            CortexConstants.UPLOAD_MODE_NO_CODE,
            CortexConstants.UPLOAD_MODE_NO_UPLOAD);

    /**
     * @return "" when {@code value} is blank (CLI default, no flag passed), the upload mode in
     *         lowercase when it is allowed, or null when it is not.
     */
    static String normalizeUploadMode(String value) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return "";
        }
        v = v.toLowerCase(Locale.ROOT);
        return UPLOAD_MODES.contains(v) ? v : null;
    }

    public boolean isFailBuildOnPolicyViolation() {
        return failBuildOnPolicyViolation;
    }

    @DataBoundSetter
    public void setFailBuildOnPolicyViolation(boolean failBuildOnPolicyViolation) {
        this.failBuildOnPolicyViolation = failBuildOnPolicyViolation;
    }

    @DataBoundSetter
    public void setDockerHost(String dockerHost) {
        this.dockerHost = dockerHost;
    }

    public String getScanName() {
        return scanName;
    }

    @DataBoundSetter
    public void setScanName(String scanName) {
        this.scanName = scanName;
    }

    /** @deprecated ignored: "cortexcli image scan" does not accept --source. */
    @Deprecated
    public String getSource() {
        return source;
    }

    /** @deprecated ignored: "cortexcli image scan" does not accept --source. */
    @Deprecated
    @DataBoundSetter
    public void setSource(String source) {
        this.source = Util.fixEmptyAndTrim(source);
    }

    public String getUploadMode() {
        return uploadMode;
    }

    @DataBoundSetter
    public void setUploadMode(String uploadMode) {
        this.uploadMode = uploadMode;
    }

    public Severity getSeverityThreshold() {
        return severityThreshold == null ? Severity.NONE : severityThreshold;
    }

    @DataBoundSetter
    public void setSeverityThreshold(Severity severityThreshold) {
        this.severityThreshold = severityThreshold;
    }

    /** @return the configured threshold, defaulting to Severity.NONE. */
    Severity resolveThreshold() {
        return getSeverityThreshold();
    }

    @Override
    public void perform(
            @NonNull Run<?, ?> run,
            @NonNull FilePath workspace,
            @NonNull hudson.EnvVars env,
            @NonNull Launcher launcher,
            @NonNull TaskListener listener)
            throws InterruptedException, IOException {

        if (Util.fixEmptyAndTrim(image) == null) {
            abort("Cortex: image name is required");
        }

        Config config = Config.get();
        if (config == null) {
            abort("Cortex: global configuration is not available");
        }

        String resolvedImage = resolveEnvs(image, run, listener);
        String resolvedDockerHost = resolveEnvs(dockerHost, run, listener);
        String resolvedScanName = resolveEnvs(scanName, run, listener);
        if (source != null) {
            listener.getLogger()
                    .println("[Cortex] Ignoring 'source': cortexcli image scan does not accept --source. "
                            + "Remove it from the step configuration.");
        }
        String rawUploadMode = resolveEnvs(uploadMode, run, listener);
        String resolvedUploadMode = normalizeUploadMode(rawUploadMode);
        if (resolvedUploadMode == null) {
            // Fail before the CLI, which exits 2 on an unknown value.
            abort("Cortex: uploadMode must be blank or one of " + String.join(", ", UPLOAD_MODES) + " (got '"
                    + rawUploadMode + "')");
        }

        // CI correlation metadata from the build environment.
        String pipelineId = env.get("JOB_NAME");
        String buildId = env.get("BUILD_NUMBER");

        ImageScanner scanner = new ImageScanner(
                run,
                workspace,
                launcher,
                listener,
                config,
                resolvedImage,
                resolvedDockerHost,
                resolvedScanName,
                pipelineId,
                buildId,
                timeoutSecondsOrNull(),
                resolvedUploadMode);

        ScanOutcome outcome;
        try {
            outcome = scanner.run();
        } catch (AbortException | InterruptedException e) {
            throw e;
        } catch (IOException e) {
            if (config.isDebug()) {
                e.printStackTrace(listener.getLogger());
            }
            String message = Util.fixEmptyAndTrim(e.getMessage());
            if (message == null || "null".equalsIgnoreCase(message)) {
                message = CortexErrors.describe(e);
            }
            throw new AbortException("Cortex: scan of image " + resolvedImage + " failed: " + message);
        }

        // 1) Tenant/CLI exit-code verdict (legacy behaviour).
        boolean exitPassed = outcome.isPass();

        // 2) Plugin-side severity threshold. The CLI (v0.31.0) returns exit 0 even
        //    for Critical CVEs, so this lets a pipeline block on findings
        //    regardless of tenant policy.
        Severity threshold = resolveThreshold();
        String breachMessage = evaluateThresholdBreach(outcome.getResult(), threshold, resolvedImage, listener);
        boolean thresholdBreached = breachMessage != null;

        boolean passed = exitPassed && !thresholdBreached;

        // One action per build: image and code scans share the results page.
        ImageScanReport report = new ImageScanReport(resolvedImage, outcome.getExitCode(), passed, outcome.getResult());
        report.setSeverityThreshold(threshold.name());
        ScanResultAction.forRun(run).addImageReport(report);

        // A severity-threshold breach reflects an explicit user intent ("fail if
        // findings reach severity X") and must fail the build independently of the
        // failBuildOnPolicyViolation checkbox, which only governs the CLI/tenant
        // exit-code verdict.
        if (thresholdBreached) {
            throw new AbortException(breachMessage);
        }

        if (!passed && isFailBuildOnPolicyViolation()) {
            if (outcome.isPolicyFailure()) {
                throw new AbortException(
                        "Cortex: image " + resolvedImage + " failed the tenant policy (CLI exit code 1)");
            }
            throw new AbortException("Cortex: scan of image " + resolvedImage + " errored (CLI exit code "
                    + outcome.getExitCode() + ")");
        }
    }

    /**
     * Applies the configured severity threshold to the parsed findings.
     *
     * <p>Vulnerability findings and compliance findings are evaluated against the
     * same threshold, using the vulnerability severity the CLI reports
     * ({@code xdm.vulnerability.severity}). The compliance severity is display
     * only and is not gated. When the threshold is set but no
     * machine-readable findings could be parsed, the build fails closed (unless
     * {@link #isFailOnUnparseableResults()} has been disabled), so a critically
     * vulnerable image cannot pass green just because the CLI output could not be
     * understood.
     *
     * <p>Package-private so it can be unit-tested without a Jenkins harness.
     *
     * @return an abort message describing the breach, or null when the threshold
     * is disabled or nothing meets the threshold.
     */
    String evaluateThresholdBreach(CortexScanResult result, Severity threshold, String image, TaskListener listener) {
        if (threshold == null || threshold == Severity.NONE) {
            return null;
        }
        if (result == null) {
            // Fail closed: a threshold was requested but we have no findings to
            // evaluate it against. Treating this as "no breach" would let a
            // critically vulnerable image pass on a green build (see finding 01).
            if (isFailOnUnparseableResults()) {
                return "Cortex: severity threshold '" + threshold + "' is configured, but the CLI produced no "
                        + "machine-readable findings, so the threshold could not be evaluated. Failing closed. "
                        + "(Set failOnUnparseableResults=false to restore exit-code-only gating.)";
            }
            listener.getLogger()
                    .println("[Cortex] Severity threshold '" + threshold
                            + "' set, but no machine-readable findings were parsed and "
                            + "failOnUnparseableResults is disabled; gating falls back to the CLI exit code");
            return null;
        }

        int critical = result.countBySeverity("critical");
        int high = result.countBySeverity("high");
        int medium = result.countBySeverity("medium");
        int low = result.countBySeverity("low");

        listener.getLogger()
                .println("[Cortex] Findings by severity — Critical: " + critical
                        + ", High: " + high + ", Medium: " + medium + ", Low: " + low
                        + " (threshold: " + threshold + ", includes vulnerabilities + compliance)");

        int offending = 0;
        for (org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult.Result r : result.getResults()) {
            if (r.getEntityInfo() == null) {
                continue;
            }
            for (org.jenkinsci.plugins.cortexcloud.shared.Vulnerability v :
                    r.getEntityInfo().getVulnerabilities()) {
                if (Severity.fromString(v.getSeverity()).meetsOrExceeds(threshold)) {
                    offending++;
                }
            }
            // Compliance findings are gated on the same vulnerability severity as CVEs
            // (see finding 02). Their compliance severity is display only.
            for (org.jenkinsci.plugins.cortexcloud.shared.Vulnerability v :
                    r.getEntityInfo().getComplianceIssues()) {
                if (Severity.fromString(v.getSeverity()).meetsOrExceeds(threshold)) {
                    offending++;
                }
            }
        }

        if (offending > 0) {
            return "Cortex: image " + image + " has " + offending + " finding(s) at or above the " + threshold
                    + " severity threshold";
        }
        return null;
    }

    /**
     * Descriptor for ImageBuildScanner. Registers the step for freestyle and
     * Pipeline jobs and provides form validation.
     */
    @Extension
    @Symbol("cortexScanImage")
    public static final class DescriptorImpl extends BuildStepDescriptor<Builder> {

        public DescriptorImpl() {
            load();
        }

        /**
         * Requires the caller to be allowed to configure the job (or, when there
         * is no job in context, to administer Jenkins) before returning any form
         * feedback, so validation endpoints cannot be probed without authority.
         */
        private static void checkConfigurePermission(Item item) {
            if (item == null) {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            } else {
                item.checkPermission(Item.CONFIGURE);
            }
        }

        @POST
        public FormValidation doCheckDockerHost(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.ok();
            }
            String v = value.trim();
            if (!v.startsWith("unix://")
                    && !v.startsWith("tcp://")
                    && !v.startsWith("http://")
                    && !v.startsWith("https://")) {
                return FormValidation.warning(
                        "Expected a socket address, e.g. unix:///var/run/docker.sock or tcp://host:2376");
            }
            return FormValidation.ok();
        }

        /** Static list: no permission is needed without a job; with one, the caller must be able to configure it. */
        @POST
        public ListBoxModel doFillUploadModeItems(@AncestorInPath Item item) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            ListBoxModel items = new ListBoxModel();
            items.add("CLI default", "");
            items.add("Upload results to Cortex Cloud", CortexConstants.UPLOAD_MODE_UPLOAD);
            items.add("Upload results without code blocks", CortexConstants.UPLOAD_MODE_NO_CODE);
            items.add("Do not upload (results in Jenkins only)", CortexConstants.UPLOAD_MODE_NO_UPLOAD);
            return items;
        }

        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        @Override
        @NonNull
        public String getDisplayName() {
            return "Scan container image with Cortex Cloud";
        }
    }
}
