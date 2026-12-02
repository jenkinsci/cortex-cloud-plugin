package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepoInfoTest {

    private static Map<String, String> env(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    /** Repo id the step resolves from the environment only (no git). */
    private static RepoInfo.Resolved repoIdWithSource(String explicit, Map<String, String> env) {
        try {
            return RepoInfo.resolveRepoIdWithSource(explicit, RepoInfo.resolveRepoUrlWithSource(env, null), env);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static String repoId(String explicit, Map<String, String> env) {
        RepoInfo.Resolved r = repoIdWithSource(explicit, env);
        return r == null ? null : r.getValue();
    }

    /** Branch the step resolves from the parameter and environment only (no git). */
    private static String branch(String explicit, Map<String, String> env) {
        try {
            RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(explicit, env, null, null);
            return r == null ? null : r.getValue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Repo url the step resolves from {@code GIT_URL} only (no git). */
    private static String repoUrl(Map<String, String> env) {
        try {
            RepoInfo.Resolved r = RepoInfo.resolveRepoUrlWithSource(env, null);
            return r == null ? null : r.getValue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void repoIdFromGitUrlForms() {
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("https://github.com/owner/repo.git"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("https://github.com/owner/repo"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("https://github.com/owner/repo/"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("https://user:tok@github.com/owner/repo.git"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("git@github.com:owner/repo.git"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("git@github.com:owner/repo"));
        assertEquals("owner/repo", RepoInfo.repoIdFromGitUrl("ssh://git@gitlab.example.com:2222/owner/repo.git"));
        assertEquals("group/sub/repo", RepoInfo.repoIdFromGitUrl("https://gitlab.example.com/group/sub/repo.git"));
        assertEquals("group/sub/repo", RepoInfo.repoIdFromGitUrl("git@gitlab.example.com:group/sub/repo.git"));
        assertNull(RepoInfo.repoIdFromGitUrl("https://github.com"));
        assertNull(RepoInfo.repoIdFromGitUrl(""));
        assertNull(RepoInfo.repoIdFromGitUrl(null));
    }

    @Test
    void repoIdPrecedence() {
        Map<String, String> e = env("GIT_URL", "https://github.com/owner/repo.git", "JOB_NAME", "folder/job");
        assertEquals("explicit/id", repoId("explicit/id", e));
        assertEquals("owner/repo", repoId(null, e));
        assertEquals("owner/repo", repoId("  ", e));
        assertEquals("folder/job", repoId(null, env("JOB_NAME", "folder/job")));
        // GIT_URL with a single segment is not owner/repo: fall back to JOB_NAME.
        assertEquals(
                "jenkins/job", repoId(null, env("GIT_URL", "https://git.example.com/repo.git", "JOB_NAME", "job")));
        assertNull(repoId(null, env()));
    }

    @Test
    void branchPrecedence() {
        assertEquals("main", branch(null, env("GIT_BRANCH", "origin/main")));
        assertEquals("feature/x", branch(null, env("GIT_BRANCH", "origin/feature/x")));
        assertEquals("main", branch(null, env("GIT_BRANCH", "refs/heads/main")));
        assertEquals("main", branch(null, env("GIT_BRANCH", "refs/remotes/origin/main")));
        // BRANCH_NAME (multibranch) wins over GIT_BRANCH.
        assertEquals("other", branch(null, env("GIT_BRANCH", "dev", "BRANCH_NAME", "other")));
        assertEquals("dev", branch(null, env("GIT_BRANCH", "dev")));
        assertEquals("PR-12", branch(null, env("BRANCH_NAME", "PR-12")));
        assertEquals("rel", branch("rel", env("GIT_BRANCH", "origin/main")));
        assertEquals("rel", branch(" rel ", env("BRANCH_NAME", "PR-1")));
        assertNull(branch(null, env()));
    }

    @Test
    void pullRequestBuildUsesChangeBranch() throws Exception {
        RepoInfo.GitProbe noGit = args -> null;
        // Multibranch PR build: BRANCH_NAME is PR-123, CHANGE_BRANCH is the source branch.
        Map<String, String> pr = env("CHANGE_ID", "123", "CHANGE_BRANCH", "feature/login", "BRANCH_NAME", "PR-123");
        RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(null, pr, noGit, null);
        assertEquals("feature/login", r.getValue());
        assertEquals(RepoInfo.SOURCE_CHANGE_BRANCH, r.getSource());
        assertEquals("feature/login", branch(null, pr));
        // CHANGE_BRANCH also wins over GIT_BRANCH and git detection.
        Map<String, String> prGit = env("CHANGE_ID", "7", "CHANGE_BRANCH", "fix", "GIT_BRANCH", "origin/PR-7");
        assertEquals(
                "fix",
                RepoInfo.resolveBranchWithSource(null, prGit, args -> "main", null)
                        .getValue());
        // An explicit branch parameter still wins.
        RepoInfo.Resolved explicit = RepoInfo.resolveBranchWithSource("release", pr, noGit, null);
        assertEquals("release", explicit.getValue());
        assertEquals(RepoInfo.SOURCE_BRANCH_PARAMETER, explicit.getSource());
    }

    @Test
    void changeBranchIgnoredWithoutChangeId() throws Exception {
        RepoInfo.GitProbe noGit = args -> null;
        // CHANGE_BRANCH without CHANGE_ID is not a PR build: BRANCH_NAME is used.
        assertEquals(
                "main",
                RepoInfo.resolveBranchWithSource(null, env("CHANGE_BRANCH", "x", "BRANCH_NAME", "main"), noGit, null)
                        .getValue());
        // PR build with a blank CHANGE_BRANCH falls back to BRANCH_NAME.
        RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(
                null, env("CHANGE_ID", "5", "CHANGE_BRANCH", " ", "BRANCH_NAME", "PR-5"), noGit, null);
        assertEquals("PR-5", r.getValue());
        assertEquals(RepoInfo.SOURCE_BRANCH_NAME, r.getSource());
    }

    @Test
    void branchSourcesAreReported() throws Exception {
        RepoInfo.GitProbe noGit = args -> null;
        assertEquals(
                RepoInfo.SOURCE_BRANCH_PARAMETER,
                RepoInfo.resolveBranchWithSource("x", env("BRANCH_NAME", "y"), noGit, null)
                        .getSource());
        assertEquals(
                RepoInfo.SOURCE_BRANCH_NAME,
                RepoInfo.resolveBranchWithSource(null, env("BRANCH_NAME", "y"), noGit, null)
                        .getSource());
        RepoInfo.Resolved gb = RepoInfo.resolveBranchWithSource(null, env("GIT_BRANCH", "origin/z"), noGit, null);
        assertEquals("z", gb.getValue());
        assertEquals(RepoInfo.SOURCE_GIT_BRANCH, gb.getSource());
        assertNull(RepoInfo.resolveBranchWithSource(null, env(), noGit, null));
        assertNull(RepoInfo.resolveBranchWithSource(null, env(), null, null));
    }

    @Test
    void gitBranchStripsAnyConfiguredRemote() throws Exception {
        // "upstream" is a configured remote, so "upstream/feature/x" is feature/x...
        RepoInfo.GitProbe remotes = args -> "remote".equals(args[0]) ? "origin\nupstream" : null;
        assertEquals(
                "feature/x",
                RepoInfo.resolveBranchWithSource(null, env("GIT_BRANCH", "upstream/feature/x"), remotes, null)
                        .getValue());
        // ...but without that remote, "feature/x" is a branch name and kept whole.
        assertEquals(
                "feature/x",
                RepoInfo.resolveBranchWithSource(null, env("GIT_BRANCH", "feature/x"), remotes, null)
                        .getValue());
        assertEquals("upstream/x", RepoInfo.stripBranchPrefix("upstream/x", List.of()));
        assertEquals("x", RepoInfo.stripBranchPrefix("upstream/x", List.of("upstream")));
        assertEquals("x", RepoInfo.stripBranchPrefix("refs/heads/x", List.of()));
        assertEquals("origin", RepoInfo.stripBranchPrefix("origin", List.of()));
    }

    @Test
    void refsToBranchNames() {
        List<String> remotes = List.of("origin", "my/fork");
        assertEquals("main", RepoInfo.branchFromRef("refs/heads/main", remotes));
        assertEquals("feature/x", RepoInfo.branchFromRef("refs/heads/feature/x", remotes));
        assertEquals("main", RepoInfo.branchFromRef("refs/remotes/origin/main", remotes));
        assertEquals("dev", RepoInfo.branchFromRef("refs/remotes/my/fork/dev", remotes));
        assertEquals("x", RepoInfo.branchFromRef("refs/remotes/unknown/x", remotes));
        assertNull(RepoInfo.branchFromRef("refs/remotes/origin/HEAD", remotes));
        assertNull(RepoInfo.branchFromRef("refs/tags/v1", remotes));
    }

    @Test
    void forkPullRequestUsesBranchName() throws Exception {
        RepoInfo.GitProbe noGit = args -> null;
        Map<String, String> fork =
                env("CHANGE_ID", "42", "CHANGE_BRANCH", "main", "CHANGE_FORK", "contributor", "BRANCH_NAME", "PR-42");
        RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(null, fork, noGit, null);
        assertEquals("PR-42", r.getValue());
        assertEquals(RepoInfo.SOURCE_BRANCH_NAME, r.getSource());
        assertEquals("Fork pull request: using branch PR-42", r.getNote());
        // Explicit branch still wins; an empty CHANGE_FORK is not a fork.
        assertEquals(
                "rel",
                RepoInfo.resolveBranchWithSource("rel", fork, noGit, null).getValue());
        Map<String, String> sameRepo =
                env("CHANGE_ID", "42", "CHANGE_BRANCH", "feature", "CHANGE_FORK", "", "BRANCH_NAME", "PR-42");
        assertEquals(
                "feature",
                RepoInfo.resolveBranchWithSource(null, sameRepo, noGit, null).getValue());
    }

    /** Fake git with a detached HEAD at {@code refs}. */
    private static RepoInfo.GitProbe detachedProbe(String refs) {
        return args -> {
            switch (args[0]) {
                case "for-each-ref":
                    return refs;
                case "remote":
                    return "origin";
                default:
                    return null;
            }
        };
    }

    @Test
    void detachedHeadWithSeveralBranchesIsNotGuessedWhenUploading() throws Exception {
        RepoInfo.GitProbe several = detachedProbe("refs/remotes/origin/main\nrefs/remotes/origin/develop");
        for (String mode : new String[] {"upload", "no-code"}) {
            RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(null, env(), several, mode);
            assertNull(r.getValue());
            assertEquals(List.of("develop", "main"), r.getCandidates());
        }
        // no-upload keeps picking main and noting it.
        RepoInfo.Resolved pick = RepoInfo.resolveBranchWithSource(null, env(), several, "no-upload");
        assertEquals("main", pick.getValue());
        assertTrue(pick.getNote().endsWith("using main"));
        // A single candidate still works in upload mode.
        RepoInfo.Resolved one =
                RepoInfo.resolveBranchWithSource(null, env(), detachedProbe("refs/remotes/origin/rel"), "upload");
        assertEquals("rel", one.getValue());
        assertTrue(one.getCandidates().isEmpty());
        // BRANCH_NAME set: used as before, git is not consulted.
        assertEquals(
                "main",
                RepoInfo.resolveBranchWithSource(null, env("BRANCH_NAME", "main"), several, "upload")
                        .getValue());
    }

    @Test
    void safeDirectoryMessages() {
        assertTrue(RepoInfo.isSafeDirectoryRefusal("fatal: detected dubious ownership in repository at '/ws'"));
        assertTrue(RepoInfo.isSafeDirectoryRefusal(
                "To add an exception, call: git config --global --add safe.directory /ws"));
        assertFalse(RepoInfo.isSafeDirectoryRefusal("fatal: not a git repository"));
        assertFalse(RepoInfo.isSafeDirectoryRefusal(null));
        assertEquals(
                "git refused to read /ws (dubious ownership). Run 'git config --global --add safe.directory /ws'"
                        + " on the agent, or set repoId and branch on the step.",
                RepoInfo.safeDirectoryMessage("/ws"));
        assertEquals(
                "Repository not detected; results will be uploaded as jenkins/job. Set repoId on the step to"
                        + " change this.",
                RepoInfo.repoNotDetectedMessage("jenkins/job"));
    }

    @Test
    void detachedHeadPicksSingleOrPreferredBranch() throws Exception {
        assertEquals(
                "rel",
                detached("refs/remotes/origin/HEAD\nrefs/remotes/origin/rel\nrefs/heads/rel")
                        .getValue());
        assertNull(detached("refs/remotes/origin/HEAD").getNote());

        RepoInfo.Resolved several = detached("refs/remotes/origin/b\nrefs/remotes/origin/main\nrefs/heads/a");
        assertEquals("main", several.getValue());
        assertEquals(RepoInfo.SOURCE_GIT, several.getSource());
        assertTrue(several.getNote().contains("a, b, main"));
        assertTrue(several.getNote().endsWith("using main"));
        assertEquals(
                "master",
                detached("refs/remotes/origin/zeta\nrefs/remotes/origin/master").getValue());
        assertEquals(
                "alpha",
                detached("refs/remotes/origin/zeta\nrefs/remotes/origin/alpha").getValue());
        assertNull(RepoInfo.resolveBranchWithSource(null, env(), args -> null, null));
    }

    /** Fake git: detached HEAD (symbolic-ref fails), for-each-ref prints {@code refs}. */
    private static RepoInfo.Resolved detached(String refs) throws InterruptedException {
        RepoInfo.Resolved r = RepoInfo.resolveBranchWithSource(
                null,
                env(),
                args -> {
                    switch (args[0]) {
                        case "for-each-ref":
                            return refs;
                        case "remote":
                            return "origin";
                        default:
                            return null;
                    }
                },
                null);
        return r == null ? new RepoInfo.Resolved(null, null) : r;
    }

    @Test
    void repoUrlStripsCredentials() {
        assertEquals(
                "https://github.com/owner/repo.git",
                repoUrl(env("GIT_URL", "https://user:tok@github.com/owner/repo.git")));
        assertEquals("git@github.com:owner/repo.git", repoUrl(env("GIT_URL", "git@github.com:owner/repo.git")));
        assertNull(repoUrl(env()));
    }

    @Test
    void userInfoIsStripped() {
        assertEquals("https://github.com/o/r.git", RepoInfo.stripUserInfo("https://user:ghp_xxx@github.com/o/r.git"));
        assertEquals("https://github.com/o/r.git", RepoInfo.stripUserInfo("https://ghp_xxx@github.com/o/r.git"));
        assertEquals(
                "ssh://gitlab.example.com:2222/o/r.git",
                RepoInfo.stripUserInfo("ssh://git:pw@gitlab.example.com:2222/o/r.git"));
        assertEquals("https://github.com/o/r.git", RepoInfo.stripUserInfo("https://github.com/o/r.git"));
        // scp-like form has no secret: unchanged.
        assertEquals("git@github.com:o/r.git", RepoInfo.stripUserInfo("git@github.com:o/r.git"));
        // An '@' in the path is not user-info.
        assertEquals("https://host/o/r@x.git", RepoInfo.stripUserInfo("https://host/o/r@x.git"));
    }

    @Test
    void queryAndFragmentAreStripped() {
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://host/o/r.git?token=abc123"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://host/o/r.git#access_token=abc123"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://user:pw@host/o/r.git?private_token=x#y"));
        assertEquals("https://host", RepoInfo.stripUserInfo("https://host?token=x"));
        assertEquals("git@host:o/r.git", RepoInfo.stripUserInfo("git@host:o/r.git?token=x"));
        // A '?' or '#' inside the password is part of the user-info, not a query.
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://u:a?b#c@host/o/r.git"));
        assertEquals(
                "https://github.com/owner/repo.git",
                repoUrl(env("GIT_URL", "https://github.com/owner/repo.git?token=ghp_secret")));
    }

    @Test
    void userInfoWithSlashOrAtIsStripped() {
        // Stricter than before: a '/' in the password ends the authority (as in git), so the URL is omitted.
        assertNull(RepoInfo.stripUserInfo("https://user:to/ken@host/o/r.git"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://us@er:p@ss@host/o/r.git"));
        assertEquals("https://host/o/r", RepoInfo.stripUserInfo("https://tok@host/o/r"));
        assertEquals("ssh://host:22/o/r.git", RepoInfo.stripUserInfo("ssh://git@host:22/o/r.git"));
        assertEquals("git@host:o/r.git", RepoInfo.stripUserInfo("git@host:o/r.git"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://host/o/r.git"));
        assertEquals("https://host", RepoInfo.stripUserInfo("https://u:p@host"));
        // '@' only in the query or fragment is not user-info; the query itself is dropped.
        assertEquals("https://host/o/r", RepoInfo.stripUserInfo("https://host/o/r?a=b@c"));
        assertEquals("https://host/o/r", RepoInfo.stripUserInfo("https://t@host/o/r?a=b@c"));
        assertNull(RepoInfo.stripUserInfo(null));
        // The token never reaches the derived repo id.
        assertEquals("o/r", RepoInfo.repoIdFromGitUrl(RepoInfo.stripUserInfo("https://user:tok@host/o/r.git")));
    }

    @Test
    void userInfoWithDelimitersInPasswordIsStripped() {
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://u:a#b@host/o/r.git"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://u:a?b@host/o/r.git"));
        // A '/' in the password breaks git's parsing too: omitted (stricter than before).
        assertNull(RepoInfo.stripUserInfo("https://u:a/b@host"));
        assertEquals("https://host", RepoInfo.stripUserInfo("https://tok@host"));
        assertEquals("https://host:8443/o/r.git", RepoInfo.stripUserInfo("https://u:p@host:8443/o/r.git"));
        // The ssh user name is stripped like any other user-info.
        assertEquals("ssh://host:22/o/r.git", RepoInfo.stripUserInfo("ssh://git@host:22/o/r.git"));
        assertEquals("git@host:o/r.git", RepoInfo.stripUserInfo("git@host:o/r.git"));
        // '@' after the authority is kept.
        assertEquals("https://host/o/r@x.git", RepoInfo.stripUserInfo("https://host/o/r@x.git"));
        // '@' in the query or fragment: the query and fragment are dropped.
        assertEquals("https://host:8443/o/r", RepoInfo.stripUserInfo("https://u:p@host:8443/o/r?q=a@b"));
        assertEquals("https://host/o/r", RepoInfo.stripUserInfo("https://host/o/r#a@b"));
    }

    @Test
    void userInfoEndsAtLastAtBeforeFirstSlash() {
        assertEquals("https://github.com/o/r", RepoInfo.stripUserInfo("https://ghp_x?y@github.com/o/r"));
        assertEquals("https://host/o", RepoInfo.stripUserInfo("https://u:123?x@host/o"));
        assertEquals("https://host/o/r.git", RepoInfo.stripUserInfo("https://u:a#b@host/o/r.git"));
        assertNull(RepoInfo.stripUserInfo("https://u:a/b@host"));
        assertEquals("https://host", RepoInfo.stripUserInfo("https://tok@host"));
        assertEquals("https://host:8443/o/r.git", RepoInfo.stripUserInfo("https://u:p@host:8443/o/r.git"));
        assertEquals("https://host/o/r@v1", RepoInfo.stripUserInfo("https://host/o/r@v1"));
        assertEquals("git@host:o/r.git", RepoInfo.stripUserInfo("git@host:o/r.git"));
        assertEquals("ssh://host:22/o/r.git", RepoInfo.stripUserInfo("ssh://git@host:22/o/r.git"));
        assertEquals("https://[::1]:8443/o/r", RepoInfo.stripUserInfo("https://u:p@[::1]:8443/o/r"));
        // What is left of the authority must be a plain host[:port].
        assertNull(RepoInfo.stripUserInfo("https://u:p@host?x"));
        assertNull(RepoInfo.stripUserInfo("https://u:p@ho st/o/r"));
        assertNull(RepoInfo.stripUserInfo("https://u:p@host:80x/o/r"));
    }

    @Test
    void ambiguousUserInfoIsOmitted() throws Exception {
        // A token holding '/' without ':' cannot be told apart from a path: drop the URL.
        assertNull(RepoInfo.stripUserInfo("https://to/ken@host/o/r.git"));
        // '@' in the authority with nothing that looks like a host after it.
        assertNull(RepoInfo.stripUserInfo("https://tok@"));
        RepoInfo.Resolved url = RepoInfo.resolveRepoUrlWithSource(env("GIT_URL", "https://to/ken@host/o/r.git"), null);
        assertNull(url.getValue());
        assertEquals(RepoInfo.URL_OMITTED_NOTE, url.getNote());
        // Repo id falls back to the job name rules, and nothing of the URL is kept.
        RepoInfo.Resolved id = RepoInfo.resolveRepoIdWithSource(null, url, env("JOB_NAME", "job"));
        assertEquals("jenkins/job", id.getValue());
        assertNull(repoUrl(env("GIT_URL", "https://to/ken@host/o/r.git")));
    }

    @Test
    void repoUrlAndIdFromGitRemote() throws Exception {
        RepoInfo.GitProbe git = args -> "config".equals(args[0]) ? "https://user:ghp_xxx@github.com/o/r.git\n" : null;
        RepoInfo.Resolved url = RepoInfo.resolveRepoUrlWithSource(env(), git);
        assertEquals("https://github.com/o/r.git", url.getValue());
        assertEquals(RepoInfo.SOURCE_GIT_REMOTE, url.getSource());
        RepoInfo.Resolved id = RepoInfo.resolveRepoIdWithSource(null, url, env("JOB_NAME", "job"));
        assertEquals("o/r", id.getValue());
        assertEquals(RepoInfo.SOURCE_GIT_REMOTE, id.getSource());

        RepoInfo.GitProbe ssh = args -> "git@github.com:o/r.git";
        RepoInfo.Resolved sshUrl = RepoInfo.resolveRepoUrlWithSource(env(), ssh);
        assertEquals("git@github.com:o/r.git", sshUrl.getValue());
        assertEquals(
                "o/r", RepoInfo.resolveRepoIdWithSource(null, sshUrl, env()).getValue());

        // GIT_URL wins over the git remote; no git and no GIT_URL falls back to JOB_NAME.
        assertEquals(
                RepoInfo.SOURCE_GIT_URL,
                RepoInfo.resolveRepoUrlWithSource(env("GIT_URL", "https://github.com/a/b.git"), git)
                        .getSource());
        assertNull(RepoInfo.resolveRepoUrlWithSource(env(), args -> null));
        assertEquals(
                "jenkins/job",
                RepoInfo.resolveRepoIdWithSource(null, null, env("JOB_NAME", "job"))
                        .getValue());
    }

    @Test
    void branchRequiredByUploadModes() {
        assertTrue(RepoInfo.isBranchRequired("upload"));
        assertTrue(RepoInfo.isBranchRequired("no-code"));
        assertTrue(RepoInfo.isBranchRequired(null));
        assertFalse(RepoInfo.isBranchRequired("no-upload"));
        assertFalse(RepoInfo.isBranchRequired(" NO-UPLOAD "));
    }

    @Test
    void gitDetectionWithRealRepository(@TempDir File tmp) throws Exception {
        assumeTrue(GitTestRepo.gitAvailable(), "git is not installed");
        GitTestRepo origin = GitTestRepo.init(new File(tmp, "origin"), "main");
        origin.git("branch", "develop");

        // Branch checked out.
        GitTestRepo work = GitTestRepo.init(new File(tmp, "work"), "feature/y");
        RepoInfo.Resolved b = RepoInfo.resolveBranchWithSource(null, env(), work, null);
        assertEquals("feature/y", b.getValue());
        assertEquals(RepoInfo.SOURCE_GIT, b.getSource());
        assertNull(RepoInfo.resolveRepoUrlWithSource(env(), work));

        // Detached HEAD at a remote-tracking ref, like a Jenkins GitSCM checkout.
        File cloneDir = new File(tmp, "clone");
        GitTestRepo clone = GitTestRepo.init(cloneDir, "scratch");
        clone.git("remote", "add", "origin", origin.getDir().getAbsolutePath());
        clone.git("fetch", "-q", "origin");
        clone.git("checkout", "-q", "--detach", "origin/main");
        clone.git("branch", "-q", "-D", "scratch");
        RepoInfo.Resolved d = RepoInfo.resolveBranchWithSource(null, env(), clone, null);
        // origin/main and origin/develop point at the same commit: main is preferred and noted.
        assertEquals("main", d.getValue());
        assertTrue(d.getNote().contains("develop, main"));

        // Only one branch at HEAD: no note.
        clone.git("update-ref", "-d", "refs/remotes/origin/develop");
        RepoInfo.Resolved one = RepoInfo.resolveBranchWithSource(null, env(), clone, null);
        assertEquals("main", one.getValue());
        assertNull(one.getNote());

        // Remote URL with credentials: stripped, and the repo id derived from it.
        clone.git("remote", "set-url", "origin", "https://user:ghp_xxx@github.com/o/r.git");
        RepoInfo.Resolved url = RepoInfo.resolveRepoUrlWithSource(env(), clone);
        assertEquals("https://github.com/o/r.git", url.getValue());
        assertEquals("o/r", RepoInfo.resolveRepoIdWithSource(null, url, env()).getValue());

        // GIT_BRANCH set by GitSCM still wins over git metadata.
        assertEquals(
                "rel",
                RepoInfo.resolveBranchWithSource(null, env("GIT_BRANCH", "origin/rel"), clone, null)
                        .getValue());

        // Not a repository: nothing detected, no error.
        File plain = new File(tmp, "plain");
        assertTrue(plain.mkdirs());
        GitTestRepo notRepo = GitTestRepo.at(plain);
        assertNull(RepoInfo.resolveBranchWithSource(null, env(), notRepo, null));
        assertNull(RepoInfo.resolveRepoUrlWithSource(env(), notRepo));
    }

    @Test
    void plainJobGetsJenkinsPrefix() {
        RepoInfo.Resolved r = repoIdWithSource(null, env("JOB_NAME", "codescan-noupload"));
        assertEquals("jenkins/codescan-noupload", r.getValue());
        assertEquals(RepoInfo.SOURCE_JOB_NAME, r.getSource());
        assertTrue(RepoInfo.isValidRepoId(r.getValue()));
    }

    @Test
    void folderJobUsedAsIs() {
        assertEquals("team/app", RepoInfo.repoIdFromJobName("team/app", null));
        assertEquals("team/app/main", RepoInfo.repoIdFromJobName(" team/app/main ", null));
        assertEquals("team/app", RepoInfo.repoIdFromJobName("/team//app/", null));
    }

    @Test
    void multibranchDropsBranchSegment() {
        // Encoded branch name, as Jenkins names multibranch jobs.
        assertEquals("team/app", RepoInfo.repoIdFromJobName("team/app/feature%2Fx", "feature/x"));
        assertEquals("team/app", RepoInfo.repoIdFromJobName("team/app/main", "main"));
        // Top-level multibranch project: only the project name remains.
        assertEquals("jenkins/app", RepoInfo.repoIdFromJobName("app/main", "main"));
        assertEquals("jenkins/app", RepoInfo.repoIdFromJobName("app/PR-12", "PR-12"));
        // BRANCH_NAME not matching the last segment: keep everything, decoded.
        assertEquals("team/app/feature/x", RepoInfo.repoIdFromJobName("team/app/feature%2Fx", "other"));
        assertEquals("team/app/feature/x", RepoInfo.repoIdFromJobName("team/app/feature%2Fx", null));
        // Stable across branches.
        assertEquals(
                RepoInfo.repoIdFromJobName("team/app/main", "main"),
                RepoInfo.repoIdFromJobName("team/app/release%2F1.2", "release/1.2"));
        RepoInfo.Resolved r =
                repoIdWithSource(null, env("JOB_NAME", "team/app/feature%2Fx", "BRANCH_NAME", "feature/x"));
        assertEquals("team/app", r.getValue());
    }

    @Test
    void sanitizesSpacesAndOddCharacters() {
        assertEquals("jenkins/My-Job", RepoInfo.repoIdFromJobName("My Job", null));
        assertEquals("My-Folder/my-job", RepoInfo.repoIdFromJobName("My Folder/my job", null));
        assertEquals("jenkins/a-b-c.d_e", RepoInfo.repoIdFromJobName("a@b#c.d_e", null));
        assertEquals("jenkins/a-b", RepoInfo.repoIdFromJobName("a%20b", null));
        assertEquals("jenkins/a-b", RepoInfo.repoIdFromJobName("a+b", null));
        assertNull(RepoInfo.repoIdFromJobName("  ", null));
        assertNull(RepoInfo.repoIdFromJobName(null, null));
    }

    @Test
    void validatesRepoIdFormat() {
        assertTrue(RepoInfo.isValidRepoId("my-org/my-repo"));
        assertTrue(RepoInfo.isValidRepoId("group/sub/repo"));
        assertFalse(RepoInfo.isValidRepoId("codescan-noupload"));
        assertFalse(RepoInfo.isValidRepoId("/repo"));
        assertFalse(RepoInfo.isValidRepoId("org/"));
        assertFalse(RepoInfo.isValidRepoId("org//repo"));
        assertFalse(RepoInfo.isValidRepoId("my org/repo"));
        assertFalse(RepoInfo.isValidRepoId(""));
        assertFalse(RepoInfo.isValidRepoId(null));
    }

    @Test
    void invalidUserRepoIdIsReturnedForValidation() {
        // An explicit value is never rewritten; the step validates and aborts.
        RepoInfo.Resolved r =
                repoIdWithSource("codescan-noupload", env("GIT_URL", "https://github.com/owner/repo.git"));
        assertEquals("codescan-noupload", r.getValue());
        assertEquals(RepoInfo.SOURCE_PARAMETER, r.getSource());
        assertFalse(RepoInfo.isValidRepoId(r.getValue()));
    }
}
