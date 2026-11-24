package org.jenkinsci.plugins.cortexcloud.publisher;

import hudson.model.Run;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import jenkins.model.RunAction2;
import org.jenkinsci.plugins.cortexcloud.shared.CortexScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Vulnerability;

/**
 * Per-build action that surfaces Cortex Cloud scan results.
 *
 * One action per build aggregates every Cortex scan step that ran in it: image
 * scans ({@link ImageScanReport}) and code scans ({@link CodeScanReport}). Steps
 * call {@link #forRun(Run)} to get (or attach) the action, then add their report.
 * The action contributes a left-nav link and a build-summary box (rendered by
 * summary.jelly / index.jelly).
 *
 * Gating already happened during the build step; this action is purely for
 * reporting.
 *
 * Backward compatibility: builds recorded by earlier releases hold one action
 * per image scan, serialized with the fields scanTarget / exitCode / passed /
 * result / rawOutput. Those field names are kept so XStream can still read old
 * build.xml files, and {@link #readResolve()} moves them into {@link #images}.
 * scanTarget / exitCode / passed are also written for new builds (from the first
 * image scan, else the first code scan) so a rollback to an earlier release still
 * shows a status. {@code result} and {@code rawOutput} are never written again.
 */
public class ScanResultAction implements RunAction2, Serializable {

    private static final long serialVersionUID = 1L;

    private static final String DISPLAY_NAME = "Cortex Cloud Scan";

    private transient Run<?, ?> run;

    // ---- Legacy (single image scan) fields: read from old builds; the first three are
    // also written for new builds so earlier releases can still show a status. ----
    private String scanTarget;
    private Integer exitCode;
    private Boolean passed;
    private CortexScanResult result;
    private String rawOutput;

    // ---- Current fields. ----
    // Copy-on-write so parallel Pipeline branches can add while the build is saved
    // and views read without locking. Writers synchronize on this action.
    private List<ImageScanReport> images = new CopyOnWriteArrayList<>();
    private List<CodeScanReport> codeScans = new CopyOnWriteArrayList<>();

    /** Reserved code scan index (report file names, HTML ids); not persisted. */
    private transient int reservedCodeIndex;

    public ScanResultAction() {
        // empty aggregate
    }

    /**
     * Creates an action holding a single image scan.
     *
     * Kept for source compatibility. Build steps use {@link #forRun(Run)} and
     * {@link #addImageReport(ImageScanReport)} so a build has one action.
     */
    public ScanResultAction(
            String scanTarget, int exitCode, boolean passed, CortexScanResult result, String rawOutput) {
        addImageReport(new ImageScanReport(scanTarget, exitCode, passed, result));
    }

    /**
     * Returns the build's action, attaching a new one if none exists. Safe to call
     * from parallel Pipeline branches: the lookup and attach hold the build's lock.
     */
    public static ScanResultAction forRun(Run<?, ?> run) {
        synchronized (run) {
            ScanResultAction a = run.getAction(ScanResultAction.class);
            if (a == null) {
                a = new ScanResultAction();
                run.addAction(a);
            }
            return a;
        }
    }

    /** Migrates data written by earlier releases and fills fields missing from old builds. */
    protected Object readResolve() {
        // Builds written without these fields deserialize them as null; older
        // aggregates may carry a plain ArrayList.
        images = images == null ? new CopyOnWriteArrayList<>() : new CopyOnWriteArrayList<>(images);
        codeScans = codeScans == null ? new CopyOnWriteArrayList<>() : new CopyOnWriteArrayList<>(codeScans);
        // New builds also carry the legacy fields (for rollback); only a build with no
        // reports is an old single-scan action, so it is migrated once and never duplicated.
        boolean legacy = scanTarget != null || result != null || exitCode != null;
        if (legacy && images.isEmpty() && codeScans.isEmpty()) {
            images.add(new ImageScanReport(
                    scanTarget, exitCode == null ? 0 : exitCode, Boolean.TRUE.equals(passed), result));
        }
        result = null;
        rawOutput = null;
        updateLegacyFields();
        return this;
    }

    public synchronized void addImageReport(ImageScanReport report) {
        images.add(report);
        updateLegacyFields();
    }

    public synchronized void addCodeReport(CodeScanReport report) {
        codeScans.add(report);
        updateLegacyFields();
    }

    /** Sets scanTarget / exitCode / passed from the first image scan, else the first code scan. */
    private void updateLegacyFields() {
        if (!images.isEmpty()) {
            ImageScanReport i = images.get(0);
            scanTarget = i.getScanTarget();
            exitCode = i.getExitCode();
            passed = i.isPassed();
        } else if (!codeScans.isEmpty()) {
            CodeScanReport c = codeScans.get(0);
            scanTarget = c.getRepoId().isEmpty() ? c.getDirectory() : c.getRepoId();
            exitCode = c.getExitCode();
            passed = c.isPassed();
        }
    }

    /**
     * Reserves the 1-based index for a code scan that is about to start. Used for
     * the report file name and unique HTML ids; safe across parallel branches.
     */
    public synchronized int reserveCodeIndex() {
        reservedCodeIndex = Math.max(reservedCodeIndex, codeScans.size()) + 1;
        return reservedCodeIndex;
    }

    // ---- RunAction2 contract ----

    @Override
    public void onAttached(Run<?, ?> r) {
        this.run = r;
    }

    @Override
    public void onLoad(Run<?, ?> r) {
        this.run = r;
    }

    /** @return the build this action belongs to (used by the result view). */
    public Run<?, ?> getRun() {
        return run;
    }

    // ---- Action contract ----

    @Override
    public String getIconFileName() {
        // Core-provided icon path (served by Jenkins on all baselines); avoids a
        // hard dependency on the ionicons-api plugin or a custom icon asset.
        return "document.png";
    }

    @Override
    public String getDisplayName() {
        return DISPLAY_NAME;
    }

    @Override
    public String getUrlName() {
        return "cortexCloudScan";
    }

    // ---- Aggregate view accessors ----

    public List<ImageScanReport> getImages() {
        return images == null ? Collections.emptyList() : new ArrayList<>(images);
    }

    public List<CodeScanReport> getCodeScans() {
        return codeScans == null ? Collections.emptyList() : new ArrayList<>(codeScans);
    }

    public boolean hasImages() {
        return !getImages().isEmpty();
    }

    public boolean hasCodeScans() {
        return !getCodeScans().isEmpty();
    }

    /** @return true when every recorded scan passed. */
    public boolean isPassed() {
        for (ImageScanReport i : getImages()) {
            if (!i.isPassed()) {
                return false;
            }
        }
        for (CodeScanReport c : getCodeScans()) {
            if (!c.isPassed()) {
                return false;
            }
        }
        return true;
    }

    /** Path of the stylesheet served from src/main/webapp (plugin short name cortex-cloud). */
    public String getCssPath() {
        return "/plugin/cortex-cloud/css/cortex-scan.css";
    }

    // ---- Single image scan accessors (first image scan in the build) ----
    // Kept so callers and views written against earlier releases keep working.

    private ImageScanReport firstImage() {
        List<ImageScanReport> all = getImages();
        return all.isEmpty() ? null : all.get(0);
    }

    public String getScanTarget() {
        ImageScanReport i = firstImage();
        return i == null ? "" : i.getScanTarget();
    }

    public int getExitCode() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getExitCode();
    }

    public String getStatusLabel() {
        ImageScanReport i = firstImage();
        return i == null ? (isPassed() ? "PASSED" : "FAILED") : i.getStatusLabel();
    }

    public boolean hasResult() {
        ImageScanReport i = firstImage();
        return i != null && i.hasResult();
    }

    /** @return the first image scan's console link when it is http(s), else "". */
    public String getConsoleUrl() {
        ImageScanReport i = firstImage();
        return i == null ? "" : i.getConsoleUrl();
    }

    public List<Vulnerability> getVulnerabilities() {
        ImageScanReport i = firstImage();
        return i == null ? new ArrayList<>() : i.getVulnerabilities();
    }

    public List<Vulnerability> getComplianceIssues() {
        ImageScanReport i = firstImage();
        return i == null ? new ArrayList<>() : i.getComplianceIssues();
    }

    public int getVulnerabilityCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getVulnerabilityCount();
    }

    public int getComplianceIssueCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getComplianceIssueCount();
    }

    public int getCriticalCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getCriticalCount();
    }

    public int getHighCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getHighCount();
    }

    public int getMediumCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getMediumCount();
    }

    public int getLowCount() {
        ImageScanReport i = firstImage();
        return i == null ? 0 : i.getLowCount();
    }

    /**
     * Raw CLI output is no longer stored with the build, so this always returns
     * {@code ""}. Kept for source compatibility with callers of earlier releases.
     *
     * @return {@code ""}
     * @deprecated raw CLI output is no longer stored; use the parsed results instead.
     */
    @Deprecated
    public String getRawOutput() {
        return "";
    }
}
