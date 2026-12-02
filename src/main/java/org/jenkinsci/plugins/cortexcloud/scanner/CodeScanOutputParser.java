package org.jenkinsci.plugins.cortexcloud.scanner;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.CortexConstants;

/**
 * Parser for the {@code cortexcli code scan --output json --output-file-path f}
 * report file and for its stdout error block.
 *
 * <p>Report shape (CLI v0.101.0, verified on a live tenant):</p>
 * <ul>
 *   <li>Findings: a top-level <b>array</b> of blocks
 *       {@code {check_type, results:{failed_checks[], skipped_checks[]}, summary, url}}.</li>
 *   <li>Clean scan: a single summary <b>object</b> ({@code {"failed":0,...}}).</li>
 *   <li>{@code url} is the console link in upload mode, {@code null} otherwise.</li>
 * </ul>
 *
 * <p>Errors go to stdout as
 * {@code <SCAN_ERROR_START>{"errorCategory":..,"message":..}<SCAN_ERROR_END>}.</p>
 */
public final class CodeScanOutputParser {

    private CodeScanOutputParser() {
        // utility
    }

    /** Thrown when the report file cannot be parsed. */
    public static class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        public ParseException(String message, Throwable cause) {
            super(message, cause);
        }

        public ParseException(String message) {
            super(message);
        }
    }

    /**
     * Parses the JSON report.
     *
     * @param json         report file contents
     * @param scanDirName  basename of the scanned directory, used to normalize
     *                     secrets paths (may be {@code null})
     * @throws ParseException when the content is blank or not a recognised shape
     */
    public static CodeScanResult parse(String json, String scanDirName) throws ParseException {
        if (json == null || json.isBlank()) {
            throw new ParseException("code scan report is empty");
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(json.trim());
        } catch (JsonParseException e) {
            throw new ParseException("code scan report is not valid JSON: " + e.getMessage(), e);
        }

        if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            if (obj.has("check_type") || obj.has("results")) {
                // Tolerate a single block not wrapped in an array.
                JsonArray arr = new JsonArray();
                arr.add(obj);
                return parseBlocks(arr, scanDirName);
            }
            if (obj.has("failed") || obj.has("resource_count")) {
                // Summary-only object. Clean only when nothing failed; failures
                // without listed findings mean the counts are unknown.
                int failed = intVal(obj, "failed");
                return failed > 0 ? CodeScanResult.unlisted(failed) : CodeScanResult.empty();
            }
            throw new ParseException("code scan report has an unrecognized JSON object shape");
        }
        if (root.isJsonArray()) {
            return parseBlocks(root.getAsJsonArray(), scanDirName);
        }
        throw new ParseException("code scan report is not a JSON array or object");
    }

    private static CodeScanResult parseBlocks(JsonArray blocks, String scanDirName) {
        List<CodeFinding> findings = new ArrayList<>();
        String url = null;
        int summaryFailed = 0;
        // Blocks that report failures but list none: their category's counts are unknown.
        int[] unlisted = new int[CodeCategory.values().length];
        for (JsonElement b : blocks) {
            if (!b.isJsonObject()) {
                continue;
            }
            JsonObject block = b.getAsJsonObject();
            String checkType = str(block, "check_type");
            String blockUrl = str(block, "url");
            if (url == null && blockUrl != null && !blockUrl.isEmpty()) {
                url = blockUrl;
            }
            JsonObject summary = obj(block, "summary");
            int blockFailed = summary == null ? 0 : intVal(summary, "failed");
            summaryFailed += Math.max(0, blockFailed);
            JsonObject results = obj(block, "results");
            JsonArray failed = results == null ? null : arr(results, "failed_checks");
            int listed = 0;
            if (failed != null) {
                for (JsonElement f : failed) {
                    if (f.isJsonObject()) {
                        findings.add(toFinding(f.getAsJsonObject(), checkType, scanDirName));
                        listed++;
                    }
                }
            }
            if (listed == 0 && blockFailed > 0) {
                unlisted[CodeCategory.from(checkType, null).ordinal()] += blockFailed;
            }
        }
        if (findings.isEmpty() && summaryFailed > 0) {
            return CodeScanResult.unlisted(summaryFailed);
        }
        CodeScanResult result = new CodeScanResult(findings, url, CodeScanResult.MAX_FINDINGS_PER_CATEGORY);
        for (CodeCategory c : CodeCategory.values()) {
            result.markUnlisted(c, unlisted[c.ordinal()]);
        }
        return result;
    }

    /** @return the integer value of {@code key}, or 0 when absent or not a number. */
    private static int intVal(JsonObject o, String key) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return 0;
        }
        try {
            return el.getAsInt();
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static CodeFinding toFinding(JsonObject f, String checkType, String scanDirName) {
        CodeCategory category = CodeCategory.from(checkType, str(f, "detection_method"));
        JsonObject vd = obj(f, "vulnerability_details");

        String checkName = str(f, "check_name");
        String title = checkName;
        if (category == CodeCategory.LICENSE) {
            // check_name is just the rule ID for licenses; short_description is the title.
            String sd = str(f, "short_description");
            if (sd != null && !sd.isEmpty()) {
                title = sd;
            }
        }
        if (title == null || title.isEmpty()) {
            title = str(f, "short_description");
        }

        Integer[] lines = lineRange(f);

        CodeFinding out = CodeFinding.create()
                .category(category)
                .checkType(checkType)
                .checkId(str(f, "check_id"))
                .title(title)
                .severity(str(f, "severity"))
                .guideline(str(f, "guideline"))
                .filePath(normalizePath(str(f, "file_path"), scanDirName))
                .lines(lines[0], lines[1])
                // For secrets, cortexcli puts the repository asset id here (the same value for every
                // secret in a scan). It says nothing about the finding, so it is not kept.
                .resource(category == CodeCategory.SECRETS ? null : str(f, "resource"))
                .description(cap(str(f, "description"), MAX_DESCRIPTION_LENGTH))
                .commitHash(str(f, "commit_last_hash"))
                .commitAuthor(str(f, "commit_last_author"));

        if (vd != null) {
            out.packageName(str(vd, "package_name")).packageVersion(str(vd, "package_version"));
            if (category == CodeCategory.SCA) {
                String fixed = str(vd, "lowest_fixed_version");
                if (fixed == null || fixed.isEmpty()) {
                    fixed = str(vd, "root_package_fix_version");
                }
                String cvss = str(vd, "cvss");
                if (cvss == null || cvss.isEmpty()) {
                    cvss = str(f, "security_severity");
                }
                out.cve(str(vd, "id"))
                        .fixedIn(fixed)
                        .cvss(cvss)
                        .kev(bool(vd, "is_kev").orElse(null));
            } else if (category == CodeCategory.LICENSE) {
                String lic = str(vd, "license");
                out.license(lic == null || lic.isEmpty() ? str(vd, "id") : lic);
            }
        }
        return out.truncateFields(CodeScanResult.MAX_FIELD_LENGTH);
    }

    /**
     * Normalizes {@code file_path} for display. The CLI is inconsistent: IaC uses
     * {@code /terraform/main.tf}, SCA {@code package.json}, secrets
     * {@code /sample/app/config.py} (prefixed with the scanned directory's name).
     * Strips a leading {@code /}, then a leading {@code <scanDirName>/}.
     */
    public static String normalizePath(String path, String scanDirName) {
        if (path == null) {
            return "";
        }
        String p = path.trim().replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (scanDirName != null && !scanDirName.isEmpty() && !".".equals(scanDirName)) {
            String prefix = scanDirName + "/";
            if (p.startsWith(prefix) && p.length() > prefix.length()) {
                p = p.substring(prefix.length());
            }
        }
        return p;
    }

    /**
     * Extracts the {@code message} (prefixed by {@code errorCategory}) from a
     * {@code <SCAN_ERROR_START>...<SCAN_ERROR_END>} block in stdout.
     *
     * @return the error text, or {@code null} when no error block is present
     */
    public static String parseError(String stdout) {
        if (stdout == null) {
            return null;
        }
        int s = stdout.indexOf(CortexConstants.SCAN_ERROR_START);
        if (s < 0) {
            return null;
        }
        int from = s + CortexConstants.SCAN_ERROR_START.length();
        int e = stdout.indexOf(CortexConstants.SCAN_ERROR_END, from);
        String body = (e < 0 ? stdout.substring(from) : stdout.substring(from, e)).trim();
        try {
            JsonElement el = JsonParser.parseString(body);
            if (el.isJsonObject()) {
                String msg = str(el.getAsJsonObject(), "message");
                String cat = str(el.getAsJsonObject(), "errorCategory");
                if (msg != null && !msg.isEmpty()) {
                    return cat == null || cat.isEmpty() ? msg : cat + ": " + msg;
                }
            }
        } catch (JsonParseException ignored) {
            // fall through to the raw body
        }
        return body.isEmpty() ? "unknown error" : body;
    }

    /** Max stored length of a finding description (code blocks are never stored). */
    static final int MAX_DESCRIPTION_LENGTH = 500;

    static String cap(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max - 3).trim() + "...";
    }

    /** Max length of an extracted CLI error message. */
    static final int MAX_ERROR_LENGTH = 300;

    private static final String ERROR_MARKER = "an error occurred:";

    /**
     * Best error reason from CLI output, in priority order:
     * <ol>
     *   <li>{@code SCAN_ERROR} block message ({@link #parseError(String)});</li>
     *   <li>text after {@code "an error occurred:"} on the last line that has it
     *       (the scanner's JSON log line from logger.go, e.g.
     *       {@code Invalid repo-id format: ...}), JSON-unescaped, traceback removed;</li>
     *   <li>the last plain {@code ERROR: <msg>} line (e.g. {@code ERROR: scan timed out after 1s});</li>
     *   <li>the exception line of the last Python {@code Traceback (most recent call last):}
     *       block (e.g. {@code ImportError: ... GLIBC_2.36' not found ...}), see
     *       {@link #pythonCrashLine(String[])};</li>
     *   <li>the last line containing {@code [ERROR]} or a JSON error level;</li>
     *   <li>{@code null} (caller uses a generic message).</li>
     * </ol>
     * The generic {@code "ERROR: exit code N"}, {@code "ERROR: exit status N"} and
     * {@code "ERROR: process exited with error: exit status N"} lines carry no
     * reason and are skipped.
     */
    public static String extractErrorMessage(String output) {
        if (output == null || output.isEmpty()) {
            return null;
        }
        String block = parseError(output);
        if (block != null) {
            return truncate(block);
        }
        String[] lines = stripAnsi(output).split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String msg = afterErrorMarker(lines[i]);
            if (msg != null) {
                return truncate(msg);
            }
        }
        for (int i = lines.length - 1; i >= 0; i--) {
            String msg = plainErrorLine(lines[i]);
            if (msg != null) {
                return truncate(msg);
            }
        }
        String crash = pythonCrashLine(lines);
        if (crash != null) {
            return truncate(crash);
        }
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i];
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (line.contains("[ERROR]") || lower.matches(".*\"(level|severity)\"\\s*:\\s*\"error\".*")) {
                String msg = cleanErrorLine(line);
                if (msg != null) {
                    return truncate(msg);
                }
            }
        }
        return null;
    }

    private static final String TRACEBACK = "Traceback (most recent call last):";

    private static final java.util.regex.Pattern EXCEPTION_LINE =
            java.util.regex.Pattern.compile("^[A-Za-z_][\\w.]*(Error|Exception|Exit|Interrupt|Warning)\\b.*");

    /**
     * Exception line of the last Python traceback in the output, or null.
     *
     * <p>The CLI forwards the scanner's stderr as JSON log lines whose
     * {@code message} fields are fragments of the original text (cortexcli
     * v0.101.0 splits {@code "ImportError: "} and the rest of the line into two
     * records), so the messages are joined back into one text first. Plain
     * (non-JSON) lines are kept as they are.</p>
     */
    static String pythonCrashLine(String[] lines) {
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            String msg = jsonMessage(line);
            if (msg != null) {
                text.append(msg);
            } else {
                if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') {
                    text.append('\n');
                }
                text.append(line).append('\n');
            }
        }
        String all = text.toString();
        int tb = all.lastIndexOf(TRACEBACK);
        if (tb < 0) {
            return null;
        }
        String[] tail = all.substring(tb + TRACEBACK.length()).split("\\r?\\n");
        for (int i = tail.length - 1; i >= 0; i--) {
            String t = tail[i];
            if (t.isEmpty() || Character.isWhitespace(t.charAt(0))) {
                continue;
            }
            t = t.trim();
            if (EXCEPTION_LINE.matcher(t).matches()) {
                return t.replaceAll("\\s+", " ");
            }
        }
        return null;
    }

    private static final java.util.regex.Pattern PLAIN_ERROR = java.util.regex.Pattern.compile("^\\s*ERROR:\\s*(.+)$");

    /** Generic exit lines printed by the CLI wrapper; they carry no reason. */
    private static final java.util.regex.Pattern GENERIC_EXIT = java.util.regex.Pattern.compile(
            "(?i)^(exit code \\d+|(process exited with error:\\s*)?exit status \\d+)\\.?$");

    /** @return the text of a plain {@code ERROR: <msg>} line, or null (generic exit lines included). */
    static String plainErrorLine(String line) {
        java.util.regex.Matcher m = PLAIN_ERROR.matcher(line);
        if (!m.matches()) {
            return null;
        }
        String msg = m.group(1).trim();
        if (msg.isEmpty() || GENERIC_EXIT.matcher(msg).matches()) {
            return null;
        }
        return stripTraceback(msg).isEmpty() ? null : stripTraceback(msg);
    }

    /**
     * Error reason from stdout, falling back to stderr.
     *
     * @return the reason, or null when neither stream has one
     */
    public static String extractErrorMessage(String stdout, String stderr) {
        String reason = extractErrorMessage(stdout);
        return reason != null ? reason : extractErrorMessage(stderr);
    }

    private static String afterErrorMarker(String line) {
        int idx = line.indexOf(ERROR_MARKER);
        if (idx < 0) {
            return null;
        }
        // Prefer the JSON "message" field so escapes are decoded properly.
        String text = jsonMessage(line);
        if (text != null && text.contains(ERROR_MARKER)) {
            text = text.substring(text.lastIndexOf(ERROR_MARKER) + ERROR_MARKER.length());
        } else {
            text = unescapeJson(cutJsonTail(line.substring(idx + ERROR_MARKER.length())));
        }
        String out = stripTraceback(text);
        return out.isEmpty() ? null : out;
    }

    private static String cleanErrorLine(String line) {
        String text = jsonMessage(line);
        if (text == null) {
            text = line;
        }
        text = text.replace("[ERROR]", " ");
        // Drop a leading ISO timestamp left by the Python logger.
        text = text.trim().replaceFirst("^\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z?\\s*", "");
        String out = stripTraceback(text);
        return out.isEmpty() ? null : out;
    }

    /** @return the {@code message} field when the line is a JSON object, else null. */
    private static String jsonMessage(String line) {
        String t = line.trim();
        int start = t.indexOf('{');
        if (start < 0 || !t.endsWith("}")) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(t.substring(start));
            if (el.isJsonObject()) {
                return str(el.getAsJsonObject(), "message");
            }
        } catch (JsonParseException | IllegalStateException ignored) {
            // not JSON
        }
        return null;
    }

    /** Cuts a raw JSON string value at its closing quote or an escaped newline. */
    private static String cutJsonTail(String s) {
        int end = s.length();
        for (String stop : new String[] {"\\n", "\",", "\", \"", "\"}"}) {
            int i = s.indexOf(stop);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        return s.substring(0, end);
    }

    private static String unescapeJson(String s) {
        return s.replace("\\\"", "\"").replace("\\t", " ").replace("\\/", "/").replace("\\\\", "\\");
    }

    /** Keeps the first line and drops Python traceback lines. */
    static String stripTraceback(String text) {
        String t = text;
        int nl = t.indexOf('\n');
        if (nl >= 0) {
            t = t.substring(0, nl);
        }
        for (String junk : new String[] {"Traceback (most recent call last)", "File \""}) {
            int i = t.indexOf(junk);
            if (i >= 0) {
                t = t.substring(0, i);
            }
        }
        t = t.replaceAll("\\s+", " ").trim();
        // Leftover JSON punctuation (quotes are already cut by cutJsonTail / JSON parsing).
        while (t.endsWith("}") || t.endsWith(",")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    static String truncate(String s) {
        String t = s.trim();
        return t.length() <= MAX_ERROR_LENGTH
                ? t
                : t.substring(0, MAX_ERROR_LENGTH - 3).trim() + "...";
    }

    private static String stripAnsi(String s) {
        return s.replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "");
    }

    /** @return the last path segment of {@code dir} ("." and blanks give null). */
    public static String baseName(String dir) {
        if (dir == null) {
            return null;
        }
        String d = dir.trim().replace('\\', '/');
        while (d.endsWith("/") && d.length() > 1) {
            d = d.substring(0, d.length() - 1);
        }
        int i = d.lastIndexOf('/');
        String b = i >= 0 ? d.substring(i + 1) : d;
        return b.isEmpty() || ".".equals(b) || "..".equals(b) ? null : b;
    }

    // ---- JSON helpers ----

    private static Integer[] lineRange(JsonObject f) {
        Integer[] out = new Integer[] {null, null};
        JsonArray r = arr(f, "file_line_range");
        if (r != null) {
            for (int i = 0; i < Math.min(2, r.size()); i++) {
                JsonElement el = r.get(i);
                if (el != null
                        && el.isJsonPrimitive()
                        && el.getAsJsonPrimitive().isNumber()) {
                    out[i] = el.getAsInt();
                }
            }
        }
        return out;
    }

    private static String str(JsonObject o, String key) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonPrimitive()) {
            return el.getAsString();
        }
        // Nested JSON (not expected in these fields): keep a bounded text form only.
        return CodeFinding.truncate(el.toString(), CodeScanResult.MAX_FIELD_LENGTH);
    }

    /** Empty when the key is missing or not a primitive, so callers can tell "unknown" from false. */
    private static Optional<Boolean> bool(JsonObject o, String key) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return Optional.empty();
        }
        if (el.getAsJsonPrimitive().isBoolean()) {
            return Optional.of(el.getAsBoolean());
        }
        return Optional.of(Boolean.valueOf(el.getAsString()));
    }

    private static JsonObject obj(JsonObject o, String key) {
        JsonElement el = o.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static JsonArray arr(JsonObject o, String key) {
        JsonElement el = o.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }
}
