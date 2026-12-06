package org.jenkinsci.plugins.cortexcloud.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.cortexcloud.publisher.ImageScanReport;
import org.junit.jupiter.api.Test;

/** Only http(s) URLs may become anchor hrefs, for image and code scan results alike. */
class SafeUrlTest {

    @Test
    void allowsHttpAndHttps() {
        assertEquals(
                "https://nvd.nist.gov/vuln/detail/CVE-1",
                SafeUrl.httpOrNull(" https://nvd.nist.gov/vuln/detail/CVE-1 "));
        assertEquals("HTTP://x.example/a", SafeUrl.httpOrNull("HTTP://x.example/a"));
    }

    @Test
    void rejectsOtherSchemesAndJunk() {
        assertNull(SafeUrl.httpOrNull("javascript:alert(1)"));
        assertNull(SafeUrl.httpOrNull(" JavaScript:alert(1)"));
        assertNull(SafeUrl.httpOrNull("data:text/html,<script>alert(1)</script>"));
        assertNull(SafeUrl.httpOrNull("vbscript:x"));
        assertNull(SafeUrl.httpOrNull("//evil.example"));
        assertNull(SafeUrl.httpOrNull("/relative"));
        assertNull(SafeUrl.httpOrNull("https://"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\njavascript:x"));
        assertNull(SafeUrl.httpOrNull(null));
        // Unicode line/paragraph separators, NBSP, zero-width and bidi characters.
        assertNull(SafeUrl.httpOrNull("https://a.example/\u2028javascript:x"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\u2029x"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\u00a0x"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\u200bx"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\u202ex"));
        assertNull(SafeUrl.httpOrNull("https://a.example/\u0085x"));
        assertEquals("", SafeUrl.httpOrEmpty("javascript:alert(1)"));
        assertFalse(SafeUrl.isHttp(""));
    }

    @Test
    void emptyUserInfoIsAValidHttpsUrl() {
        // https://@evil is an https URL to host "evil" with empty user info. It is
        // allowed; Jelly escapes it when rendered (FakeCliEndToEndTest.codeFindingHtmlIsEscaped).
        assertEquals("https://@evil", SafeUrl.httpOrNull("https://@evil"));
        assertEquals("https://@evil.example/x", SafeUrl.httpOrNull("https://@evil.example/x"));
    }

    @Test
    void vulnerabilityLinksAreFiltered() {
        Vulnerability bad = new Vulnerability().cve("CVE-1").link("javascript:alert(1)");
        assertFalse(bad.getValidCve());
        assertEquals("", bad.getSafeLink());

        Vulnerability good = new Vulnerability().cve("CVE-2").link("https://nvd.nist.gov/vuln/detail/CVE-2");
        assertTrue(good.getValidCve());
        assertEquals("https://nvd.nist.gov/vuln/detail/CVE-2", good.getSafeLink());
    }

    @Test
    void imageConsoleUrlIsFiltered() {
        CortexScanResult evil = new CortexScanResult(new CortexScanResult.Result[0], "javascript:alert(1)");
        assertEquals("", new ImageScanReport("img", 0, true, evil).getConsoleUrl());
        CortexScanResult ok = new CortexScanResult(new CortexScanResult.Result[0], "https://tenant.example/scan/1");
        assertEquals("https://tenant.example/scan/1", new ImageScanReport("img", 0, true, ok).getConsoleUrl());
        assertEquals("", new ImageScanReport("img", 0, true, null).getConsoleUrl());
    }

    @Test
    void codeFindingGuidelineIsFiltered() {
        assertFalse(CodeFinding.create().guideline("javascript:x").isGuidelineLink());
        assertEquals("", CodeFinding.create().guideline("javascript:x").getGuidelineUrl());
        assertEquals(
                "https://docs.example/g",
                CodeFinding.create().guideline(" https://docs.example/g").getGuidelineUrl());
    }
}
