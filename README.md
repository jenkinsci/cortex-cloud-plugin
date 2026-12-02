# Cortex Cloud Plugin for Jenkins

## Overview

The **Cortex Cloud** plugin integrates [Palo Alto Networks Cortex Cloud](https://www.paloaltonetworks.com/cortex)
container-image and source-code scanning into your Jenkins pipelines. Add a build step to any Freestyle or
Pipeline job and the plugin will scan your Docker images and source code against your Cortex Cloud tenant,
surface the findings on the build page, and optionally **fail the build** when a policy is
violated or when vulnerabilities meet a severity threshold you choose. This plugin replaces the
legacy Prisma Cloud Compute (twistcli) plugin, using the Cortex Cloud Unified CLI and API.

It provisions the Cortex Cloud CLI automatically on the build node, runs the scan, and reports
results back into Jenkins — giving your teams fast, in-pipeline feedback on image risk before
artifacts are promoted or deployed.

## Features

- **Container image scanning** as a build step for both **Freestyle** and **Pipeline** jobs
  (Pipeline symbol: `cortexScanImage`).
- **Code scanning** of the workspace for IaC misconfigurations, secrets, SCA vulnerabilities and
  licenses (Pipeline symbol: `cortexScanCode`).
- **Secure global configuration** — the API key is stored encrypted as a Jenkins `Secret`,
  injected into the CLI as an environment variable, and masked in build logs.
- **Severity-threshold gating** — fail the build when findings reach a chosen severity
  (`LOW`, `MEDIUM`, `HIGH`, or `CRITICAL`).
- **Policy-violation gating** — fail the build when the scan is rejected by tenant policy.
- **Per-build results view** — vulnerabilities, compliance issues, code findings, and pass/fail
  status are shown on one **Cortex Cloud Scan** page per build.
- **Automatic CLI provisioning** — the Cortex Cloud CLI is downloaded, checksum-verified, and
  cached on the build node, or you can point the plugin at a pre-installed binary.

## Prerequisites

Before you begin, make sure you have:

- A **Cortex Cloud tenant** with API credentials — an **API base URL**, **API key**, and
  **API key ID**.
- For image scanning, **Docker available on the build agent** that runs the scan, so the CLI can
  access the image being scanned.
- For **code scanning**, see the [agent requirements](#code-scanning) below.

## Getting started

### 1. Configure your Cortex Cloud connection

Configure the plugin globally under **Manage Jenkins → System → Cortex Cloud**:

| Field | Description |
| --- | --- |
| **API base URL** | Your tenant API URL, e.g. `https://api-<tenant>.xdr.<region>.paloaltonetworks.com`. Must be an HTTPS URL for a public tenant. |
| **API key** | Your Cortex Cloud API key. Stored encrypted as a Jenkins `Secret` and never rendered back in plain text. |
| **API key ID** | The numeric Cortex Cloud API key ID. |
| **CLI path** *(optional)* | Absolute path to a pre-installed `cortexcli` binary on the build node. Leave blank to have the plugin download and cache the CLI automatically. |
| **Debug** *(optional)* | Emit verbose CLI output to the build log. |

> **Where do I get these?** In your Cortex Cloud tenant, refer to the
> [Cortex Cloud documentation](https://docs-cortex.paloaltonetworks.com/) for the exact steps and the required role/permissions for your tenant.

Use the **Test Connection** button to verify the base URL and credentials before saving.

#### Proxy

- Calls from the controller to the Cortex API and CLI download use the Jenkins proxy settings
  (**Manage Jenkins → System → HTTP Proxy Configuration**).
- The Cortex CLI runs on the build agent and uses that agent's standard `HTTP_PROXY` /
  `HTTPS_PROXY` environment variables. Set them on the node, or with `withEnv` in Pipeline.
- For code scans, proxy and CA settings (`HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`, `NO_PROXY` in
  any case, `SSL_CERT_FILE`, `SSL_CERT_DIR`) are honored. `CORTEX_*` and `CAS_*` variables from the
  job or agent are ignored so they can't change the scan; the plugin sets its own API variables.

### 2. Add a scan to your job

**Freestyle jobs:**

1. In the job configuration, add a build step: **Scan container image with Cortex Cloud**.
2. Set the **image** to scan (for example `alpine:3.20` or `myrepo/app:${BUILD_NUMBER}`).
3. Optionally set the Docker host, scan name, timeout, severity threshold, and whether a policy
   violation should fail the build.

**Pipeline jobs** — use the `cortexScanImage` step (only `image` is required):

```groovy
// Minimal
cortexScanImage image: 'alpine:3.20'

// With options
cortexScanImage image: 'alpine:3.20',
                severityThreshold: 'HIGH',
                failBuildOnPolicyViolation: true,
                dockerHost: 'unix:///var/run/docker.sock',
                scanName: 'my-image',
                uploadMode: 'no-upload',
                timeout: 120
```

## Code scanning

The `cortexScanCode` step (Freestyle: **Scan code with Cortex Cloud**) runs
`cortexcli code scan` on a directory in the workspace. It does not check out code, so run it after
`checkout scm`.

```groovy
// Minimal: run after a git checkout; repo ID, URL and branch are detected
checkout scm
cortexScanCode()

// Not a git checkout: set the branch (and usually the repo ID) yourself
cortexScanCode repoId: 'my-org/my-repo', branch: 'main'

// With options
cortexScanCode directory: 'src',
               repoId: 'my-org/my-repo',
               branch: 'main',
               uploadMode: 'upload',
               frameworks: 'terraform,secrets',
               severityThreshold: 'HIGH',
               failOnThresholdBreach: true,
               timeout: 900
```

**How the repository and branch are detected.** When `repoId` or `branch` is blank:

- **Branch:** in a multibranch pull request build (`CHANGE_ID` set), `CHANGE_BRANCH`, the PR's
  source branch (`BRANCH_NAME` is `PR-<number>` there). For a pull request from a fork
  (`CHANGE_FORK` set), `BRANCH_NAME` (`PR-<number>`), so a fork branch is never reported under
  the name of a branch in your repository. Otherwise `BRANCH_NAME` (multibranch),
  then `GIT_BRANCH` without the remote prefix (`origin/`)
  or `refs/heads/`, then the git checkout in the scanned directory. Git is run on the agent: the
  checked-out branch, or for a detached HEAD the branch whose tip is HEAD. When several branches
  match, `upload` and `no-code` fail and ask for `branch`; `no-upload` uses `main`, then `master`. A Pipeline `git(...)` step does not set `env.GIT_BRANCH`, so the git
  checkout is what makes `cortexScanCode()` work there.
- **Repository URL:** `GIT_URL`, then `remote.origin.url` of the git checkout. The user name,
  password or token before `@`, and any query string or fragment (`?token=...`), are removed before
  the URL is logged or sent as `--repo-url`.
- **Repository ID:** the path of that URL (`owner/repo`) when there is one, else derived from the
  job's full name: `jenkins/<job name>` for a top-level job, the folder path (`team/app`) for a job
  in a folder, without the branch segment of a multibranch job.

The `upload` and `no-code` modes need a branch. If none is found, the step fails before the CLI
runs with: *Could not determine the branch to scan. Set Branch on the step (Pipeline: branch:
'main'), or run the scan inside a git checkout.* The console shows what was
detected, for example `Repository: my-org/my-repo (from git remote), ... branch: main (from git)`.

**Agent requirements.** The CLI code scanner needs:

- Tested on **Linux agents (glibc 2.36+)**, for example Debian 12+ or Ubuntu 24.04+. On older
  Linux systems (Debian 11, Ubuntu 22.04) the CLI fails with a `GLIBC_2.3x not found` error.
- **Node.js 22 or newer** on `PATH` for SCA. Without it the CLI skips SCA and the results page
  shows a notice.
- **Python 3 with `venv`** (`python3`, `python3-venv`) for full Python dependency and license results.

**How the result is decided:**

| CLI exit code | Meaning | Build result |
| --- | --- | --- |
| `0` | No findings, or findings in upload mode | Gated by `severityThreshold` |
| `1` with a JSON report | Completed with findings | Gated by `severityThreshold` |
| `1` without a report, or `2` | The scan errored | **Failure**, always |

When findings reach `severityThreshold`, the build fails, or is marked **unstable** if
`failOnThresholdBreach` is unchecked. The code step has no tenant-policy gate, so it does not have
the `failBuildOnPolicyViolation` option of `cortexScanImage`. With a threshold set and no report
written, the build fails closed unless `failOnUnparseableResults` is unchecked. A scan error always
fails the build.

Findings with an empty severity, or one that is not critical, high, medium or low, are shown as
**Unknown**. They never fail the build: the console and the results page say how many findings
were not evaluated against the threshold.

## How build results are determined

These rules apply to the image scan step. Code scan results are described [above](#code-scanning).

A scan succeeds only when **both** conditions are met:

1. **CLI exit code** — the scan is considered failed when the CLI reports a policy violation
   (exit code `1`) or an error (any other non-zero exit code).
2. **Severity threshold** — when `severityThreshold` is set above `NONE`, the build fails if any
   finding is at or above the selected severity, independently of the CLI exit code. The threshold
   is compared with the vulnerability severity the CLI reports for each finding
   (`xdm.vulnerability.severity`), for vulnerabilities and for compliance findings that carry one.
   The compliance severity shown on the results page is for display only and is not gated; use the
   CLI exit code (tenant policies) to block on compliance findings.

A severity-threshold breach always fails the build, regardless of the `failBuildOnPolicyViolation`
checkbox — setting a threshold is treated as an explicit request to gate on findings. When the
`failBuildOnPolicyViolation` gate fails (CLI exit code) and that option is enabled (the default),
the build is likewise aborted.

If a threshold is configured but the CLI produces no machine-readable findings to evaluate it
against (for example, an unexpected CLI output shape), the build **fails closed** so a vulnerable
image cannot pass on a green build. Uncheck `failOnUnparseableResults` to fall back to
exit-code-only gating in that case.

Either way, a **Cortex Cloud Scan** result is attached to the build so the findings and
pass/fail status are always visible on the build page.

## Configuration reference

### Build step (`cortexScanImage`)

| Option | Description | Default |
| --- | --- | --- |
| `image` | Image reference to scan (supports environment-variable expansion). **Required.** | — |
| `dockerHost` | Docker daemon socket to use (maps to the CLI `--docker-host`). | *(unset — CLI default)* |
| `scanName` | Friendly name for the scan (maps to the CLI `--name`). | *(image reference)* |
| `source` | Scan source reported to the tenant (maps to the CLI `--source`). Supports environment-variable expansion. Not accepted by `image scan` in cortexcli 0.111.0 (the scan exits with code 2), so leave it unset with that CLI. | *(unset — CLI default)* |
| `uploadMode` | How much scan data is uploaded to the tenant: `upload`, `no-code` or `no-upload` (maps to the CLI global `--upload-mode`, placed before `image scan`). Supports environment-variable expansion in Pipeline; other values fail the build before the CLI runs. | *(unset — CLI default)* |
| `severityThreshold` | Fail the build when a finding's vulnerability severity reaches this level: `NONE`, `LOW`, `MEDIUM`, `HIGH`, or `CRITICAL`. The compliance severity is display only. | `NONE` |
| `timeout` | Scan timeout in seconds; `0` or a negative value falls back to the CLI default. | `0` (CLI default) |
| `failBuildOnPolicyViolation` | Tenant policy gate only: fail the build when the CLI reports a policy violation (exit code `1`). A severity-threshold breach always fails the build. | `true` |
| `failOnUnparseableResults` | When a `severityThreshold` is set but no machine-readable findings can be parsed, fail the build (fail closed). Uncheck to fall back to exit-code-only gating. | `true` |

### Build step (`cortexScanCode`)

| Option | Description | Default |
| --- | --- | --- |
| `directory` | Directory to scan, relative to the workspace. Must stay inside the workspace. | `.` |
| `repoId` | Repository ID in `owner/repo` format (CLI `--repo-id`). | Derived from `GIT_URL` or the git remote, else `jenkins/<job full name>` (folder jobs keep their folder path) |
| `branch` | Branch reported to the tenant (CLI `--branch`). Required by `upload` and `no-code`. | Derived from `CHANGE_BRANCH` (pull request builds; `BRANCH_NAME`, `PR-<number>`, for a pull request from a fork), `BRANCH_NAME`, `GIT_BRANCH`, or the git checkout |
| `uploadMode` | `upload`, `no-code` (results without code blocks) or `no-upload` (results in Jenkins only). | `upload` |
| `frameworks` | Comma-separated frameworks to scan, for example `terraform,secrets` (CLI `--framework`). | *(all)* |
| `skipFrameworks` | Comma-separated frameworks to skip (CLI `--skip-framework`). | *(none)* |
| `skipPath` | One file or directory to skip (CLI `--skip-path`). | *(none)* |
| `severityThreshold` | Gate on findings at or above `LOW`, `MEDIUM`, `HIGH` or `CRITICAL`. `NONE` reports findings without failing the build. | `NONE` |
| `keepReport` | Keep a copy of the JSON report in the workspace's `@tmp/cortex` directory (`<workspace>@tmp/cortex/kept-code-scan-*.json`). | `false` |
| `timeout` | Scan timeout in seconds; `0` uses the CLI default. | `0` (15 minutes) |
| `failOnThresholdBreach` | Fail the build on a threshold breach; when unchecked, mark it unstable. | `true` |
| `failOnUnparseableResults` | With a threshold set, fail when the report is missing or cannot be parsed, or when finding counts are unknown (even if `failOnThresholdBreach` is unchecked). Uncheck to only warn. Findings with an empty or unknown severity never fail the build; they are shown as a warning. | `true` |

### Global configuration

| Option | Description | Default |
| --- | --- | --- |
| `apiBaseUrl` | Tenant API base URL (HTTPS). | — |
| `apiKey` | Cortex Cloud API key (stored encrypted). | — |
| `apiKeyId` | Numeric Cortex Cloud API key ID. | — |
| `cliPath` | Path to a pre-installed CLI binary; blank to auto-download. | *(unset — auto-download)* |
| `debug` | Verbose CLI output in the build log. | `false` |

## Security

The API key is stored as an encrypted Jenkins `Secret`, injected into the CLI process as an
environment variable (never as a command-line argument), and masked in build logs. The CLI is
downloaded over HTTPS and integrity-verified against a checksum before it is executed, and the
configurable API base URL is validated to reduce the risk of SSRF.

To report a suspected vulnerability, please follow the
[Jenkins security process](https://www.jenkins.io/security/) rather than opening a public issue.

## Building from source

This is a standard Maven Jenkins plugin. With JDK 17 (or newer, as supported by the Jenkins
parent POM):

```bash
mvn clean verify   # compile, run tests, and produce target/cortex-cloud.hpi
mvn hpi:run        # run a local Jenkins with the plugin loaded for manual testing
```

For general guidance on developing Jenkins plugins, see the
[Jenkins plugin development documentation](https://www.jenkins.io/doc/developer/plugin-development/).

## Changelog

Release notes are published on the
[GitHub Releases page](https://github.com/jenkinsci/cortex-cloud-plugin/releases).

## Contributing

Contributions are welcome! Please open an [issue](https://github.com/jenkinsci/cortex-cloud-plugin/issues)
or [pull request](https://github.com/jenkinsci/cortex-cloud-plugin/pulls), and follow the standard
[Jenkins plugin contribution guidelines](https://www.jenkins.io/doc/developer/).

## Support

- **Bugs & feature requests:** [open an issue](https://github.com/jenkinsci/cortex-cloud-plugin/issues) on GitHub.
- **Security issues:** report privately via the [Jenkins security process](https://www.jenkins.io/security/).
- **Cortex Cloud product help:** contact [Palo Alto Networks support](https://www.paloaltonetworks.com/cortex).

## License

Licensed under the MIT License. See [LICENSE](LICENSE) for the full text.
