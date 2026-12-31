/*
 * Pure-JVM unit tests for AppCatalog.isSafeUriScheme(String).
 *
 * The method is the prompt-injection guard for model-supplied URIs: it only
 * accepts a syntactically valid scheme (RFC 3986: ALPHA *( ALPHA / DIGIT / "+"
 * / "-" / "." )) that is not in the privileged-scheme blocklist, case-insensitively,
 * after trimming surrounding whitespace. Only the scheme is inspected; colons
 * appearing later in path/query do not participate.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

public class AppCatalogUriSchemeTest {

    @TestHarness.Test
    public void testAllowedStandardSchemes() {
        String[] allowed = {
                "https://example.com",
                "http://example.com",
                "http://example.com/path?q=1#frag",
                "https://example.com:8443/path",
                "https://example.com/a/b:c?next=javascript:alert(1)",
                "mailto:user@example.com",
                "geo:0,0?q=restaurant",
                "market://details?id=com.example.app",
        };
        for (String uri : allowed) {
            checkTrue("allowed: " + uri, AppCatalog.isSafeUriScheme(uri));
        }
    }

    @TestHarness.Test
    public void testAllowedCustomSchemesAndSchemeGrammar() {
        String[] allowed = {
                "weixin://dl/scan",
                "myapp+ext-1.2://host/path",
                "a://b",                              // single-letter scheme
                "x1+2-3.4://host",                    // digits and + - . after first char
                "h2://x",
                "sms2:123",                           // syntax-valid; only exact "sms" is blocked
                "https:",                             // scheme-only validation, empty path
                "custom://open?url=file:///etc/passwd", // only the leading scheme is checked
        };
        for (String uri : allowed) {
            checkTrue("allowed: " + uri, AppCatalog.isSafeUriScheme(uri));
        }
    }

    @TestHarness.Test
    public void testAllowedUppercaseAndSurroundingWhitespace() {
        checkTrue("uppercase HTTPS", AppCatalog.isSafeUriScheme("HTTPS://EXAMPLE.COM/Path"));
        checkTrue("mixed case Http", AppCatalog.isSafeUriScheme("HtTp://example.com"));
        checkTrue("mixed case custom scheme", AppCatalog.isSafeUriScheme("WeiXin://dl/scan"));
        checkTrue("leading spaces", AppCatalog.isSafeUriScheme("   https://example.com"));
        checkTrue("trailing spaces", AppCatalog.isSafeUriScheme("https://example.com   "));
        checkTrue("surrounding whitespace", AppCatalog.isSafeUriScheme("\t https://example.com \n"));
    }

    @TestHarness.Test
    public void testBlockedSchemes() {
        String[] blocked = {
                "javascript:alert(1)",
                "file:///etc/passwd",
                "content://com.example.provider/secret",
                "intent:#Intent;action=android.intent.action.VIEW;end",
                "tel:12345",
                "sms:12345",
                "smsto:12345",
                "mms:12345",
                "mmsto:12345",
                "voicemail:123",
                "android-app://com.example.app",
                "package:com.example.app",
                "data:text/html,<script>alert(1)</script>",
        };
        for (String uri : blocked) {
            checkFalse("blocked: " + uri, AppCatalog.isSafeUriScheme(uri));
        }
    }

    @TestHarness.Test
    public void testEveryBlockedSchemeEvenWithoutPayload() {
        String[] blockedSchemes = {
                "file", "content", "intent", "javascript", "data",
                "tel", "sms", "smsto", "mms", "mmsto",
                "voicemail", "android-app", "package",
        };
        for (String scheme : blockedSchemes) {
            checkFalse("blocked bare scheme: " + scheme + ":",
                    AppCatalog.isSafeUriScheme(scheme + ":"));
            checkFalse("blocked scheme + payload: " + scheme + ":x",
                    AppCatalog.isSafeUriScheme(scheme + ":x"));
        }
    }

    @TestHarness.Test
    public void testBlockedSchemesUppercaseAndWhitespace() {
        String[] blocked = {
                "JavaScript:alert(1)",
                "JAVASCRIPT:alert(1)",
                "  javascript:alert(1)",
                "JaVaScRiPt:alert(1)",
                "File:///etc/passwd",
                "FILE:///data/data/x",
                "Content://provider/x",
                "INTENT:#Intent;end",
                "Tel:123",
                "TEL:123",
                "SMS:123",
                "  sms:123  ",
                "Smsto:123",
                "MMS:123",
                "MMSTO:123",
                "Voicemail:123",
                "ANDROID-APP://com.example",
                "Package:com.example",
                "Data:text/html,x",
        };
        for (String uri : blocked) {
            checkFalse("blocked (case/space): " + uri, AppCatalog.isSafeUriScheme(uri));
        }
    }

    @TestHarness.Test
    public void testNullAndEmpty() {
        checkFalse("null", AppCatalog.isSafeUriScheme(null));
        checkFalse("empty", AppCatalog.isSafeUriScheme(""));
        checkFalse("spaces only", AppCatalog.isSafeUriScheme("   "));
        checkFalse("tabs and newlines only", AppCatalog.isSafeUriScheme("\t\n\r "));
    }

    @TestHarness.Test
    public void testMalformedSchemes() {
        String[] malformed = {
                "example.com",              // no colon at all
                "www.example.com/path",
                "https//example.com",
                ":no-scheme",               // colon first
                "://example.com",
                "1http://example.com",      // digit first
                "9:payload",
                "-http://example.com",      // + - . are only valid after the first char
                "+http://example.com",
                ".http://example.com",
                "ht tp://example.com",      // space inside scheme
                "http ://example.com",      // space before colon
                "http\ts://example.com",    // tab inside scheme
                "ht_tp://example.com",      // underscore not allowed in scheme
                "ht/tp://example.com",      // slash not allowed in scheme
                "ht?tp://example.com",      // '?' not allowed in scheme
                "http\u00e9://example.com", // non-ASCII char not allowed in scheme
                "javascript :alert(1)",     // malformed scheme (also blocked)
        };
        for (String uri : malformed) {
            checkFalse("malformed: " + uri, AppCatalog.isSafeUriScheme(uri));
        }
    }

    @TestHarness.Test
    public void testColonsInPathOrQueryDoNotChangeScheme() {
        checkTrue("colon in path", AppCatalog.isSafeUriScheme("https://example.com/a/b:c"));
        checkTrue("colon in query", AppCatalog.isSafeUriScheme("https://example.com/search?q=a:b"));
        checkTrue("blocked-looking query parameter",
                AppCatalog.isSafeUriScheme("https://example.com/?next=javascript:alert(1)"));
        checkTrue("blocked-looking path segment",
                AppCatalog.isSafeUriScheme("https://example.com/redirect/file:///etc/passwd"));
        checkTrue("multiple colons after scheme",
                AppCatalog.isSafeUriScheme("mailto:a:b@example.com?subject=x:y"));
        checkTrue("port colon",
                AppCatalog.isSafeUriScheme("http://example.com:8080/x"));
        checkTrue("scheme only still valid",
                AppCatalog.isSafeUriScheme("https:"));
        checkFalse("blocked scheme with colon in query",
                AppCatalog.isSafeUriScheme("javascript://example.com/?x=1"));
    }
}
