/*
 * Pure-JVM unit tests for SteeringPolicy (WP2 Step 2.3).
 *
 * Covers steering text normalization (trim / whitespace folding / Unicode),
 * blank detection and the localized observation/status formatting used by
 * resumeWithSteering(). No Android classes are loaded.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

public class SteeringPolicyTest {

    @TestHarness.Test
    public void testNormalizeNullAndBlank() {
        checkEquals("null", "", SteeringPolicy.normalize(null));
        checkEquals("empty", "", SteeringPolicy.normalize(""));
        checkEquals("spaces only", "", SteeringPolicy.normalize("   \t  "));
        checkEquals("newlines only", "", SteeringPolicy.normalize("\n\r\n\t "));
        checkEquals("ideographic space only", "", SteeringPolicy.normalize("\u3000 "));
    }

    @TestHarness.Test
    public void testNormalizeTrimsAndFoldsWhitespace() {
        checkEquals("leading/trailing trim", "open settings",
                SteeringPolicy.normalize("  open settings  "));
        checkEquals("newlines and tabs folded", "go back then tap next",
                SteeringPolicy.normalize("go back\nthen\ttap next"));
        checkEquals("CRLF folded", "first second",
                SteeringPolicy.normalize("first\r\nsecond"));
        checkEquals("multiple spaces collapsed", "a b c",
                SteeringPolicy.normalize("a    b \t  c"));
        checkEquals("unicode preserved", "别点广告，返回上一页",
                SteeringPolicy.normalize("  别点广告，返回上一页  "));
        checkEquals("punctuation preserved", "don't tap \"Buy\" — use back",
                SteeringPolicy.normalize(" don't  tap \"Buy\" — use back "));
        checkEquals("no internal trim of non-space chars", "a-b_c.d",
                SteeringPolicy.normalize("a-b_c.d"));
    }

    @TestHarness.Test
    public void testIsBlank() {
        checkTrue("null", SteeringPolicy.isBlank(null));
        checkTrue("empty", SteeringPolicy.isBlank(""));
        checkTrue("whitespace", SteeringPolicy.isBlank(" \n\t "));
        checkFalse("text", SteeringPolicy.isBlank("use back"));
        checkFalse("unicode text", SteeringPolicy.isBlank("返回"));
    }

    @TestHarness.Test
    public void testFormatObservation() {
        String en = "User steering: %1$s";
        checkEquals("normalized text in observation", "User steering: use back",
                SteeringPolicy.formatObservation(en, "  use\nback  "));
        checkEquals("blank steering yields empty observation", "",
                SteeringPolicy.formatObservation(en, "   \n "));
        checkEquals("null steering yields empty observation", "",
                SteeringPolicy.formatObservation(en, null));
        String zh = "用户纠偏指令：%1$s";
        checkEquals("localized format", "用户纠偏指令：返回上一页",
                SteeringPolicy.formatObservation(zh, " 返回上一页 "));
        checkEquals("null format falls back to plain text", "use back",
                SteeringPolicy.formatObservation(null, " use back "));
        checkEquals("empty format falls back to plain text", "use back",
                SteeringPolicy.formatObservation("", " use back "));
    }

    @TestHarness.Test
    public void testFormatStatus() {
        String en = "Steering: %1$s";
        checkEquals("status line", "Steering: tap next",
                SteeringPolicy.formatStatus(en, " tap\tnext "));
        checkEquals("blank status line is empty", "",
                SteeringPolicy.formatStatus(en, "  "));
        String zh = "已纠偏：%1$s";
        checkEquals("localized status line", "已纠偏：别点广告",
                SteeringPolicy.formatStatus(zh, "别点广告"));
    }
}
