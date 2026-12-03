package org.jenkinsci.plugins.cortexcloud.scanner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A throwaway git repository for tests, driven by the real {@code git}
 * binary. Commits use a fixed identity and never sign, so the developer's
 * git configuration does not matter.
 */
public final class GitTestRepo implements RepoInfo.GitProbe {

    private static Boolean available;

    private final File dir;

    private GitTestRepo(File dir) {
        this.dir = dir;
    }

    /** @return true when {@code git --version} runs. */
    public static synchronized boolean gitAvailable() {
        if (available == null) {
            try {
                available = exec(new File("."), "git", "--version") != null;
            } catch (IOException | InterruptedException e) {
                available = false;
            }
        }
        return available;
    }

    /** Creates {@code dir}, runs {@code git init}, and commits one file on {@code branch}. */
    public static GitTestRepo init(File dir, String branch) throws IOException, InterruptedException {
        Files.createDirectories(dir.toPath());
        GitTestRepo r = new GitTestRepo(dir);
        r.gitOrFail("init", "-q");
        r.gitOrFail("symbolic-ref", "HEAD", "refs/heads/" + branch);
        Files.writeString(new File(dir, "main.tf").toPath(), "# test\n", StandardCharsets.UTF_8);
        r.gitOrFail("add", "main.tf");
        r.gitOrFail("commit", "-q", "-m", "init");
        return r;
    }

    /** Wraps an existing directory (which may not be a repository). */
    public static GitTestRepo at(File dir) {
        return new GitTestRepo(dir);
    }

    public File getDir() {
        return dir;
    }

    /** Runs git in the repository; throws when it fails. */
    public String git(String... args) throws IOException, InterruptedException {
        return gitOrFail(args);
    }

    /** {@link RepoInfo.GitProbe} view: null on failure, like the agent probe. */
    @Override
    public String run(String... args) throws InterruptedException {
        try {
            String s = exec(dir, cmd(args));
            return s == null || s.trim().isEmpty() ? null : s.trim();
        } catch (IOException e) {
            return null;
        }
    }

    private String gitOrFail(String... args) throws IOException, InterruptedException {
        String out = exec(dir, cmd(args));
        if (out == null) {
            throw new IOException("git " + String.join(" ", args) + " failed in " + dir);
        }
        return out.trim();
    }

    private List<String> cmdList(String... args) {
        List<String> c = new ArrayList<>();
        c.add("git");
        c.add("-c");
        c.add("user.name=Test");
        c.add("-c");
        c.add("user.email=test@example.invalid");
        c.add("-c");
        c.add("commit.gpgsign=false");
        c.add("-c");
        c.add("init.defaultBranch=main");
        c.add("-C");
        c.add(dir.getAbsolutePath());
        for (String a : args) {
            c.add(a);
        }
        return c;
    }

    private String[] cmd(String... args) {
        return cmdList(args).toArray(new String[0]);
    }

    /** @return stdout, or null when the exit code is not 0. */
    private static String exec(File cwd, String... cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd).redirectErrorStream(false);
        Map<String, String> env = pb.environment();
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("LC_ALL", "C");
        env.remove("GIT_DIR");
        env.remove("GIT_WORK_TREE");
        File parent = cwd.getAbsoluteFile().getParentFile();
        if (parent != null) {
            // Never pick up a repository that contains the test directory (e.g. this project).
            env.put("GIT_CEILING_DIRECTORIES", parent.getAbsolutePath());
        }
        Process p = pb.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            in.transferTo(out);
        }
        p.getErrorStream().transferTo(new ByteArrayOutputStream());
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return null;
        }
        return p.exitValue() == 0 ? out.toString(StandardCharsets.UTF_8) : null;
    }
}
