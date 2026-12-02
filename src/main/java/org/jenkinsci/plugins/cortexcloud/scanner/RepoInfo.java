package org.jenkinsci.plugins.cortexcloud.scanner;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Derives {@code --repo-id}, {@code --branch} and {@code --repo-url} for a code
 * scan from the build environment and the git metadata of the scanned
 * directory when the user does not set them.
 *
 * <ul>
 *   <li>repo url: {@code GIT_URL}, else {@code remote.origin.url} of the scanned
 *       directory. User-info (credentials) is always stripped.</li>
 *   <li>repo id: the path after the host in the repo url without {@code .git}
 *       (e.g. {@code owner/repo}, or {@code group/sub/repo} for nested groups)
 *       when it has at least two segments, else derived from {@code JOB_NAME}
 *       (see {@link #repoIdFromJobName(String, String)}). cortexcli requires
 *       {@code owner/repo} format.</li>
 *   <li>branch: for a pull request from a fork ({@code CHANGE_FORK} set),
 *       {@code BRANCH_NAME} ({@code PR-<n>}); for another multibranch pull request
 *       ({@code CHANGE_ID} set), {@code CHANGE_BRANCH} (the PR source branch, since
 *       {@code BRANCH_NAME} is {@code PR-<n>}); else {@code BRANCH_NAME}, else {@code GIT_BRANCH} without a leading
 *       {@code <remote>/} or {@code refs/heads/}, else the checked-out branch of
 *       the scanned directory (for a detached HEAD, the branch whose tip is
 *       HEAD), else none.</li>
 * </ul>
 *
 * Free of Jenkins APIs: git is reached through {@link GitProbe} so it can be
 * unit-tested with a plain map and a local process.
 */
public final class RepoInfo {

    public static final String ENV_GIT_URL = "GIT_URL";
    public static final String ENV_GIT_BRANCH = "GIT_BRANCH";
    public static final String ENV_BRANCH_NAME = "BRANCH_NAME";
    public static final String ENV_JOB_NAME = "JOB_NAME";
    public static final String ENV_CHANGE_ID = "CHANGE_ID";
    public static final String ENV_CHANGE_BRANCH = "CHANGE_BRANCH";
    public static final String ENV_CHANGE_FORK = "CHANGE_FORK";

    private RepoInfo() {
        // utility
    }

    /** Source labels for {@link Resolved#getSource()}. */
    public static final String SOURCE_PARAMETER = "repoId parameter";

    public static final String SOURCE_GIT_URL = "GIT_URL";
    public static final String SOURCE_GIT_REMOTE = "git remote";
    public static final String SOURCE_JOB_NAME = "JOB_NAME";

    public static final String SOURCE_BRANCH_PARAMETER = "branch parameter";
    public static final String SOURCE_BRANCH_NAME = ENV_BRANCH_NAME;
    public static final String SOURCE_CHANGE_BRANCH = ENV_CHANGE_BRANCH;
    public static final String SOURCE_GIT_BRANCH = ENV_GIT_BRANCH;
    public static final String SOURCE_GIT = "git";

    public static final String INVALID_REPO_ID_MESSAGE = "repoId must be in owner/repo format, e.g. my-org/my-repo";

    public static final String BRANCH_REQUIRED_MESSAGE =
            "Could not determine the branch to scan. Set Branch on the step"
                    + " (Pipeline: branch: 'main'), or run the scan inside a git checkout.";

    private static final String DEFAULT_REMOTE = "origin";
    private static final String REFS_HEADS = "refs/heads/";
    private static final String REFS_REMOTES = "refs/remotes/";

    /**
     * Runs {@code git -C <scan dir> <args>} and returns its trimmed stdout, or
     * {@code null} when git is missing, the directory is not a repository, the
     * command fails or times out.
     */
    @FunctionalInterface
    public interface GitProbe {
        @CheckForNull
        String run(String... args) throws InterruptedException;

        /** @return true when git refused the directory (dubious ownership / safe.directory). */
        default boolean isRefused() {
            return false;
        }

        /** @return the directory git runs in, for messages; null when unknown. */
        @CheckForNull
        default String getDirectory() {
            return null;
        }
    }

    /** @return true when git's stderr says the repository is not trusted (safe.directory). */
    public static boolean isSafeDirectoryRefusal(String stderr) {
        return stderr != null && (stderr.contains("dubious ownership") || stderr.contains("safe.directory"));
    }

    /** Log line for a repository git refused to read. */
    public static String safeDirectoryMessage(String dir) {
        return "git refused to read " + dir + " (dubious ownership). Run 'git config --global --add safe.directory "
                + dir + "' on the agent, or set repoId and branch on the step.";
    }

    /** Log line for a repo id that fell back to the job name in an upload mode. */
    public static String repoNotDetectedMessage(String repoId) {
        return "Repository not detected; results will be uploaded as " + repoId
                + ". Set repoId on the step to change this.";
    }

    /** A resolved value, where it came from, and an optional note for the build log. */
    public static final class Resolved {
        private final String value;
        private final String source;
        private final String note;
        private final List<String> candidates;

        Resolved(String value, String source) {
            this(value, source, null);
        }

        Resolved(String value, String source, String note) {
            this(value, source, note, null);
        }

        Resolved(String value, String source, String note, List<String> candidates) {
            this.value = value;
            this.source = source;
            this.note = note;
            this.candidates = candidates == null ? List.of() : List.copyOf(candidates);
        }

        /** @return the branches that point at a detached HEAD when none was picked (else empty). */
        public List<String> getCandidates() {
            return candidates;
        }

        public String getValue() {
            return value;
        }

        public String getSource() {
            return source;
        }

        /** @return extra information worth logging (e.g. which of several branches was picked), or null. */
        @CheckForNull
        public String getNote() {
            return note;
        }
    }

    /**
     * Resolves the repo id: explicit value (returned as-is, trimmed; validate it
     * with {@link #isValidRepoId(String)}), else the path of the resolved repo url
     * when it is {@code owner/repo}-shaped, else derived from {@code JOB_NAME}.
     *
     * @param repoUrl the result of {@link #resolveRepoUrlWithSource(Map, GitProbe)}, may be null
     * @return the resolved value and its source, or {@code null} when nothing is available
     */
    public static Resolved resolveRepoIdWithSource(String explicit, Resolved repoUrl, Map<String, String> env) {
        if (Util.fixEmptyAndTrim(explicit) != null) {
            return new Resolved(explicit.trim(), SOURCE_PARAMETER);
        }
        if (repoUrl != null && repoUrl.getValue() != null) {
            String fromUrl = repoIdFromGitUrl(repoUrl.getValue());
            if (isValidRepoId(fromUrl)) {
                return new Resolved(fromUrl, repoUrl.getSource());
            }
        }
        String fromJob = repoIdFromJobName(get(env, ENV_JOB_NAME), get(env, ENV_BRANCH_NAME));
        return fromJob == null ? null : new Resolved(fromJob, SOURCE_JOB_NAME);
    }

    /**
     * @return true when {@code id} is {@code owner/repo}-shaped: at least one
     *         {@code /}, no empty segments, no leading/trailing {@code /}, no whitespace
     */
    public static boolean isValidRepoId(String id) {
        if (Util.fixEmptyAndTrim(id) == null) {
            return false;
        }
        String s = id.trim();
        if (!s.contains("/") || s.startsWith("/") || s.endsWith("/") || s.contains("//")) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Derives an {@code owner/repo}-shaped id from {@code JOB_NAME}.
     * <ol>
     *   <li>Multibranch: when {@code branchName} is set and the job name ends with
     *       {@code /<branch>} (raw or URL-encoded, e.g. {@code feature%2Fx}), that
     *       last segment is dropped so the id is stable across branches.</li>
     *   <li>URL-decode, spaces to {@code -}, any char outside
     *       {@code [A-Za-z0-9._/-]} to {@code -}, collapse {@code //}, trim {@code /}.</li>
     *   <li>Contains {@code /} (folder job): used as-is. Else {@code jenkins/<name>}.</li>
     * </ol>
     *
     * @return the derived id, or {@code null} when the job name is blank
     */
    public static String repoIdFromJobName(String jobName, String branchName) {
        if (Util.fixEmptyAndTrim(jobName) == null) {
            return null;
        }
        String job = jobName.trim();
        if (Util.fixEmptyAndTrim(branchName) != null) {
            String b = branchName.trim();
            for (String suffix : new String[] {"/" + urlEncode(b), "/" + b}) {
                if (job.length() > suffix.length() && job.endsWith(suffix)) {
                    job = job.substring(0, job.length() - suffix.length());
                    break;
                }
            }
        }
        String s = sanitize(urlDecode(job));
        if (s.isEmpty()) {
            return null;
        }
        return s.contains("/") ? s : "jenkins/" + s;
    }

    static String sanitize(String in) {
        StringBuilder sb = new StringBuilder(in.length());
        for (int i = 0; i < in.length(); i++) {
            char c = in.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.'
                    || c == '_'
                    || c == '/'
                    || c == '-';
            sb.append(ok ? c : '-');
        }
        String s = sb.toString().replaceAll("/{2,}", "/");
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String urlDecode(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        try {
            // Keep '+' literal: Jenkins job names do not use form encoding.
            return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    private static String urlEncode(String s) {
        // Jenkins multibranch encodes '/' as %2F; spaces as %20.
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Resolves the branch: explicit value, else {@code BRANCH_NAME}
     * ({@code PR-<n>}) when {@code CHANGE_FORK} is set (a pull request from a
     * fork, whose branch name may clash with a branch of the repository), else
     * {@code CHANGE_BRANCH} when {@code CHANGE_ID} is set (multibranch pull
     * request builds, where {@code BRANCH_NAME} is {@code PR-<n>}), else
     * {@code BRANCH_NAME}, else
     * {@code GIT_BRANCH} (remote and {@code refs/heads/} prefixes removed), else
     * git metadata of the scanned directory through {@code git}:
     * <ol>
     *   <li>{@code symbolic-ref --short -q HEAD} (a branch is checked out);</li>
     *   <li>for a detached HEAD, the local and remote-tracking branches whose tip
     *       is HEAD (symbolic {@code <remote>/HEAD} refs ignored). One distinct
     *       name is used as-is; with several, {@code main}, then {@code master},
     *       else the first in sorted order, with a note saying which was picked.</li>
     * </ol>
     *
     * <p>When the upload mode needs a branch ({@link #isBranchRequired(String)})
     * and a detached HEAD matches several branches, none is guessed: the result
     * has a null value and {@link Resolved#getCandidates()} lists them.</p>
     *
     * @param git runs git in the scan directory; null skips git detection
     * @param uploadMode the step's upload mode; null keeps the pick-and-log behavior
     * @return the branch and its source, or {@code null} when it cannot be determined
     */
    public static Resolved resolveBranchWithSource(
            String explicit, Map<String, String> env, GitProbe git, String uploadMode) throws InterruptedException {
        if (Util.fixEmptyAndTrim(explicit) != null
                || changeBranch(env) != null
                || Util.fixEmptyAndTrim(get(env, ENV_BRANCH_NAME)) != null) {
            return branchFromParameterOrEnv(explicit, env, null);
        }
        if (Util.fixEmptyAndTrim(get(env, ENV_GIT_BRANCH)) != null) {
            Resolved r = branchFromParameterOrEnv(null, env, gitRemotes(git));
            if (r != null) {
                return r;
            }
        }
        return branchFromGit(git, uploadMode != null && isBranchRequired(uploadMode));
    }

    private static Resolved branchFromParameterOrEnv(String explicit, Map<String, String> env, List<String> remotes) {
        if (Util.fixEmptyAndTrim(explicit) != null) {
            return new Resolved(explicit.trim(), SOURCE_BRANCH_PARAMETER);
        }
        String bn0 = get(env, ENV_BRANCH_NAME);
        if (Util.fixEmptyAndTrim(get(env, ENV_CHANGE_FORK)) != null && Util.fixEmptyAndTrim(bn0) != null) {
            // The fork's branch name may clash with a branch of the repository; PR-<n> does not.
            String pr = bn0.trim();
            return new Resolved(pr, SOURCE_BRANCH_NAME, "Fork pull request: using branch " + pr);
        }
        String cb = changeBranch(env);
        if (cb != null) {
            return new Resolved(cb, SOURCE_CHANGE_BRANCH);
        }
        String bn = get(env, ENV_BRANCH_NAME);
        if (Util.fixEmptyAndTrim(bn) != null) {
            return new Resolved(bn.trim(), SOURCE_BRANCH_NAME);
        }
        String gb = get(env, ENV_GIT_BRANCH);
        if (Util.fixEmptyAndTrim(gb) != null) {
            String b = stripBranchPrefix(gb.trim(), remotes);
            if (!b.isEmpty()) {
                return new Resolved(b, SOURCE_GIT_BRANCH);
            }
        }
        return null;
    }

    /** @return the trimmed {@code CHANGE_BRANCH} of a pull request build ({@code CHANGE_ID} set), else null. */
    private static String changeBranch(Map<String, String> env) {
        if (Util.fixEmptyAndTrim(get(env, ENV_CHANGE_ID)) == null) {
            return null;
        }
        String cb = get(env, ENV_CHANGE_BRANCH);
        return Util.fixEmptyAndTrim(cb);
    }

    /**
     * @param noGuess when several branches point at a detached HEAD, return a
     *                result without a value that lists them instead of picking one
     */
    static Resolved branchFromGit(GitProbe git, boolean noGuess) throws InterruptedException {
        if (git == null) {
            return null;
        }
        String head = firstLine(git.run("symbolic-ref", "--short", "-q", "HEAD"));
        if (Util.fixEmptyAndTrim(head) != null) {
            return new Resolved(head.trim(), SOURCE_GIT);
        }
        // Full ref names keep "refs/heads/x" and "refs/remotes/<remote>/x" unambiguous.
        String refs =
                git.run("for-each-ref", "--points-at", "HEAD", "--format=%(refname)", "refs/remotes", "refs/heads");
        if (Util.fixEmptyAndTrim(refs) == null) {
            return null;
        }
        List<String> remotes = gitRemotes(git);
        Set<String> names = new TreeSet<>();
        for (String line : refs.split("\\R")) {
            String name = branchFromRef(line.trim(), remotes);
            if (name != null) {
                names.add(name);
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        if (names.size() == 1) {
            return new Resolved(names.iterator().next(), SOURCE_GIT);
        }
        if (noGuess) {
            // BRANCH_NAME and GIT_BRANCH were already used when set, so nothing tells them apart.
            return new Resolved(null, SOURCE_GIT, null, new ArrayList<>(names));
        }
        String picked = names.contains("main")
                ? "main"
                : names.contains("master") ? "master" : names.iterator().next();
        return new Resolved(
                picked,
                SOURCE_GIT,
                "HEAD is detached and matches several branches (" + String.join(", ", names) + "); using " + picked);
    }

    /**
     * Turns a full ref from {@code for-each-ref} into a branch name:
     * {@code refs/heads/x} to {@code x}, {@code refs/remotes/<remote>/x} to
     * {@code x}. Symbolic {@code HEAD} refs and anything else return null.
     */
    static String branchFromRef(String ref, List<String> remotes) {
        String name;
        if (ref.startsWith(REFS_HEADS)) {
            name = ref.substring(REFS_HEADS.length());
        } else if (ref.startsWith(REFS_REMOTES)) {
            String rest = ref.substring(REFS_REMOTES.length());
            String remote = matchRemote(rest, remotes);
            if (remote == null) {
                int slash = rest.indexOf('/');
                if (slash <= 0) {
                    return null;
                }
                remote = rest.substring(0, slash);
            }
            name = rest.substring(remote.length() + 1);
        } else {
            return null;
        }
        if (name.isEmpty() || "HEAD".equals(name)) {
            return null;
        }
        return name;
    }

    /**
     * Removes {@code refs/heads/}, {@code refs/remotes/}, and a leading remote
     * name ({@code origin/}, or any configured remote) from a {@code GIT_BRANCH} value.
     */
    static String stripBranchPrefix(String branch, List<String> remotes) {
        String b = branch;
        if (b.startsWith(REFS_HEADS)) {
            return b.substring(REFS_HEADS.length());
        }
        if (b.startsWith(REFS_REMOTES)) {
            b = b.substring(REFS_REMOTES.length());
        }
        String remote = matchRemote(b, remotes);
        if (remote != null) {
            return b.substring(remote.length() + 1);
        }
        return b;
    }

    /** @return the longest remote name (always including origin) that prefixes {@code ref} as {@code <remote>/}. */
    private static String matchRemote(String ref, List<String> remotes) {
        String best = null;
        List<String> all = new ArrayList<>();
        all.add(DEFAULT_REMOTE);
        if (remotes != null) {
            all.addAll(remotes);
        }
        for (String r : all) {
            if (!r.isEmpty()
                    && ref.length() > r.length() + 1
                    && ref.startsWith(r + "/")
                    && (best == null || r.length() > best.length())) {
                best = r;
            }
        }
        return best;
    }

    /** @return the names printed by {@code git remote}, or an empty list. */
    private static List<String> gitRemotes(GitProbe git) throws InterruptedException {
        List<String> out = new ArrayList<>();
        if (git == null) {
            return out;
        }
        String s = git.run("remote");
        if (Util.fixEmptyAndTrim(s) == null) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String line : s.split("\\R")) {
            if (!line.isBlank()) {
                seen.add(line.trim());
            }
        }
        out.addAll(seen);
        return out;
    }

    /**
     * Resolves the repository URL: {@code GIT_URL}, else
     * {@code git config --get remote.origin.url} in the scanned directory. Any
     * user-info (for example {@code user:token@}), query and fragment are removed
     * before the value is returned, so it is safe to log and send.
     *
     * <p>When the URL is set but its user-info cannot be removed with confidence
     * (see {@link #stripUserInfo(String)}), the result has a {@code null} value
     * and the note {@link #URL_OMITTED_NOTE}: the URL is neither logged nor sent,
     * and the repo id falls back to the {@code JOB_NAME} rules.</p>
     *
     * @param git runs git in the scan directory; null skips git detection
     * @return the sanitized URL and its source, or null
     */
    public static Resolved resolveRepoUrlWithSource(Map<String, String> env, GitProbe git) throws InterruptedException {
        String raw = get(env, ENV_GIT_URL);
        String source = SOURCE_GIT_URL;
        if (Util.fixEmptyAndTrim(raw) == null) {
            if (git == null) {
                return null;
            }
            raw = firstLine(git.run("config", "--get", "remote." + DEFAULT_REMOTE + ".url"));
            source = SOURCE_GIT_REMOTE;
            if (Util.fixEmptyAndTrim(raw) == null) {
                return null;
            }
        }
        String clean = stripUserInfo(raw.trim());
        if (clean == null) {
            return new Resolved(null, source, URL_OMITTED_NOTE);
        }
        return new Resolved(clean, source);
    }

    /**
     * @return true when cortexcli needs {@code --branch} for this upload mode.
     *         Observed with cortexcli v0.101.0: {@code upload} and {@code no-code}
     *         exit 2 with "Input `branch` is missing"; {@code no-upload} does not.
     */
    public static boolean isBranchRequired(String uploadMode) {
        return Util.fixEmptyAndTrim(uploadMode) == null || !"no-upload".equalsIgnoreCase(uploadMode.trim());
    }

    private static String firstLine(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        int nl = t.indexOf('\n');
        return nl < 0 ? t : t.substring(0, nl).trim();
    }

    /**
     * Extracts the repository path from a git remote URL.
     * Handles {@code https://host[:port]/owner/repo(.git)},
     * {@code ssh://git@host[:port]/owner/repo(.git)},
     * {@code git@host:owner/repo(.git)} and nested groups.
     *
     * @return {@code owner/repo} (full path after host), or null if unparseable
     */
    public static String repoIdFromGitUrl(String url) {
        if (Util.fixEmptyAndTrim(url) == null) {
            return null;
        }
        String u = url.trim();
        String path;
        int scheme = u.indexOf("://");
        if (scheme >= 0) {
            String rest = u.substring(scheme + 3);
            int slash = rest.indexOf('/');
            if (slash < 0) {
                return null;
            }
            path = rest.substring(slash + 1);
        } else {
            // scp-like: [user@]host:path
            int colon = u.indexOf(':');
            if (colon < 0) {
                return null;
            }
            path = u.substring(colon + 1);
        }
        int q = indexOfAny(path, '?', '#');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.endsWith(".git")) {
            path = path.substring(0, path.length() - 4);
        }
        if (path.startsWith("~")) {
            // ssh://host/~user/repo -> user/repo
            path = path.substring(1);
        }
        return path.isEmpty() ? null : path;
    }

    /** Log line used when a repository URL is dropped because its user-info could not be removed safely. */
    public static final String URL_OMITTED_NOTE = "repository URL omitted (could not be sanitized)";

    private static final Pattern URL_SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*://)(.*)$", Pattern.DOTALL);

    /** host[:port] (name, IPv4 or bracketed IPv6) with a numeric port. */
    private static final Pattern HOST_PORT =
            Pattern.compile("^(?:[A-Za-z0-9._~%-]+|\\[[0-9A-Fa-f:.]+\\])(?::[0-9]*)?$");

    /**
     * Removes user-info ({@code user[:password]@}) from a URL with a scheme
     * ({@code https://user:token@host/...} to {@code https://host/...}), the way
     * git splits it.
     *
     * <p>The authority is everything after {@code scheme://} up to the first
     * {@code /} (the whole rest when there is none). When it holds an {@code @},
     * the user-info is everything up to the last {@code @} in it, so a password
     * may contain {@code ?}, {@code #} or {@code @}
     * ({@code https://u:a#b@host/o/r.git} becomes {@code https://host/o/r.git}).
     * An {@code @} in the path ({@code https://host/o/r@v1}) is kept.</p>
     *
     * <p>{@code ssh://git@host/...} is treated like any other user-info and
     * becomes {@code ssh://host/...}; the git user name is not needed by the
     * tenant. scp-like {@code git@host:path} has no secret and is returned
     * unchanged, apart from the query and fragment.</p>
     *
     * <p>The query and fragment are removed too ({@code https://host/o/r.git?token=x}
     * becomes {@code https://host/o/r.git}): a repository URL does not need them,
     * and they can carry a token.</p>
     *
     * @return the URL without user-info, query or fragment, or {@code null} when it cannot be
     *         sanitized with confidence: what is left of the authority is not a
     *         plain {@code host[:port]} (for example {@code https://u:a/b@host},
     *         where the password holds a {@code /}), or the first path segment
     *         holds an {@code @} ({@code https://to/ken@host/o}). Callers must
     *         then neither log nor send the URL.
     */
    @CheckForNull
    public static String stripUserInfo(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = URL_SCHEME.matcher(url);
        if (!m.matches()) {
            return dropQueryAndFragment(url);
        }
        String scheme = m.group(1);
        String rest = m.group(2);
        if (rest.indexOf('@') < 0) {
            return dropQueryAndFragment(url);
        }
        int authEnd = rest.indexOf('/');
        if (authEnd < 0) {
            authEnd = rest.length();
        }
        String authority = rest.substring(0, authEnd);
        String tail = rest.substring(authEnd);
        String host = authority.substring(authority.lastIndexOf('@') + 1);
        if (!HOST_PORT.matcher(host).matches()) {
            return null;
        }
        if (host.length() == authority.length()) {
            // No user-info. An '@' in the first path segment may be the end of a token holding '/'.
            int segEnd = tail.indexOf('/', 1);
            String firstSegment = segEnd < 0 ? tail : tail.substring(0, segEnd);
            int q = indexOfAny(firstSegment, '?', '#');
            if (q >= 0) {
                firstSegment = firstSegment.substring(0, q);
            }
            return firstSegment.indexOf('@') >= 0 ? null : dropQueryAndFragment(url);
        }
        return scheme + host + dropQueryAndFragment(tail);
    }

    /** @return {@code s} up to its first {@code ?} or {@code #}. Only called after the user-info is gone. */
    private static String dropQueryAndFragment(String s) {
        int q = indexOfAny(s, '?', '#');
        return q < 0 ? s : s.substring(0, q);
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a);
        int j = s.indexOf(b);
        if (i < 0) {
            return j;
        }
        if (j < 0) {
            return i;
        }
        return Math.min(i, j);
    }

    private static String get(Map<String, String> env, String key) {
        return env == null ? null : env.get(key);
    }
}
