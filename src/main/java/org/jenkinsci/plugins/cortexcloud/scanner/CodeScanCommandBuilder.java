package org.jenkinsci.plugins.cortexcloud.scanner;

import hudson.Util;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;

/**
 * Builds the "cortexcli code scan ..." argument list. Like
 * {@link CortexCommandBuilder}, it needs no Jenkins runtime, so the exact command
 * line can be unit-tested in isolation (verified live on CLI v0.101.0 and v0.111.0):
 *
 * <pre>{@code
 *     cortexcli --log-level error code scan --directory <dir> --repo-id <owner/repo> \
 *         [--repo-url <u>] [--branch <b>] --source JENKINS --output json \
 *         --output-file-path <file> --upload-mode upload|no-upload|no-code \
 *         [--framework A,B] [--skip-framework A,B] [--skip-path p] [--timeout <s>]
 * }</pre>
 *
 * --source defaults to JENKINS and --upload-mode to upload when they are not set.
 *
 * Unlike "image scan", "code scan" defines its own --upload-mode ($CORTEX_CODE_UPLOAD_MODE)
 * and --source ($CAS_SOURCE), so both go after the subcommand. Only --log-level is global here.
 */
public class CodeScanCommandBuilder {

    private final String cliPath;
    private String directory;
    private String repoId;
    private String repoUrl;
    private String branch;
    private String source;
    private String outputFilePath;
    private String uploadMode;
    private String frameworks;
    private String skipFrameworks;
    private String skipPath;
    private Integer timeoutSeconds;

    public CodeScanCommandBuilder(String cliPath) {
        this.cliPath = cliPath;
    }

    public CodeScanCommandBuilder directory(String directory) {
        this.directory = directory;
        return this;
    }

    public CodeScanCommandBuilder repoId(String repoId) {
        this.repoId = repoId;
        return this;
    }

    public CodeScanCommandBuilder repoUrl(String repoUrl) {
        this.repoUrl = repoUrl;
        return this;
    }

    public CodeScanCommandBuilder branch(String branch) {
        this.branch = branch;
        return this;
    }

    public CodeScanCommandBuilder source(String source) {
        this.source = source;
        return this;
    }

    public CodeScanCommandBuilder outputFilePath(String outputFilePath) {
        this.outputFilePath = outputFilePath;
        return this;
    }

    public CodeScanCommandBuilder uploadMode(String uploadMode) {
        this.uploadMode = uploadMode;
        return this;
    }

    public CodeScanCommandBuilder frameworks(String frameworks) {
        this.frameworks = frameworks;
        return this;
    }

    public CodeScanCommandBuilder skipFrameworks(String skipFrameworks) {
        this.skipFrameworks = skipFrameworks;
        return this;
    }

    public CodeScanCommandBuilder skipPath(String skipPath) {
        this.skipPath = skipPath;
        return this;
    }

    public CodeScanCommandBuilder timeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
        return this;
    }

    /**
     * @return the full argument list, beginning with the CLI executable path.
     * @throws IllegalStateException if the directory, repo id or output file path is missing.
     */
    public List<String> build() {
        if (Util.fixEmptyAndTrim(directory) == null) {
            throw new IllegalStateException("code scan directory is required");
        }
        if (Util.fixEmptyAndTrim(repoId) == null) {
            throw new IllegalStateException("code scan repo id is required");
        }
        if (Util.fixEmptyAndTrim(outputFilePath) == null) {
            throw new IllegalStateException("code scan output file path is required");
        }

        LinkedList<String> cmd = new LinkedList<>();
        cmd.add(cliPath);
        // Global flag: surfaces the CLI's error reason on stdout (see FLAG_LOG_LEVEL).
        addFlag(cmd, CortexConstants.FLAG_LOG_LEVEL, CortexConstants.LOG_LEVEL_ERROR);
        cmd.add(CortexConstants.CMD_CODE);
        cmd.add(CortexConstants.CMD_SCAN);
        addFlag(cmd, CortexConstants.FLAG_DIRECTORY, directory);
        addFlag(cmd, CortexConstants.FLAG_REPO_ID, repoId);
        addFlag(cmd, CortexConstants.FLAG_REPO_URL, repoUrl);
        addFlag(cmd, CortexConstants.FLAG_BRANCH, branch);
        addFlag(
                cmd,
                CortexConstants.FLAG_SOURCE,
                Util.fixEmptyAndTrim(source) == null ? CortexConstants.SOURCE_JENKINS : source);
        // Only one output format per run: "cli,json" writes no file.
        addFlag(cmd, CortexConstants.FLAG_OUTPUT, CortexConstants.OUTPUT_FORMAT_JSON);
        addFlag(cmd, CortexConstants.FLAG_OUTPUT_FILE_PATH, outputFilePath);
        addFlag(
                cmd,
                CortexConstants.FLAG_UPLOAD_MODE,
                Util.fixEmptyAndTrim(uploadMode) == null ? CortexConstants.UPLOAD_MODE_UPLOAD : uploadMode);
        addFlag(cmd, CortexConstants.FLAG_FRAMEWORK, normalizeList(frameworks));
        addFlag(cmd, CortexConstants.FLAG_SKIP_FRAMEWORK, normalizeList(skipFrameworks));
        addFlag(cmd, CortexConstants.FLAG_SKIP_PATH, skipPath);
        if (timeoutSeconds != null && timeoutSeconds > 0) {
            addFlag(cmd, CortexConstants.FLAG_TIMEOUT, String.valueOf(timeoutSeconds));
        }
        return cmd;
    }

    private static void addFlag(List<String> cmd, String flag, String value) {
        String v = Util.fixEmptyAndTrim(value);
        if (v != null) {
            cmd.add(flag);
            cmd.add(v);
        }
    }

    /** "a, B ,c" to "A,B,C" (uppercase); blank to null. */
    static String normalizeList(String value) {
        if (Util.fixEmptyAndTrim(value) == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String part : value.split("[,\\s]+")) {
            if (!part.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(part.toUpperCase(Locale.ROOT));
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
