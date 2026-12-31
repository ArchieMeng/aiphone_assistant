/*
 * Pure-JVM unit tests for PrivilegedBackendSelector (WP2 Step 2.2).
 *
 * Covers the System -> Shizuku -> Root precedence in auto mode, strict handling
 * of explicit modes, the Shizuku-to-Root fallback rule, mode normalization and
 * display names. No Android classes are loaded.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

import com.android.aiphoneassistant.PrivilegedBackendSelector.Kind;

public class PrivilegedBackendSelectorTest {

    @TestHarness.Test
    public void testAutoPrecedence() {
        checkEquals("system wins when privileged",
                Kind.SYSTEM, PrivilegedBackendSelector.select(
                        "auto", true, true, true));
        checkEquals("shizuku beats root",
                Kind.SHIZUKU, PrivilegedBackendSelector.select(
                        "auto", false, true, true));
        checkEquals("root when only root",
                Kind.ROOT, PrivilegedBackendSelector.select(
                        "auto", false, false, true));
        checkEquals("unavailable when nothing",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.select(
                        "auto", false, false, false));
        checkEquals("system even without alternatives",
                Kind.SYSTEM, PrivilegedBackendSelector.select(
                        "auto", true, false, false));
    }

    @TestHarness.Test
    public void testExplicitModesAreStrict() {
        checkEquals("system available",
                Kind.SYSTEM, PrivilegedBackendSelector.select(
                        "system", true, false, false));
        checkEquals("system unavailable despite shizuku/root",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.select(
                        "system", false, true, true));
        checkEquals("shizuku available",
                Kind.SHIZUKU, PrivilegedBackendSelector.select(
                        "shizuku", true, true, false));
        checkEquals("shizuku unavailable despite root",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.select(
                        "shizuku", false, false, true));
        checkEquals("root available",
                Kind.ROOT, PrivilegedBackendSelector.select(
                        "root", true, true, true));
        checkEquals("root unavailable without su",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.select(
                        "root", false, true, false));
    }

    @TestHarness.Test
    public void testFallbackFromShizuku() {
        checkEquals("auto falls back to root when available",
                Kind.ROOT, PrivilegedBackendSelector.fallbackFromShizuku("auto", true));
        checkEquals("auto has no fallback without root",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.fallbackFromShizuku("auto", false));
        checkEquals("explicit shizuku mode never falls back to root",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.fallbackFromShizuku(
                        "shizuku", true));
        checkEquals("explicit system mode never falls back to root",
                Kind.UNAVAILABLE, PrivilegedBackendSelector.fallbackFromShizuku(
                        "system", true));
    }

    @TestHarness.Test
    public void testNormalizeMode() {
        checkEquals("null -> auto", "auto",
                PrivilegedBackendSelector.normalizeMode(null));
        checkEquals("blank -> auto", "auto",
                PrivilegedBackendSelector.normalizeMode("   "));
        checkEquals("unknown -> auto", "auto",
                PrivilegedBackendSelector.normalizeMode("bogus"));
        checkEquals("case/space system", "system",
                PrivilegedBackendSelector.normalizeMode("  SYSTEM "));
        checkEquals("shizuku", "shizuku",
                PrivilegedBackendSelector.normalizeMode("Shizuku"));
        checkEquals("root", "root",
                PrivilegedBackendSelector.normalizeMode("ROOT"));
        checkEquals("auto", "auto",
                PrivilegedBackendSelector.normalizeMode("Auto"));
        checkEquals("unknown used by select degrades to auto",
                Kind.SYSTEM, PrivilegedBackendSelector.select(
                        "nonsense", true, true, false));
        checkEquals("unknown used by select degrades to auto (shizuku)",
                Kind.SHIZUKU, PrivilegedBackendSelector.select(
                        "nonsense", false, true, false));
    }

    @TestHarness.Test
    public void testDisplayNames() {
        checkEquals("system", "System",
                PrivilegedBackendSelector.displayName(Kind.SYSTEM));
        checkEquals("shizuku", "Shizuku",
                PrivilegedBackendSelector.displayName(Kind.SHIZUKU));
        checkEquals("root", "Root",
                PrivilegedBackendSelector.displayName(Kind.ROOT));
        checkEquals("unavailable", "Unavailable",
                PrivilegedBackendSelector.displayName(Kind.UNAVAILABLE));
        checkEquals("null", "Unavailable",
                PrivilegedBackendSelector.displayName(null));
    }

    @TestHarness.Test
    public void testModeConstantsMatchNormalizedValues() {
        checkTrue("auto constant",
                "auto".equals(PrivilegedBackendSelector.MODE_AUTO));
        checkTrue("system constant",
                "system".equals(PrivilegedBackendSelector.MODE_SYSTEM));
        checkTrue("shizuku constant",
                "shizuku".equals(PrivilegedBackendSelector.MODE_SHIZUKU));
        checkTrue("root constant",
                "root".equals(PrivilegedBackendSelector.MODE_ROOT));
    }
}
