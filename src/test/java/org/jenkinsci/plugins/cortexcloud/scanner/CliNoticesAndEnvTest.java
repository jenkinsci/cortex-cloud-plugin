package org.jenkinsci.plugins.cortexcloud.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.EnvVars;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CLI notice detection (SCA skipped), step env propagation, timeout message. */
class CliNoticesAndEnvTest {

    @Test
    void detectsScaNodeNotice() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-sca-node-notice-stdout.txt");
        assertTrue(CliNotices.isScaSkippedForNode(out));
        List<String> lines = CliNotices.noticeLines(out);
        assertTrue(lines.contains("The SCA scanner requires Node.js (version 22 or newer)"));
        assertTrue(lines.contains(
                "IaC (Helm) scan skipped. The IAC scanner - Helm framework requires " + "Helm v3/v4 to be installed."));
        // Scanner descriptions are not notices.
        for (String l : lines) {
            assertFalse(l.contains("Detect hardcoded credentials"));
        }
    }

    @Test
    void noScaNoticeInRealUploadOutput() throws Exception {
        String out = CodeScanOutputParserTest.fixture("code-scan-cli-stdout.txt");
        assertFalse(CliNotices.isScaSkippedForNode(out));
        // The real Helm notice is still surfaced, de-duplicated (output repeated).
        List<String> lines = CliNotices.noticeLines(out + out);
        int helm = 0;
        for (String l : lines) {
            if (l.startsWith("IaC (Helm) scan skipped")) {
                helm++;
            }
        }
        assertEquals(1, helm);
        assertFalse(CliNotices.isScaSkippedForNode(null));
        assertTrue(CliNotices.noticeLines(null).isEmpty());
    }

    @Test
    void stripsAnsiAndLeadingSymbols() {
        assertEquals("WARNING: x", CliNotices.clean("\u001B[33m\u26A0\uFE0F  WARNING: x\u001B[0m"));
        assertEquals("[ERROR] y", CliNotices.clean("  [ERROR] y"));
    }

    @Test
    void stepEnvOverridesRunEnvIncludingPath() {
        EnvVars run = new EnvVars();
        run.put("PATH", "/usr/bin:/bin");
        run.put("JOB_NAME", "job");
        EnvVars step = new EnvVars();
        // What nodejs(...) / tool / withEnv(["PATH+NODE=..."]) contribute.
        step.put("PATH+NODE", "/opt/node22/bin");
        step.put("FOO", "bar");

        EnvVars merged = Scanner.mergeEnv(run, step);
        assertTrue(merged.get("PATH").startsWith("/opt/node22/bin"));
        assertTrue(merged.get("PATH").contains("/usr/bin"));
        assertEquals("bar", merged.get("FOO"));
        assertEquals("job", merged.get("JOB_NAME"));

        assertEquals("/usr/bin:/bin", Scanner.mergeEnv(run, null).get("PATH"));
    }

    @Test
    void onlyCortexAndCasVariablesAreDropped() {
        EnvVars env = new EnvVars();
        env.put("CORTEX_CODE_SEVERITY", "critical");
        env.put("cas_source", "x");
        env.put("CORTEX_API_KEY_ID", "7");
        env.put("HTTPS_PROXY", "http://p:3128");
        env.put("http_proxy", "http://p:3128");
        env.put("ALL_PROXY", "socks5://p");
        env.put("no_proxy", "localhost");
        env.put("SSL_CERT_FILE", "/ca.pem");
        env.put("SSL_CERT_DIR", "/certs");
        assertEquals(List.of("cas_source", "CORTEX_CODE_SEVERITY"), CodeScanner.removeScanOverrides(env));
        assertEquals("", env.get("CORTEX_CODE_SEVERITY"));
        assertEquals("", env.get("CAS_SOURCE"));
        assertEquals("7", env.get("CORTEX_API_KEY_ID"));
        assertEquals("http://p:3128", env.get("HTTPS_PROXY"));
        assertEquals("http://p:3128", env.get("HTTP_PROXY"));
        assertEquals("socks5://p", env.get("ALL_PROXY"));
        assertEquals("localhost", env.get("NO_PROXY"));
        assertEquals("/ca.pem", env.get("SSL_CERT_FILE"));
        assertEquals("/certs", env.get("SSL_CERT_DIR"));
        // Proxy and CA variables that are not set are not added either.
        EnvVars none = new EnvVars();
        assertTrue(CodeScanner.removeScanOverrides(none).isEmpty());
        assertTrue(none.isEmpty());
    }

    @Test
    void interruptDuringCleanupIsKept() {
        boolean[] failed = {false};
        try {
            CodeScanner.runClearingInterrupt(
                    () -> {
                        throw new InterruptedException("aborted during delete");
                    },
                    () -> failed[0] = true);
            assertTrue(failed[0]);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptBeforeCleanupIsClearedForTheActionAndRestored() {
        boolean[] ranUninterrupted = {false};
        Thread.currentThread().interrupt();
        try {
            CodeScanner.runClearingInterrupt(
                    () -> ranUninterrupted[0] = !Thread.currentThread().isInterrupted(), () -> {});
            assertTrue(ranUninterrupted[0]);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void cleanupWithoutInterruptLeavesFlagClear() {
        boolean[] failed = {false};
        CodeScanner.runClearingInterrupt(
                () -> {
                    throw new java.io.IOException("busy");
                },
                () -> failed[0] = true);
        assertTrue(failed[0]);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void timeoutMessage() {
        assertEquals("Cortex CLI timed out after 16 minutes", CodeScanner.timeoutMessage(960));
        assertEquals("Cortex CLI timed out after 1 minute", CodeScanner.timeoutMessage(20));
    }
}
