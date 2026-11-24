package org.jenkinsci.plugins.cortexcloud.scanner;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.TaskListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs {@code git -C <dir> -c safe.bareRepository=explicit -c core.fsmonitor=false ...} on the node that holds {@code dir}, through
 * the build's {@link Launcher}, so detection works on remote agents. No shell
 * is involved, the command is not echoed to the build log, and every failure
 * (git not installed, not a repository, non-zero exit, timeout) just returns
 * {@code null}.
 */
public final class AgentGitProbe implements RepoInfo.GitProbe {

    /** Per-command limit; git metadata reads are local and fast. */
    static final int TIMEOUT_SECONDS = 10;

    /** Max bytes kept of each of stdout and stderr. */
    static final int MAX_OUTPUT_BYTES = 64 * 1024;

    /** First stderr (bounded) that reported a safe.directory refusal, or null. */
    private String refusedStderr;

    private String executable = "git";

    private final Launcher launcher;
    private final FilePath dir;
    private final EnvVars env;

    /**
     * @param dir       directory to inspect (the scan directory)
     * @param workspace git does not search above this directory for a repository,
     *                  so a repository that merely contains the workspace is ignored
     */
    public AgentGitProbe(Launcher launcher, FilePath dir, FilePath workspace, EnvVars buildEnv) {
        this.launcher = launcher;
        this.dir = dir;
        this.env = new EnvVars(buildEnv);
        // Detect from the scanned directory itself, not a repository chosen by the build env.
        this.env.remove("GIT_DIR");
        this.env.remove("GIT_WORK_TREE");
        FilePath above = workspace.getParent();
        if (above != null) {
            this.env.put("GIT_CEILING_DIRECTORIES", above.getRemote());
        } else {
            this.env.remove("GIT_CEILING_DIRECTORIES");
        }
        // Never prompt for credentials, take no locks, and keep output parseable.
        this.env.put("GIT_TERMINAL_PROMPT", "0");
        this.env.put("GIT_OPTIONAL_LOCKS", "0");
        this.env.put("LC_ALL", "C");
    }

    /** Uses another git executable (tests). */
    AgentGitProbe withExecutable(String executable) {
        this.executable = executable;
        return this;
    }

    @Override
    public String run(String... args) throws InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("-C");
        cmd.add(dir.getRemote());
        // Never run a bare repository found in the tree, and never start an fsmonitor hook.
        cmd.add("-c");
        cmd.add("safe.bareRepository=explicit");
        cmd.add("-c");
        cmd.add("core.fsmonitor=false");
        for (String a : args) {
            cmd.add(a);
        }
        BoundedOutputStream out = BoundedOutputStream.head(MAX_OUTPUT_BYTES);
        BoundedOutputStream err = BoundedOutputStream.head(MAX_OUTPUT_BYTES);
        try {
            int rc = launcher.launch()
                    .cmds(cmd)
                    .envs(env)
                    .pwd(dir)
                    .quiet(true)
                    .stdout(out)
                    .stderr(err)
                    .start()
                    .joinWithTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS, TaskListener.NULL);
            if (rc != 0) {
                noteStderr(err.toUtf8());
                return null;
            }
        } catch (IOException e) {
            // git missing on the agent, or the process could not be started.
            return null;
        }
        return Util.fixEmptyAndTrim(out.toUtf8());
    }

    /** Keeps the first stderr that reports a refused (dubious ownership) repository. */
    private void noteStderr(String stderr) {
        if (refusedStderr == null && RepoInfo.isSafeDirectoryRefusal(stderr)) {
            refusedStderr = stderr;
        }
    }

    @Override
    public boolean isRefused() {
        return refusedStderr != null;
    }

    @Override
    public String getDirectory() {
        return dir.getRemote();
    }
}
