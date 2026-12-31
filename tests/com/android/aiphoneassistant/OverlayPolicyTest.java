/*
 * Pure-JVM unit tests for OverlayPolicy (WP2 Step 2.3).
 *
 * Covers the runtime overlay fallback order: System builds prefer the
 * status-bar window and degrade to TYPE_APPLICATION_OVERLAY; standalone builds
 * use the application overlay only; missing permissions yield an empty order.
 * No Android classes are loaded.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

import java.util.Arrays;

public class OverlayPolicyTest {

    private static void checkOrder(String name, int[] expected, int[] actual) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(name + ": expected " + Arrays.toString(expected)
                    + " but was " + Arrays.toString(actual));
        }
    }

    @TestHarness.Test
    public void testBarSystemModePrefersStatusBarThenFallsBack() {
        checkOrder("system + overlay permission: status bar first, app overlay fallback",
                new int[] {OverlayPolicy.MODE_SYSTEM_BAR, OverlayPolicy.MODE_APP_OVERLAY},
                OverlayPolicy.barTryOrder(true, false, true, false));
        checkOrder("system without overlay permission still tries app overlay after status bar",
                new int[] {OverlayPolicy.MODE_SYSTEM_BAR, OverlayPolicy.MODE_APP_OVERLAY},
                OverlayPolicy.barTryOrder(true, false, false, false));
        checkOrder("status-bar failure leaves app overlay fallback",
                new int[] {OverlayPolicy.MODE_APP_OVERLAY},
                OverlayPolicy.barTryOrder(true, true, true, false));
        checkOrder("both window types failed: no retry",
                new int[0],
                OverlayPolicy.barTryOrder(true, true, true, true));
    }

    @TestHarness.Test
    public void testBarStandaloneModeUsesApplicationOverlay() {
        checkOrder("standalone with overlay permission",
                new int[] {OverlayPolicy.MODE_APP_OVERLAY},
                OverlayPolicy.barTryOrder(false, false, true, false));
        checkOrder("standalone after app overlay add failure",
                new int[0],
                OverlayPolicy.barTryOrder(false, false, true, true));
        checkOrder("standalone without overlay permission",
                new int[0],
                OverlayPolicy.barTryOrder(false, false, false, false));
    }

    @TestHarness.Test
    public void testDialogOrderPrefersFocusableApplicationOverlay() {
        checkOrder("system: app overlay first, status-bar fallback",
                new int[] {OverlayPolicy.MODE_APP_OVERLAY, OverlayPolicy.MODE_SYSTEM_BAR},
                OverlayPolicy.dialogTryOrder(true, true));
        checkOrder("system without overlay permission still attempts both",
                new int[] {OverlayPolicy.MODE_APP_OVERLAY, OverlayPolicy.MODE_SYSTEM_BAR},
                OverlayPolicy.dialogTryOrder(true, false));
        checkOrder("standalone with overlay permission",
                new int[] {OverlayPolicy.MODE_APP_OVERLAY},
                OverlayPolicy.dialogTryOrder(false, true));
        checkOrder("standalone without overlay permission",
                new int[0],
                OverlayPolicy.dialogTryOrder(false, false));
    }

    @TestHarness.Test
    public void testAnyOverlayAvailable() {
        checkTrue("internal only", OverlayPolicy.anyOverlayAvailable(true, false));
        checkTrue("overlay permission only", OverlayPolicy.anyOverlayAvailable(false, true));
        checkTrue("both", OverlayPolicy.anyOverlayAvailable(true, true));
        checkFalse("neither", OverlayPolicy.anyOverlayAvailable(false, false));
    }

    @TestHarness.Test
    public void testBarPlacementAndHeight() {
        checkEquals("system bar touches the top edge",
                0, OverlayPolicy.barYOffset(OverlayPolicy.MODE_SYSTEM_BAR, 72));
        checkEquals("fallback bar sits below the status bar",
                72, OverlayPolicy.barYOffset(OverlayPolicy.MODE_APP_OVERLAY, 72));
        checkEquals("system bar height matches status bar",
                72, OverlayPolicy.barHeight(OverlayPolicy.MODE_SYSTEM_BAR, 72, 96));
        checkEquals("fallback bar is at least the minimum touch height",
                96, OverlayPolicy.barHeight(OverlayPolicy.MODE_APP_OVERLAY, 72, 96));
        checkEquals("fallback bar uses the status bar height when taller",
                120, OverlayPolicy.barHeight(OverlayPolicy.MODE_APP_OVERLAY, 120, 96));
        checkEquals("negative y clamps to zero",
                0, OverlayPolicy.barYOffset(OverlayPolicy.MODE_APP_OVERLAY, -10));
    }
}
