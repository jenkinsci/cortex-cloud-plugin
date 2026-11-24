package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.Functions;
import hudson.Launcher;
import hudson.model.TaskListener;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.jenkinsci.plugins.cortexcloud.publisher.CodeScanReport;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Limits applied on the controller to data from the agent and to captured process output. */
class ControllerLimitsTest {

    @TempDir
    File tmp;

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static CodeFinding finding(CodeCategory c, String sev) {
        return CodeFinding.create().category(c).severity(sev).title("t");
    }

    private static void setField(Object o, String name, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, value);
    }

    private static Object getField(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    /** A result as a modified agent could send it: no cap applied, so everything is stored. */
    private static CodeScanResult uncapped(int n) {
        List<CodeFinding> all = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            all.add(finding(CodeCategory.IAC, "HIGH").description(repeat('d', 5000)));
        }
        return new CodeScanResult(all, "https://t.example/s");
    }

    @Test
    void reappliesFindingsCapAndFieldLength() {
        int n = CodeScanResult.MAX_FINDINGS_PER_CATEGORY + 5;
        CodeScanResult raw = uncapped(n);
        assertEquals(n, raw.getFindings().size());

        CodeScanResult r = ReportData.ok(raw).limited().getResult();
        assertEquals(CodeScanResult.MAX_FINDINGS_PER_CATEGORY, r.getFindings().size());
        assertEquals(n, r.getTotal());
        assertEquals(n, r.countBySeverity(Severity.HIGH));
        assertFalse(r.isCountsUnknown());
        String d = r.getFindings().get(0).getDescription();
        assertEquals(CodeScanResult.MAX_FIELD_LENGTH, d.length());
        assertTrue(d.endsWith("\u2026"));
        assertEquals("https://t.example/s", r.getConsoleUrl());
    }

    @Test
    void invalidTotalsMakeCountsUnknown() throws Exception {
        CodeScanResult wrongLength = uncapped(3);
        setField(wrongLength, "severityTotals", new int[] {1});
        CodeScanResult r = wrongLength.limited();
        assertTrue(r.isCountsUnknown());
        assertEquals("the finding totals in the report are not consistent", r.getCountsUnknownReason());
        // Gating on unknown counts fails closed.
        CodeScanOutcome o =
                CodeScanOutcome.evaluate(0, "", "", ReportData.ok(wrongLength).limited(), Severity.HIGH);
        assertTrue(o.isError());

        CodeScanResult missing = uncapped(2);
        setField(missing, "categoryTotals", null);
        assertTrue(missing.limited().isCountsUnknown());

        CodeScanResult tooLow = uncapped(4);
        setField(tooLow, "categoryTotals", new int[] {1, 0, 0, 0});
        setField(tooLow, "severityTotals", new int[] {0, 0, 0, 1, 0});
        assertTrue(tooLow.limited().isCountsUnknown());

        CodeScanResult negative = uncapped(1);
        setField(negative, "categoryTotals", new int[] {1, -1, 0, 0});
        assertTrue(negative.limited().isCountsUnknown());
    }

    @Test
    void errorMessageAndNoticesAreBounded() {
        ReportData bad = ReportData.invalid(repeat('e', 10_000)).limited();
        assertEquals(ReportData.MAX_ERROR_LENGTH, bad.getError().length());

        CodeScanReport report =
                new CodeScanReport(1, "/ws", "o/r", null, "upload", "NONE", 2, false, null, repeat('m', 10_000));
        assertEquals(CodeScanReport.MAX_MESSAGE_LENGTH, report.getErrorMessage().length());
        assertTrue(report.getErrorMessage().endsWith("\u2026"));

        List<String> notices = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            notices.add(repeat('n', 3000));
        }
        report.setNotices(notices);
        assertEquals(CodeScanReport.MAX_NOTICES, report.getNotices().size());
        assertEquals(
                CodeScanReport.MAX_MESSAGE_LENGTH, report.getNotices().get(0).length());
    }

    @Test
    void okWithoutResultIsInvalid() throws Exception {
        ReportData d = ReportData.ok(null);
        assertEquals(ReportData.Status.INVALID, d.limited().getStatus());
        setField(d, "status", null);
        assertEquals(ReportData.Status.MISSING, d.limited().getStatus());
    }

    @Test
    void parserBoundsNestedJsonAndFields() throws Exception {
        String nested = "{\"a\":\"" + repeat('x', 100_000) + "\"}";
        String json = "[{\"check_type\":\"terraform\",\"results\":{\"failed_checks\":[{\"check_id\":"
                + nested + ",\"check_name\":\"" + repeat('y', 5000) + "\",\"severity\":\"HIGH\"}]},"
                + "\"summary\":{\"failed\":1}}]";
        CodeFinding f = CodeScanOutputParser.parse(json, null).getFindings().get(0);
        assertEquals(CodeScanResult.MAX_FIELD_LENGTH, f.getCheckId().length());
        assertEquals(CodeScanResult.MAX_FIELD_LENGTH, f.getTitle().length());
    }

    @Test
    void truncateKeepsShortValues() {
        assertNull(CodeFinding.truncate(null, 5));
        assertEquals("abc", CodeFinding.truncate("abc", 3));
        assertEquals("ab\u2026", CodeFinding.truncate("abcd", 3));
        // Does not split a surrogate pair.
        assertEquals("a\u2026", CodeFinding.truncate("a\uD83D\uDE00bc", 3));
    }

    @Test
    void boundedStreamHeadAndTail() {
        byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
        BoundedOutputStream head = BoundedOutputStream.head(4);
        head.write(data, 0, data.length);
        head.write('X');
        assertEquals("0123", head.toUtf8());
        assertTrue(head.isTruncated());

        BoundedOutputStream tail = BoundedOutputStream.tail(4);
        tail.write(data, 0, 3);
        assertFalse(tail.isTruncated());
        assertEquals("012", tail.toUtf8());
        tail.write(data, 3, 7);
        assertEquals("6789", tail.toUtf8());
        tail.write('X');
        tail.write(data, 0, 2);
        assertEquals("9X01", tail.toUtf8());
        tail.write(data, 0, 10);
        assertEquals("6789", tail.toUtf8());
        assertTrue(tail.isTruncated());

        // Large input in small chunks keeps exactly the last bytes.
        BoundedOutputStream big = BoundedOutputStream.tail(10_000);
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            byte[] chunk = (i + ",").getBytes(StandardCharsets.UTF_8);
            big.write(chunk, 0, chunk.length);
            all.append(i).append(',');
        }
        assertEquals(all.substring(all.length() - 10_000), big.toUtf8());
        assertArrayEquals(new byte[0], BoundedOutputStream.tail(0).toByteArray());
    }

    /** Fake git that echoes its arguments, prints 200 KB on stdout and a refusal on stderr. */
    private File fakeGit(int exit) throws Exception {
        File git = new File(tmp, "git-" + System.nanoTime());
        String script = "#!/bin/sh\n"
                + "echo \"args: $*\"\n"
                + "i=0; while [ $i -lt 3200 ]; do echo 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx'; i=$((i+1)); done\n"
                + "i=0; while [ $i -lt 3200 ]; do echo 'fatal: detected dubious ownership in repository' >&2; i=$((i+1)); done\n"
                + "exit " + exit + "\n";
        Files.write(git.toPath(), script.getBytes(StandardCharsets.UTF_8));
        assertTrue(git.setExecutable(true));
        return git;
    }

    @Test
    void agentGitProbeBoundsOutputAndAddsSafeOptions() throws Exception {
        assumeFalse(Functions.isWindows(), "needs /bin/sh");
        FilePath dir = new FilePath(tmp);
        AgentGitProbe probe = new AgentGitProbe(new Launcher.LocalLauncher(TaskListener.NULL), dir, dir, new EnvVars())
                .withExecutable(fakeGit(0).getAbsolutePath());
        String out = probe.run("remote");
        assertTrue(out.startsWith(
                "args: -C " + tmp.getPath() + " -c safe.bareRepository=explicit -c core.fsmonitor=false remote"));
        assertTrue(out.length() <= AgentGitProbe.MAX_OUTPUT_BYTES);
        assertFalse(probe.isRefused());

        AgentGitProbe refused = new AgentGitProbe(
                        new Launcher.LocalLauncher(TaskListener.NULL), dir, dir, new EnvVars())
                .withExecutable(fakeGit(128).getAbsolutePath());
        assertNull(refused.run("remote"));
        assertTrue(refused.isRefused());
        String kept = (String) getField(refused, "refusedStderr");
        assertTrue(kept.length() <= AgentGitProbe.MAX_OUTPUT_BYTES);
        assertEquals(tmp.getPath(), refused.getDirectory());
    }
}
