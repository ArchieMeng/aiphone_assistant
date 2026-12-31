/*
 * Pure-JVM unit tests for UiTreeJson: the compact UI-tree JSON schema,
 * filtering/truncation rules and bounds used by IPrivilegedWorker.dumpUiTree().
 *
 * UiTreeJson is intentionally Android-free so the accessibility-node walker in
 * TextInputAccessibilityService can be thin and this logic can be tested
 * without an Android runtime.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

import java.util.ArrayList;
import java.util.List;

public class UiTreeJsonTest {

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static UiTreeJson.UiNode node(String text, String desc, String className,
            int l, int t, int r, int b, boolean clickable, boolean editable, boolean scrollable) {
        return new UiTreeJson.UiNode(text, desc, className, l, t, r, b,
                clickable, editable, scrollable);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int idx = haystack.indexOf(needle, from);
            if (idx < 0) {
                return count;
            }
            count++;
            from = idx + needle.length();
        }
    }

    @TestHarness.Test
    public void testConstants() {
        checkEquals("MAX_NODES", 200, UiTreeJson.MAX_NODES);
        checkEquals("MAX_DEPTH", 12, UiTreeJson.MAX_DEPTH);
        checkEquals("MAX_TEXT_CHARS", 60, UiTreeJson.MAX_TEXT_CHARS);
    }

    @TestHarness.Test
    public void testTruncate() {
        checkEquals("null", "", UiTreeJson.truncate(null));
        checkEquals("empty", "", UiTreeJson.truncate(""));
        checkEquals("whitespace", "", UiTreeJson.truncate("   \n\t "));
        checkEquals("trimmed", "hello", UiTreeJson.truncate("  hello  "));
        String sixty = repeat('a', 60);
        checkEquals("exactly 60 kept", sixty, UiTreeJson.truncate(sixty));
        checkEquals("61 cut to 60", sixty, UiTreeJson.truncate(sixty + "b"));
        checkEquals("trim then cut", sixty, UiTreeJson.truncate("  " + sixty + "zz  "));
    }

    @TestHarness.Test
    public void testSimpleClassName() {
        checkEquals("fqcn", "Button", UiTreeJson.simpleClassName("android.widget.Button"));
        checkEquals("no package", "Button", UiTreeJson.simpleClassName("Button"));
        checkEquals("null", "", UiTreeJson.simpleClassName(null));
        checkEquals("empty", "", UiTreeJson.simpleClassName(""));
        checkEquals("inner class", "Foo$Bar",
                UiTreeJson.simpleClassName("android.widget.Foo$Bar"));
        checkEquals("trailing dot", "android.widget.", UiTreeJson.simpleClassName("android.widget."));
    }

    @TestHarness.Test
    public void testHasText() {
        checkFalse("both null", UiTreeJson.hasText(null, null));
        checkFalse("both blank", UiTreeJson.hasText("   ", "\t\n"));
        checkTrue("text", UiTreeJson.hasText("Settings", null));
        checkTrue("desc", UiTreeJson.hasText(null, "Open settings"));
        checkTrue("trimmed text", UiTreeJson.hasText("  x  ", ""));
    }

    @TestHarness.Test
    public void testShouldKeep() {
        // Invisible nodes are never kept, even if clickable/textual.
        checkFalse("invisible text", UiTreeJson.shouldKeep(false, true, "Hi", "", false, false,
                false, false));
        checkFalse("invisible clickable", UiTreeJson.shouldKeep(false, true, "", "",
                true, false, false, false));
        // Visible + text/desc.
        checkTrue("visible text", UiTreeJson.shouldKeep(true, true, "Hi", "", false, false,
                false, false));
        checkTrue("visible desc", UiTreeJson.shouldKeep(true, false, "", "Desc", false, false,
                false, false));
        // Visible + directly actionable.
        checkTrue("clickable", UiTreeJson.shouldKeep(true, true, "", "", true, false, false,
                false));
        checkTrue("editable", UiTreeJson.shouldKeep(true, true, "", "", false, true, false,
                false));
        checkTrue("scrollable", UiTreeJson.shouldKeep(true, false, "", "", false, false, true,
                false));
        // Visible container: only when enabled and it has an actionable child.
        checkTrue("enabled container", UiTreeJson.shouldKeep(true, true, "", "", false, false,
                false, true));
        checkFalse("disabled container", UiTreeJson.shouldKeep(true, false, "", "", false, false,
                false, true));
        checkFalse("empty enabled container", UiTreeJson.shouldKeep(true, true, "", "",
                false, false, false, false));
        checkFalse("disabled empty", UiTreeJson.shouldKeep(true, false, "", "", false, false,
                false, false));
    }

    @TestHarness.Test
    public void testEscape() {
        checkEquals("plain", "hello", UiTreeJson.escape("hello"));
        checkEquals("null", "", UiTreeJson.escape(null));
        checkEquals("empty", "", UiTreeJson.escape(""));
        checkEquals("quote", "say \\\"hi\\\"", UiTreeJson.escape("say \"hi\""));
        checkEquals("backslash", "a\\\\b", UiTreeJson.escape("a\\b"));
        checkEquals("newline/tab/cr", "a\\nb\\tc\\rd", UiTreeJson.escape("a\nb\tc\rd"));
        checkEquals("control char", "\\u0001", UiTreeJson.escape("\u0001"));
        checkEquals("cjk preserved", "设置", UiTreeJson.escape("设置"));
    }

    @TestHarness.Test
    public void testEmptyJson() {
        checkEquals("empty default", "{\"displayId\":0,\"nodes\":[]}", UiTreeJson.empty(0));
        checkEquals("empty display 2", "{\"displayId\":2,\"nodes\":[]}", UiTreeJson.empty(2));
    }

    @TestHarness.Test
    public void testBuildSingleNode() {
        List<UiTreeJson.UiNode> nodes = new ArrayList<>();
        nodes.add(node(" Settings ", "Open settings", "android.widget.Button",
                10, 20, 110, 80, true, false, false));
        String expected = "{\"displayId\":0,\"width\":1080,\"height\":2400,\"nodes\":["
                + "{\"i\":0,\"t\":\"Settings\",\"d\":\"Open settings\",\"c\":\"Button\","
                + "\"b\":[10,20,110,80],\"k\":true,\"e\":false,\"s\":false}]}";
        checkEquals("single node", expected, UiTreeJson.build(0, 1080, 2400, nodes));
    }

    @TestHarness.Test
    public void testBuildNullAndEmptyNodes() {
        checkEquals("null nodes", "{\"displayId\":1,\"width\":100,\"height\":200,\"nodes\":[]}",
                UiTreeJson.build(1, 100, 200, null));
        checkEquals("empty nodes", "{\"displayId\":1,\"width\":100,\"height\":200,\"nodes\":[]}",
                UiTreeJson.build(1, 100, 200, new ArrayList<>()));
    }

    @TestHarness.Test
    public void testBuildMultipleNodesAndBounds() {
        List<UiTreeJson.UiNode> nodes = new ArrayList<>();
        nodes.add(node("Edit", "", "android.widget.EditText",
                0, 100, 1080, 220, true, true, false));
        nodes.add(node("", "Scroll list", "android.widget.ListView",
                0, 220, 1080, 2400, false, false, true));
        String json = UiTreeJson.build(0, 1080, 2400, nodes);
        String expected = "{\"displayId\":0,\"width\":1080,\"height\":2400,\"nodes\":["
                + "{\"i\":0,\"t\":\"Edit\",\"d\":\"\",\"c\":\"EditText\","
                + "\"b\":[0,100,1080,220],\"k\":true,\"e\":true,\"s\":false},"
                + "{\"i\":1,\"t\":\"\",\"d\":\"Scroll list\",\"c\":\"ListView\","
                + "\"b\":[0,220,1080,2400],\"k\":false,\"e\":false,\"s\":true}]}";
        checkEquals("two nodes", expected, json);
    }

    @TestHarness.Test
    public void testBuildTruncatesAndEscapes() {
        List<UiTreeJson.UiNode> nodes = new ArrayList<>();
        String longText = repeat('x', 65);
        nodes.add(node(longText, "say \"hi\"\nnext", "android.widget.TextView",
                -5, 0, 10, 20, false, false, false));
        String json = UiTreeJson.build(3, 50, 60, nodes);
        String expected = "{\"displayId\":3,\"width\":50,\"height\":60,\"nodes\":["
                + "{\"i\":0,\"t\":\"" + repeat('x', 60) + "\","
                + "\"d\":\"say \\\"hi\\\"\\nnext\",\"c\":\"TextView\","
                + "\"b\":[-5,0,10,20],\"k\":false,\"e\":false,\"s\":false}]}";
        checkEquals("truncated/escaped", expected, json);
    }

    @TestHarness.Test
    public void testBuildCapsAtMaxNodes() {
        List<UiTreeJson.UiNode> nodes = new ArrayList<>();
        for (int i = 0; i < UiTreeJson.MAX_NODES + 5; i++) {
            nodes.add(node("n" + i, "", "android.widget.TextView",
                    i, i, i + 1, i + 1, false, false, false));
        }
        String json = UiTreeJson.build(0, 10, 10, nodes);
        checkEquals("capped node count", UiTreeJson.MAX_NODES,
                countOccurrences(json, "\"i\":"));
        checkTrue("last index present", json.contains("\"i\":199,"));
        checkFalse("index 200 omitted", json.contains("\"i\":200,"));
        checkTrue("ends cleanly", json.endsWith("}]}"));
    }
}
