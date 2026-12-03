package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.FilePath;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.jenkinsci.plugins.cortexcloud.publisher.CodeScanReport;
import org.jenkinsci.plugins.cortexcloud.shared.CodeCategory;
import org.jenkinsci.plugins.cortexcloud.shared.CodeFinding;
import org.jenkinsci.plugins.cortexcloud.shared.CodeScanResult;
import org.jenkinsci.plugins.cortexcloud.shared.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Agent-side parsing, the per-category cap, and serializability of the model. */
class LargeReportTest {

    @TempDir
    File tmp;

    /** IaC block with {@code n} HIGH findings, each with a long description and a code block. */
    private static String iacReport(int n) {
        StringBuilder desc = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            desc.append('d');
        }
        StringBuilder sb = new StringBuilder("[{\"check_type\":\"terraform\",\"results\":{\"failed_checks\":[");
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"check_id\":\"CKV_")
                    .append(i)
                    .append("\",\"check_name\":\"c")
                    .append(i)
                    .append("\",\"severity\":\"HIGH\",\"file_path\":\"/main.tf\",\"description\":\"")
                    .append(desc)
                    .append("\",\"code_block\":[[1,\"resource x {\"]]}");
        }
        sb.append("]},\"summary\":{\"failed\":").append(n).append("},\"url\":\"https://t.example/s\"}]");
        return sb.toString();
    }

    @Test
    void capsStoredFindingsButKeepsExactCounts() throws Exception {
        int n = CodeScanResult.MAX_FINDINGS_PER_CATEGORY + 250;
        CodeScanResult r = CodeScanOutputParser.parse(iacReport(n), null);
        assertEquals(n, r.getTotal());
        assertEquals(n, r.count(CodeCategory.IAC));
        assertEquals(n, r.countBySeverity(Severity.HIGH));
        assertEquals(n, r.countAtOrAbove(Severity.HIGH));
        assertEquals(CodeScanResult.MAX_FINDINGS_PER_CATEGORY, r.getFindings().size());
        // Gating uses exact counts.
        assertTrue(CodeScanOutcome.evaluate(0, "", null, ReportData.ok(r), Severity.NONE)
                .breachMessage(Severity.HIGH, "o/r")
                .contains(n + " finding(s)"));

        CodeFinding f = r.getFindings().get(0);
        assertTrue(f.getDescription().length() <= CodeScanOutputParser.MAX_DESCRIPTION_LENGTH);
        assertTrue(f.getDescription().endsWith("..."));

        CodeScanReport report = new CodeScanReport(1, "/ws", "o/r", null, "upload", "HIGH", 0, false, r, null);
        assertTrue(report.isTruncated());
        CodeScanReport.Tab tab = report.getTabs().get(0);
        assertTrue(tab.isTruncated());
        assertEquals(n, tab.getCount());
        assertEquals(CodeScanResult.MAX_FINDINGS_PER_CATEGORY, tab.getShownCount());
        assertEquals(n, report.getTotal());
    }

    @Test
    void smallReportIsNotTruncated() throws Exception {
        CodeScanResult r = CodeScanOutputParser.parse(CodeScanOutputParserTest.fixture("code-scan-upload.json"), null);
        CodeScanReport report = new CodeScanReport(1, "/ws", "o/r", null, "upload", "NONE", 0, true, r, null);
        assertFalse(report.isTruncated());
        assertEquals(11, report.getTotal());
    }

    @Test
    void parsesOnAgentViaCallable() throws Exception {
        File f = new File(tmp, "report.json");
        Files.write(f.toPath(), iacReport(3).getBytes(StandardCharsets.UTF_8));
        ReportData d = new FilePath(f).act(new CodeScanner.ParseReportCallable(null));
        assertEquals(ReportData.Status.OK, d.getStatus());
        assertEquals(3, d.getResult().getTotal());

        ReportData missing = new FilePath(new File(tmp, "nope.json")).act(new CodeScanner.ParseReportCallable(null));
        assertEquals(ReportData.Status.MISSING, missing.getStatus());

        File dirInsteadOfFile = new File(tmp, "dir.json");
        assertTrue(dirInsteadOfFile.mkdirs());
        assertEquals(
                ReportData.Status.MISSING,
                new FilePath(dirInsteadOfFile)
                        .act(new CodeScanner.ParseReportCallable(null))
                        .getStatus());

        File latin1 = new File(tmp, "latin1.json");
        Files.write(latin1.toPath(), new byte[] {'[', '{', (byte) 0xE9});
        ReportData invalidUtf8 = new FilePath(latin1).act(new CodeScanner.ParseReportCallable(null));
        assertEquals(ReportData.Status.INVALID, invalidUtf8.getStatus());

        File bad = new File(tmp, "bad.json");
        Files.write(bad.toPath(), "{{{".getBytes(StandardCharsets.UTF_8));
        assertEquals(
                ReportData.Status.INVALID,
                new FilePath(bad).act(new CodeScanner.ParseReportCallable(null)).getStatus());
    }

    @Test
    void modelIsSerializable() throws Exception {
        ReportData d = ReportData.fromJson(CodeScanOutputParserTest.fixture("code-scan-upload.json"), "x");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(d);
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            ReportData back = (ReportData) ois.readObject();
            assertEquals(11, back.getResult().getTotal());
            assertEquals(1, back.getResult().countBySeverity(Severity.CRITICAL));
        }
    }
}
