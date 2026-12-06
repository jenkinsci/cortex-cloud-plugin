package org.jenkinsci.plugins.cortexcloud.shared;

import java.util.List;

/**
 * Constants describing the confirmed Cortex CLI contract.
 *
 * All values here were verified empirically against a live tenant. They
 * intentionally supersede earlier documentation-based assumptions.
 */
public final class CortexConstants {

    private CortexConstants() {
        // utility class
    }

    // ---------------------------------------------------------------------
    // Authentication — passed to the CLI via environment variables, NOT flags.
    // ---------------------------------------------------------------------
    /** Base URL of the tenant API, e.g. {@code https://api-<tenant>.xdr.<region>.paloaltonetworks.com}. */
    public static final String ENV_API_BASE_URL = "CORTEX_API_BASE_URL";
    /** API key (secret). */
    public static final String ENV_API_KEY = "CORTEX_API_KEY";
    /** API key ID - a small integer (e.g. 158); maps to the x-xdr-auth-id header. */
    public static final String ENV_API_KEY_ID = "CORTEX_API_KEY_ID";

    // HTTP headers used by the platform REST API (for provisioning / connection test).
    public static final String HEADER_AUTH_ID = "x-xdr-auth-id";
    public static final String HEADER_AUTHORIZATION = "Authorization";

    // ---------------------------------------------------------------------
    // image scan command (CLI v0.31.0+).
    // ---------------------------------------------------------------------
    public static final String CMD_IMAGE = "image";
    public static final String CMD_SCAN = "scan";

    /** Required when the source is a tar archive; without it the CLI treats the path as an image reference. */
    public static final String FLAG_ARCHIVE = "--archive";
    /** docker-archive (default) | oci-archive. */
    public static final String FLAG_ARCHIVE_FORMAT = "--archive-format";
    /** human-readable (default) | json. */
    public static final String FLAG_OUTPUT_FORMAT = "--output-format";
    /** Name assigned to the scanned image. */
    public static final String FLAG_NAME = "--name";
    /** Docker daemon socket to connect to (note: NOT {@code --docker-address}). */
    public static final String FLAG_DOCKER_HOST = "--docker-host";
    /** CI pipeline identifier. */
    public static final String FLAG_CI_PIPELINE_ID = "--ci-pipeline-id";
    /** CI build identifier. */
    public static final String FLAG_CI_BUILD_ID = "--ci-build-id";
    /** Timeout in seconds (CLI default: 60). */
    public static final String FLAG_TIMEOUT = "--timeout";
    /** Scan source, used by the tenant to scope source-based policies to CI scans. */
    public static final String FLAG_SOURCE = "--source";
    /** Controls how much scan data is uploaded to / retained by the tenant. */
    public static final String FLAG_UPLOAD_MODE = "--upload-mode";

    public static final String ARCHIVE_FORMAT_DOCKER = "docker-archive";
    public static final String ARCHIVE_FORMAT_OCI = "oci-archive";
    public static final String OUTPUT_FORMAT_JSON = "json";
    public static final String OUTPUT_FORMAT_HUMAN = "human-readable";

    // ---------------------------------------------------------------------
    // code scan command (CLI v0.101.0 and v0.111.0, verified on a live tenant).
    // ---------------------------------------------------------------------
    public static final String CMD_CODE = "code";

    /** Directory to scan. */
    public static final String FLAG_DIRECTORY = "--directory";
    /** Repository ID in owner/repo format (required by the CLI). */
    public static final String FLAG_REPO_ID = "--repo-id";
    /**
     * Global flag (before the subcommand). At "error" the CLI prints its error log
     * line (e.g. "an error occurred: Invalid repo-id format") to stdout; by default
     * it only goes to ~/.cortexcli/cortexcli-log.
     */
    public static final String FLAG_LOG_LEVEL = "--log-level";

    public static final String LOG_LEVEL_ERROR = "error";
    /** Repository URL (optional). */
    public static final String FLAG_REPO_URL = "--repo-url";
    /** Branch name (optional). */
    public static final String FLAG_BRANCH = "--branch";
    /** Report output format. Only one format per run ("cli,json" writes nothing). */
    public static final String FLAG_OUTPUT = "--output";
    /** File the report is written to. */
    public static final String FLAG_OUTPUT_FILE_PATH = "--output-file-path";
    /** Comma-separated frameworks to scan. */
    public static final String FLAG_FRAMEWORK = "--framework";
    /** Comma-separated frameworks to skip. */
    public static final String FLAG_SKIP_FRAMEWORK = "--skip-framework";
    /** File or directory to skip. */
    public static final String FLAG_SKIP_PATH = "--skip-path";

    /** Values accepted by --framework / --skip-framework. */
    public static final List<String> CODE_FRAMEWORKS = List.of(
            "TERRAFORM",
            "TERRAFORMPLAN",
            "TERRAFORMJSON",
            "CLOUDFORMATION",
            "SERVERLESS",
            "ANSIBLE",
            "OPENAPI",
            "DOCKER",
            "DOCKERFILE",
            "KUBERNETES",
            "HELM",
            "KUSTOMIZE",
            "BICEP",
            "ARM",
            "SCA",
            "SECRETS",
            "GIT");

    /** Code scan --source value. An uppercase enum: "Jenkins" fails with exit 2. */
    public static final String SOURCE_JENKINS = "JENKINS";

    /** Code scan --upload-mode values. */
    public static final String UPLOAD_MODE_UPLOAD = "upload";

    public static final String UPLOAD_MODE_NO_UPLOAD = "no-upload";
    public static final String UPLOAD_MODE_NO_CODE = "no-code";

    /** Stdout markers wrapping a JSON error object on code scan failures. */
    public static final String SCAN_ERROR_START = "<SCAN_ERROR_START>";

    public static final String SCAN_ERROR_END = "<SCAN_ERROR_END>";

    /** Folder under the workspace temp directory ({@code <workspace>@tmp}) for code scan reports. */
    public static final String TEMP_DIR = "cortex";

    // ---------------------------------------------------------------------
    // Exit codes (observed).
    // ---------------------------------------------------------------------
    /** Scan completed and PASSED policy. */
    public static final int EXIT_PASS = 0;
    /**
     * Image scan: completed but FAILED policy (documented; to be confirmed against a blocking image).
     * Code scan: completed with findings (no-upload mode only; upload modes return 0 even with findings).
     */
    public static final int EXIT_FAIL = 1;
    /** Error (bad args, license/service unavailable, etc.). */
    public static final int EXIT_ERROR = 2;

    // ---------------------------------------------------------------------
    // Binary provisioning — official download-link endpoint on the tenant API.
    // Returns { checksum, expiration, file_name, signed_url }.
    // ---------------------------------------------------------------------
    public static final String DOWNLOAD_LINK_PATH = "/public_api/v1/unified-cli/releases/download-link";
    public static final String DOWNLOAD_PARAM_OS = "os";
    public static final String DOWNLOAD_PARAM_ARCH = "architecture";

    // os values
    public static final String OS_LINUX = "linux";
    public static final String OS_DARWIN = "darwin";
    public static final String OS_WINDOWS = "windows";
    // architecture values
    public static final String ARCH_AMD64 = "amd64";
    public static final String ARCH_ARM64 = "arm64";

    /** The downloaded binary is a static Go executable — no JRE/Java is required on the agent. */
    public static final String CLI_BINARY_NAME = "cortexcli";
}
