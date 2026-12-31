/*
 * Pure-JVM unit tests for FrameChangeDetector's timing/gating logic.
 *
 * The detector's bitmap pipeline (Bitmap -> thumbnail) needs an Android runtime,
 * so production exposes package-private deterministic hooks that take an
 * int[] luminance thumbnail and an explicit timestamp:
 *   - shouldAnalyzeThumb(int[] thumb, long now)
 *   - notifyActionInjectedAt(long now)
 *   - isAwaitingSettleAt(long now)
 *
 * Tests use 100-pixel thumbnails so sum-of-absolute-differences maps to a mean
 * percentage as pct = sum / (100 * 255) * 100 = sum / 255. With this size:
 *   - noise floor STABLE_NOISE_FLOOR = 0.8%: sum 203 -> 0.796% (stable),
 *     sum 204 -> 0.8% (not stable)
 *   - significance SIGNIFICANT_CHANGE = 3.0% (>): sum 764 -> 2.996% (below),
 *     sum 765 -> 3.0000000000000004% (above, strict > check)
 *   - post-action floor POST_ACTION_CHANGE_FLOOR = 0.6% (>): sum 153 -> 0.6%
 *     (not above), sum 154 -> 0.6039% (above)
 *   - MIN_ANALYSIS_INTERVAL_MS = 600, POST_ACTION_COOLDOWN_MS = 300,
 *     POST_ACTION_FALLBACK_MS = 1800, AWAIT_SETTLE_WINDOW_MS = 4000.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

public class FrameChangeDetectorTest {

    private static final int N = 100;

    private static int[] zeros() {
        return new int[N];
    }

    /**
     * Thumbnail of 100 luminance pixels: leading values are the pixel deltas
     * relative to {@link #zeros()}, so their sum is the absolute-diff total.
     */
    private static int[] diff(int... values) {
        int[] thumb = new int[N];
        for (int i = 0; i < values.length; i++) {
            if (values[i] < 0 || values[i] > 255) {
                throw new IllegalArgumentException("delta must be 0..255: " + values[i]);
            }
            thumb[i] = values[i];
        }
        return thumb;
    }

    private static int[] bigChange() {
        // sum = 1020 -> 4.0% (well above SIGNIFICANT_CHANGE)
        return diff(255, 255, 255, 255);
    }

    @TestHarness.Test
    public void testNullOrEmptyThumbnailsIgnored() {
        FrameChangeDetector d = new FrameChangeDetector();
        checkFalse("null thumb", d.shouldAnalyzeThumb(null, 0));
        checkFalse("empty thumb", d.shouldAnalyzeThumb(new int[0], 10));
        // Ignored frames must not have consumed the bootstrap.
        checkTrue("valid frame still bootstraps", d.shouldAnalyzeThumb(zeros(), 1000));
    }

    @TestHarness.Test
    public void testBootstrapAndMinimumIntervalBoundary() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] big = bigChange();
        checkTrue("first frame bootstraps", d.shouldAnalyzeThumb(zeros(), 1000));
        checkFalse("changed frame resets stable count", d.shouldAnalyzeThumb(big, 1100));
        checkFalse("one stable frame after change", d.shouldAnalyzeThumb(big, 1200));
        checkFalse("settled but interval 300ms < 600ms", d.shouldAnalyzeThumb(big, 1300));
        checkFalse("interval 599ms < 600ms", d.shouldAnalyzeThumb(big, 1599));
        checkTrue("interval 600ms + significant change escalates",
                d.shouldAnalyzeThumb(big, 1600));
        checkFalse("baseline updated; repeated frame inside interval",
                d.shouldAnalyzeThumb(big, 1700));
    }

    @TestHarness.Test
    public void testSignificantChangeThresholdBoundary() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] justBelow = diff(255, 255, 254); // 764/255 = 2.99608% (not > 3.0)
        int[] justAbove = diff(255, 255, 255); // 765/255 = 3.0000000000000004% (> 3.0)
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("2.996% resets stable count", d.shouldAnalyzeThumb(justBelow, 700));
        checkFalse("settle frame 1", d.shouldAnalyzeThumb(justBelow, 800));
        checkFalse("settled 2.996% is not > 3.0%", d.shouldAnalyzeThumb(justBelow, 900));
        checkFalse("still 2.996% after interval", d.shouldAnalyzeThumb(justBelow, 1000));
        checkTrue("3.0000000000000004% is > 3.0% and escalates",
                d.shouldAnalyzeThumb(justAbove, 1100));
    }

    @TestHarness.Test
    public void testNoiseFloorBoundaryStableVsUnstable() {
        // 203/255 = 0.79608% < 0.8% is stable; after an action reset only two
        // frames (the first stable, the second confirming) are needed.
        FrameChangeDetector below = new FrameChangeDetector();
        int[] sum203 = diff(203);
        checkTrue("bootstrap below", below.shouldAnalyzeThumb(zeros(), 0));
        below.notifyActionInjectedAt(1000);
        checkFalse("0.796% counts as stable frame 1", below.shouldAnalyzeThumb(sum203, 1400));
        checkTrue("0.796% stable frame 2 + post-action floor escalates",
                below.shouldAnalyzeThumb(sum203, 1500));

        // 204/255 = exactly 0.8% is NOT below the noise floor, so it resets the
        // stable counter and one more clean frame is required.
        FrameChangeDetector at = new FrameChangeDetector();
        int[] sum204 = diff(204);
        checkTrue("bootstrap at", at.shouldAnalyzeThumb(zeros(), 0));
        at.notifyActionInjectedAt(1000);
        checkFalse("0.8% is not < 0.8% so stable resets", at.shouldAnalyzeThumb(sum204, 1400));
        checkFalse("only stable=1 after reset", at.shouldAnalyzeThumb(sum204, 1500));
        checkTrue("stable=2 after two clean frames escalates", at.shouldAnalyzeThumb(sum204, 1600));
    }

    @TestHarness.Test
    public void testUnchangedScreenDoesNotReanalyzeWithoutAction() {
        FrameChangeDetector d = new FrameChangeDetector();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("unchanged at 700ms", d.shouldAnalyzeThumb(zeros(), 700));
        checkFalse("unchanged at 1400ms", d.shouldAnalyzeThumb(zeros(), 1400));
        checkFalse("unchanged at 5000ms", d.shouldAnalyzeThumb(zeros(), 5000));
    }

    @TestHarness.Test
    public void testMicroChangeBelowSignificantDoesNotEscalate() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] micro = diff(203); // 0.796%
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("micro change at 700ms", d.shouldAnalyzeThumb(micro, 700));
        checkFalse("micro change at 1400ms", d.shouldAnalyzeThumb(micro, 1400));
        checkFalse("micro change at 3000ms", d.shouldAnalyzeThumb(micro, 3000));
    }

    @TestHarness.Test
    public void testSettledSignificantChangeEscalates() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] big = bigChange();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("stable unchanged screen", d.shouldAnalyzeThumb(zeros(), 700));
        checkFalse("change resets stable count", d.shouldAnalyzeThumb(big, 800));
        checkFalse("stable=1 after change", d.shouldAnalyzeThumb(big, 900));
        checkTrue("stable=2 + 4.0% change escalates", d.shouldAnalyzeThumb(big, 1000));
    }

    @TestHarness.Test
    public void testPostActionCooldownBlocksEvenLargeChange() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] big = bigChange();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        d.notifyActionInjectedAt(1000);
        checkFalse("cooldown 0ms", d.shouldAnalyzeThumb(big, 1000));
        checkFalse("cooldown 299ms", d.shouldAnalyzeThumb(big, 1299));
        checkFalse("cooldown over at 300ms, transition not settled", d.shouldAnalyzeThumb(big, 1300));
        checkFalse("stable=1", d.shouldAnalyzeThumb(big, 1400));
        checkTrue("stable=2 + significant change escalates", d.shouldAnalyzeThumb(big, 1500));
    }

    @TestHarness.Test
    public void testActionCooldownAppliesBeforeBootstrap() {
        FrameChangeDetector d = new FrameChangeDetector();
        d.notifyActionInjectedAt(1000);
        checkFalse("new detector in cooldown rejects bootstrap", d.shouldAnalyzeThumb(zeros(), 1299));
        checkTrue("after cooldown the first frame bootstraps", d.shouldAnalyzeThumb(zeros(), 1300));
        checkFalse("bootstrap clears pending settle", d.isAwaitingSettleAt(1300));
    }

    @TestHarness.Test
    public void testNotifyActionResetsStableCount() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] big = bigChange();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("change resets stable count", d.shouldAnalyzeThumb(big, 700));
        checkFalse("stable=1", d.shouldAnalyzeThumb(big, 800));
        d.notifyActionInjectedAt(850);
        checkFalse("inside cooldown", d.shouldAnalyzeThumb(big, 900));
        checkFalse("notify reset stable to 0; first post-cooldown frame is stable=1",
                d.shouldAnalyzeThumb(big, 1150));
        checkTrue("stable=2 escalates", d.shouldAnalyzeThumb(big, 1250));
    }

    @TestHarness.Test
    public void testPostActionMicroChangeFloorBoundary() {
        // 154/255 = 0.60392% > 0.6%: escalates as soon as the screen settles.
        FrameChangeDetector d = new FrameChangeDetector();
        int[] above = diff(154);
        checkTrue("bootstrap above", d.shouldAnalyzeThumb(zeros(), 0));
        d.notifyActionInjectedAt(500);
        checkFalse("inside 300ms cooldown", d.shouldAnalyzeThumb(above, 799));
        checkFalse("stable=1 after reset", d.shouldAnalyzeThumb(above, 800));
        checkTrue("settled + 0.604% > 0.6% escalates", d.shouldAnalyzeThumb(above, 900));

        // 153/255 = exactly 0.6%: not above the post-action floor; only the
        // 1800ms fallback can trigger analysis of the settled screen.
        FrameChangeDetector d2 = new FrameChangeDetector();
        int[] exact = diff(153);
        checkTrue("bootstrap exact", d2.shouldAnalyzeThumb(zeros(), 0));
        d2.notifyActionInjectedAt(500);
        checkFalse("stable=1", d2.shouldAnalyzeThumb(exact, 800));
        checkFalse("0.6% is not > 0.6%; fallback not elapsed", d2.shouldAnalyzeThumb(exact, 900));
        checkFalse("fallback 1799ms < 1800ms", d2.shouldAnalyzeThumb(exact, 2299));
        checkTrue("fallback 1800ms elapsed -> analyze settled screen",
                d2.shouldAnalyzeThumb(exact, 2300));
        checkFalse("pending cleared after fallback analysis", d2.isAwaitingSettleAt(2300));
    }

    @TestHarness.Test
    public void testPostActionFallbackTimingForUnchangedScreen() {
        FrameChangeDetector d = new FrameChangeDetector();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        d.notifyActionInjectedAt(1000);
        checkFalse("settle frame 1", d.shouldAnalyzeThumb(zeros(), 1400));
        checkFalse("settle frame 2, fallback not elapsed", d.shouldAnalyzeThumb(zeros(), 1500));
        checkFalse("fallback 1799ms < 1800ms", d.shouldAnalyzeThumb(zeros(), 2799));
        checkTrue("fallback 1800ms elapsed", d.shouldAnalyzeThumb(zeros(), 2800));
        checkFalse("pending cleared after analysis", d.isAwaitingSettleAt(2800));
        checkFalse("unchanged screen does not re-escalate once pending is cleared",
                d.shouldAnalyzeThumb(zeros(), 4000));
    }

    @TestHarness.Test
    public void testAwaitingSettleWindowAndPublicApi() {
        FrameChangeDetector d = new FrameChangeDetector();
        checkFalse("no pending at construction", d.isAwaitingSettleAt(0));
        checkFalse("public isAwaitingSettle false at construction", d.isAwaitingSettle());
        d.notifyActionInjectedAt(1000);
        checkTrue("at injection time", d.isAwaitingSettleAt(1000));
        checkTrue("just before 4000ms window end", d.isAwaitingSettleAt(4999));
        checkFalse("at exactly 4000ms window end", d.isAwaitingSettleAt(5000));
        checkFalse("well after window", d.isAwaitingSettleAt(9000));

        FrameChangeDetector live = new FrameChangeDetector();
        checkFalse("live detector idle", live.isAwaitingSettle());
        live.notifyActionInjected();
        checkTrue("public isAwaitingSettle true right after notifyActionInjected()",
                live.isAwaitingSettle());
    }

    @TestHarness.Test
    public void testResetClearsLearnedState() {
        FrameChangeDetector d = new FrameChangeDetector();
        checkTrue("bootstrap", d.shouldAnalyzeThumb(zeros(), 0));
        checkFalse("unchanged frame ignored", d.shouldAnalyzeThumb(zeros(), 700));
        d.reset();
        checkTrue("first frame after reset bootstraps again",
                d.shouldAnalyzeThumb(diff(255), 800));

        FrameChangeDetector pending = new FrameChangeDetector();
        pending.notifyActionInjectedAt(1000);
        checkTrue("awaiting settle", pending.isAwaitingSettleAt(1100));
        pending.reset();
        checkFalse("reset clears pending settle", pending.isAwaitingSettleAt(1100));
    }

    @TestHarness.Test
    public void testIncomparableThumbnailSizesTreatedAsChanged() {
        FrameChangeDetector d = new FrameChangeDetector();
        int[] hundred = new int[N];
        int[] fifty = new int[50];
        checkTrue("bootstrap 100-pixel thumb", d.shouldAnalyzeThumb(hundred, 0));
        checkFalse("size mismatch counts as 100% change and resets stable",
                d.shouldAnalyzeThumb(fifty, 700));
        checkFalse("settle frame 1", d.shouldAnalyzeThumb(fifty, 800));
        checkTrue("settle frame 2 + 100% change escalates", d.shouldAnalyzeThumb(fifty, 900));
    }
}
