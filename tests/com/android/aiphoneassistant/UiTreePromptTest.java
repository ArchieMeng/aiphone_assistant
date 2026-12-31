/*
 * Pure-JVM unit tests for UiTreePrompt (WP2 Step 2.4 hybrid screen
 * understanding): dump JSON parsing, prompt formatting/prioritisation/caps,
 * node-index -> real-screen center resolution and node-vs-x/y fallback.
 *
 * UiTreePrompt is intentionally Android-free (org.json only), so everything
 * here runs on a plain JVM with the org.json jar.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkNotNull;
import static com.android.aiphoneassistant.TestHarness.checkNull;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class UiTreePromptTest {

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static String node(int i, String t, String d, String c,
            int l, int top, int r, int b, boolean k, boolean e, boolean s) {
        return "{\"i\":" + i + ",\"t\":\"" + t + "\",\"d\":\"" + d + "\",\"c\":\"" + c
                + "\",\"b\":[" + l + "," + top + "," + r + "," + b + "],\"k\":" + k
                + ",\"e\":" + e + ",\"s\":" + s + "}";
    }

    private static String tree(String... nodes) {
        return "{\"displayId\":2,\"width\":1080,\"height\":2400,\"nodes\":["
                + String.join(",", nodes) + "]}";
    }

    private static JSONObject json(String text) {
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new AssertionError("bad test JSON: " + text, e);
        }
    }

    // ------------------------------------------------------------------
    // Parsing / empty handling
    // ------------------------------------------------------------------

    @TestHarness.Test
    public void testParseNullEmptyInvalidGracefully() {
        String[] bad = {null, "", "   \n\t ", "not json", "[]", "{\"nodes\":}",
                "{}", "{\"nodes\":[]}", "{\"nodes\":null}", "{\"nodes\":\"oops\"}",
                "{\"displayId\":1,\"nodes\":[{\"i\":0}]}"};
        for (String input : bad) {
            UiTreePrompt tree = UiTreePrompt.parse(input);
            checkNotNull("parse never null: " + input, tree);
            checkFalse("no nodes: " + input, tree.hasNodes());
            checkEquals("prompt count: " + input, 0, tree.promptNodeCount());
            checkEquals("prompt section: " + input, "", tree.toPromptSection());
            checkNull("resolve 0: " + input, tree.resolveNode(0));
        }
        UiTreePrompt empty = UiTreePrompt.parse(null);
        checkEquals("empty displayId", 0, empty.displayId());
        checkEquals("empty width", 0, empty.width());
        checkEquals("empty parsed count", 0, empty.parsedNodeCount());
    }

    @TestHarness.Test
    public void testParseValidTreeFormatsPromptAndResolvesCenters() {
        String json = tree(
                node(0, " Settings ", " Open settings ", "android.widget.Button",
                        10, 20, 110, 80, true, false, false),
                node(1, "", "搜索", "android.widget.EditText", 0, 100, 1080, 220,
                        true, true, false),
                node(2, "Plain label", "", "android.widget.TextView",
                        50, 300, 250, 340, false, false, false),
                node(3, "", "Scroll list", "android.widget.ListView",
                        0, 220, 1080, 2400, false, false, true));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        checkTrue("has nodes", tree.hasNodes());
        checkEquals("displayId", 2, tree.displayId());
        checkEquals("width", 1080, tree.width());
        checkEquals("height", 2400, tree.height());
        checkEquals("prompt nodes", 4, tree.promptNodeCount());
        checkEquals("parsed nodes", 4, tree.parsedNodeCount());
        checkTrue("header mentions real screen coordinates",
                UiTreePrompt.HEADER.startsWith("UI tree (real screen coordinates"));
        checkTrue("header prefers node index",
                UiTreePrompt.HEADER.contains("prefer node index for tap"));

        String expected = UiTreePrompt.HEADER + "\n"
                + "[0] text=\"Settings\" desc=\"Open settings\" class=Button"
                + " bounds=[10,20][110,80] clickable\n"
                + "[1] desc=\"搜索\" class=EditText bounds=[0,100][1080,220]"
                + " clickable editable\n"
                + "[2] text=\"Plain label\" class=TextView bounds=[50,300][250,340]\n"
                + "[3] desc=\"Scroll list\" class=ListView bounds=[0,220][1080,2400]"
                + " scrollable";
        checkEquals("prompt section", expected, tree.toPromptSection());

        UiTreePrompt.UiNode n0 = tree.resolveNode(0);
        checkNotNull("node 0", n0);
        checkEquals("node 0 left", 10, n0.left);
        checkEquals("node 0 top", 20, n0.top);
        checkEquals("node 0 right", 110, n0.right);
        checkEquals("node 0 bottom", 80, n0.bottom);
        checkEquals("node 0 centerX", 60, n0.centerX());
        checkEquals("node 0 centerY", 50, n0.centerY());
        checkTrue("node 0 clickable", n0.clickable);

        UiTreePrompt.UiNode n1 = tree.resolveNode(1);
        checkNotNull("node 1", n1);
        checkEquals("node 1 centerX", 540, n1.centerX());
        checkEquals("node 1 centerY", 160, n1.centerY());
        checkTrue("node 1 editable", n1.editable);
    }

    // ------------------------------------------------------------------
    // Filtering / prioritisation / cap / truncation
    // ------------------------------------------------------------------

    @TestHarness.Test
    public void testFiltersZeroAreaContainersAndInvalidIndexes() {
        String json = tree(
                node(0, "zero width", "", "TextView", 10, 10, 10, 50, false, false, false),
                node(1, "inverted", "", "TextView", 50, 50, 10, 10, false, false, false),
                node(2, "", "", "FrameLayout", 0, 0, 100, 100, false, false, false),
                "{\"i\":3,\"t\":\"no bounds\",\"d\":\"\",\"c\":\"TextView\",\"k\":false,"
                        + "\"e\":false,\"s\":false}",
                node(-1, "negative index", "", "TextView", 0, 0, 10, 10, false, false, false),
                node(200, "too high", "", "TextView", 0, 0, 10, 10, false, false, false),
                node(6, "kept", "", "TextView", 0, 0, 10, 10, false, false, false),
                node(6, "duplicate", "", "TextView", 0, 0, 20, 20, false, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        checkEquals("only valid kept", 1, tree.promptNodeCount());
        checkEquals("parsed count", 1, tree.parsedNodeCount());
        checkEquals("prompt", UiTreePrompt.HEADER
                + "\n[6] text=\"kept\" class=TextView bounds=[0,0][10,10]",
                tree.toPromptSection());
        checkNotNull("kept resolves", tree.resolveNode(6));
        checkNull("zero-area index ignored", tree.resolveNode(0));
        checkNull("container index ignored", tree.resolveNode(2));
        checkNull("negative index ignored", tree.resolveNode(-1));
        checkNull("too-high index ignored", tree.resolveNode(200));
    }

    @TestHarness.Test
    public void testMissingIndexFallsBackToArrayPosition() {
        String json = "{\"displayId\":0,\"width\":100,\"height\":100,\"nodes\":["
                + "{\"t\":\"first\",\"d\":\"\",\"c\":\"TextView\",\"b\":[0,0,10,10],"
                + "\"k\":false,\"e\":false,\"s\":false}]}";
        UiTreePrompt tree = UiTreePrompt.parse(json);
        checkEquals("array index used", 1, tree.promptNodeCount());
        checkNotNull("index 0 resolves", tree.resolveNode(0));
        checkTrue("line", tree.toPromptSection().startsWith(UiTreePrompt.HEADER + "\n[0] "));
    }

    @TestHarness.Test
    public void testPrioritisesActionableAndTextThenCapsAtSixty() {
        List<String> nodes = new ArrayList<>();
        // 65 text-only nodes (indices 0..64), then 5 clickable buttons (65..69).
        for (int i = 0; i < 65; i++) {
            nodes.add(node(i, "label" + i, "", "TextView",
                    i, i, i + 50, i + 20, false, false, false));
        }
        for (int i = 65; i < 70; i++) {
            nodes.add(node(i, "button" + i, "", "Button",
                    i, i, i + 50, i + 20, true, false, false));
        }
        UiTreePrompt tree = UiTreePrompt.parse(tree(nodes.toArray(new String[0])));
        checkEquals("parsed all", 70, tree.parsedNodeCount());
        checkEquals("capped at 60", UiTreePrompt.MAX_PROMPT_NODES, tree.promptNodeCount());
        // 5 buttons take priority; the first 55 text nodes fill the rest.
        checkNotNull("button 65 kept", tree.resolveNode(65));
        checkNotNull("button 69 kept", tree.resolveNode(69));
        checkNotNull("text 54 kept", tree.resolveNode(54));
        checkNull("text 55 dropped", tree.resolveNode(55));
        checkNull("text 64 dropped", tree.resolveNode(64));

        String section = tree.toPromptSection();
        checkTrue("starts with node 0", section.contains("\n[0] "));
        checkTrue("keeps node 54", section.contains("\n[54] "));
        checkFalse("omits node 55", section.contains("\n[55] "));
        checkTrue("keeps node 65", section.contains("\n[65] "));
        // Printed in ascending index order.
        checkTrue("ascending order", section.indexOf("\n[54] ") < section.indexOf("\n[65] "));
        checkEquals("line count", 1 + 60, section.split("\n").length);
    }

    @TestHarness.Test
    public void testTextSanitizeEscapesAndTruncates() {
        checkEquals("null", "", UiTreePrompt.sanitize(null));
        checkEquals("empty", "", UiTreePrompt.sanitize(""));
        checkEquals("whitespace", "", UiTreePrompt.sanitize(" \n\t "));
        checkEquals("collapsed", "hello world", UiTreePrompt.sanitize("  hello \n\t world  "));
        checkEquals("quote escaped", "say \\\"hi\\\"", UiTreePrompt.sanitize("say \"hi\""));
        checkEquals("backslash escaped", "a\\\\b", UiTreePrompt.sanitize("a\\b"));
        checkEquals("cjk kept", "设置", UiTreePrompt.sanitize(" 设置 "));
        String longText = repeat('x', UiTreePrompt.MAX_PROMPT_TEXT_CHARS + 20);
        checkEquals("truncated to cap", repeat('x', UiTreePrompt.MAX_PROMPT_TEXT_CHARS),
                UiTreePrompt.sanitize(longText));
    }

    @TestHarness.Test
    public void testPromptLineTruncatesLongNodeText() {
        String longText = repeat('y', 80);
        String json = tree(node(0, longText, "", "TextView", 0, 0, 100, 100,
                false, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        String expected = UiTreePrompt.HEADER + "\n[0] text=\""
                + repeat('y', UiTreePrompt.MAX_PROMPT_TEXT_CHARS)
                + "\" class=TextView bounds=[0,0][100,100]";
        checkEquals("long text line", expected, tree.toPromptSection());
    }

    @TestHarness.Test
    public void testBoundsCenterAndOutOfRangeLookup() {
        String json = tree(
                node(0, "odd", "", "TextView", 10, 20, 11, 21, false, false, false),
                node(1, "negative", "", "TextView", -10, 0, 10, 20, false, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        UiTreePrompt.UiNode n0 = tree.resolveNode(0);
        checkEquals("odd centerX", 10, n0.centerX());
        checkEquals("odd centerY", 20, n0.centerY());
        UiTreePrompt.UiNode n1 = tree.resolveNode(1);
        checkEquals("negative bounds centerX", 0, n1.centerX());
        checkEquals("negative bounds centerY", 10, n1.centerY());
        checkNull("negative lookup", tree.resolveNode(-1));
        checkNull("unused index", tree.resolveNode(2));
        checkNull("huge index", tree.resolveNode(9999));
    }

    // ------------------------------------------------------------------
    // Coordinate resolution: node index vs x/y scaling fallback
    // ------------------------------------------------------------------

    @TestHarness.Test
    public void testResolvePointPrefersNodeCenterOverXy() {
        String json = tree(node(0, "Search", "", "Button", 100, 200, 300, 260,
                true, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        JSONObject action = json("{\"action\":\"tap\",\"node\":0,\"x\":10,\"y\":20}");
        UiTreePrompt.ResolvedPoint point =
                UiTreePrompt.resolvePoint(tree, action, 2.0f, 3.0f);
        checkNotNull("resolved", point);
        checkTrue("from node", point.fromNode);
        checkFalse("not invalid", point.nodeInvalid);
        checkEquals("node index", 0, point.nodeIndex);
        checkEquals("real center x (no scaling)", 200.0f, point.x);
        checkEquals("real center y (no scaling)", 230.0f, point.y);
    }

    @TestHarness.Test
    public void testResolvePointFallsBackToScaledXyWhenNodeInvalid() {
        String json = tree(node(0, "Search", "", "Button", 100, 200, 300, 260,
                true, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        // Node 5 is not in the tree -> fall back to x/y scaling.
        UiTreePrompt.ResolvedPoint point = UiTreePrompt.resolvePoint(tree,
                json("{\"node\":5,\"x\":100,\"y\":50}"), 2.0f, 3.0f);
        checkNotNull("fallback resolved", point);
        checkFalse("not from node", point.fromNode);
        checkTrue("node flagged invalid", point.nodeInvalid);
        checkEquals("fallback node index", -1, point.nodeIndex);
        checkEquals("scaled x", 200.0f, point.x);
        checkEquals("scaled y", 150.0f, point.y);

        // Negative, out-of-range, string and fractional nodes are all invalid.
        String[] badNodes = {"-1", "200", "\"0\"", "0.5", "true"};
        for (String bad : badNodes) {
            UiTreePrompt.ResolvedPoint p = UiTreePrompt.resolvePoint(tree,
                    json("{\"node\":" + bad + ",\"x\":10,\"y\":20}"), 2.0f, 2.0f);
            checkNotNull("bad node fallback: " + bad, p);
            checkFalse("not from node: " + bad, p.fromNode);
            checkTrue("invalid flagged: " + bad, p.nodeInvalid);
            checkEquals("fallback x: " + bad, 20.0f, p.x);
            checkEquals("fallback y: " + bad, 40.0f, p.y);
        }
    }

    @TestHarness.Test
    public void testResolvePointInvalidNodeWithoutXyIsRejected() {
        String json = tree(node(0, "Search", "", "Button", 100, 200, 300, 260,
                true, false, false));
        UiTreePrompt tree = UiTreePrompt.parse(json);
        checkNull("missing node", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"node\":5}"), 2.0f, 2.0f));
        checkNull("negative node", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"node\":-1}"), 2.0f, 2.0f));
        checkNull("out-of-range node", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"node\":200}"), 2.0f, 2.0f));
        checkNull("fractional node", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"node\":1.5}"), 2.0f, 2.0f));
        checkNull("string node", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"node\":\"0\"}"), 2.0f, 2.0f));
        checkNull("no node or xy", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\"}"), 2.0f, 2.0f));
        checkNull("only x", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"x\":10}"), 2.0f, 2.0f));
        checkNull("non-numeric x", UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"x\":\"abc\",\"y\":5}"), 2.0f, 2.0f));
        // A valid node cannot resolve when no tree was supplied.
        checkNull("null tree, node only", UiTreePrompt.resolvePoint(null,
                json("{\"action\":\"tap\",\"node\":0}"), 2.0f, 2.0f));
    }

    @TestHarness.Test
    public void testResolvePointXyOnlyScalesAsBefore() {
        UiTreePrompt tree = UiTreePrompt.parse(null);
        UiTreePrompt.ResolvedPoint point = UiTreePrompt.resolvePoint(tree,
                json("{\"action\":\"tap\",\"x\":512,\"y\":384}"), 2.0f, 2.5f);
        checkNotNull("resolved", point);
        checkFalse("not from node", point.fromNode);
        checkFalse("no node field -> not invalid", point.nodeInvalid);
        checkEquals("node index", -1, point.nodeIndex);
        checkEquals("scaled x", 1024.0f, point.x);
        checkEquals("scaled y", 960.0f, point.y);

        // Numeric strings stay accepted (same tolerance as JSONObject.getDouble).
        UiTreePrompt.ResolvedPoint strings = UiTreePrompt.resolvePoint(tree,
                json("{\"x\":\"100\",\"y\":\"50\"}"), 2.0f, 2.0f);
        checkNotNull("numeric strings resolved", strings);
        checkEquals("string x scaled", 200.0f, strings.x);
        checkEquals("string y scaled", 100.0f, strings.y);

        // Null tree with node + x/y falls back to x/y and flags the node.
        UiTreePrompt.ResolvedPoint fallback = UiTreePrompt.resolvePoint(null,
                json("{\"node\":0,\"x\":10,\"y\":20}"), 2.0f, 3.0f);
        checkNotNull("fallback without tree", fallback);
        checkFalse("not from node", fallback.fromNode);
        checkTrue("node invalid", fallback.nodeInvalid);
        checkEquals("fallback x", 20.0f, fallback.x);
        checkEquals("fallback y", 60.0f, fallback.y);
    }

    @TestHarness.Test
    public void testParseNodeIndexBounds() {
        checkEquals("zero", Integer.valueOf(0),
                UiTreePrompt.parseNodeIndex(json("{\"node\":0}")));
        checkEquals("max", Integer.valueOf(UiTreeJson.MAX_NODES - 1),
                UiTreePrompt.parseNodeIndex(json("{\"node\":199}")));
        checkNull("max+1", UiTreePrompt.parseNodeIndex(json("{\"node\":200}")));
        checkNull("negative", UiTreePrompt.parseNodeIndex(json("{\"node\":-1}")));
        checkNull("fractional", UiTreePrompt.parseNodeIndex(json("{\"node\":1.5}")));
        checkNull("string", UiTreePrompt.parseNodeIndex(json("{\"node\":\"3\"}")));
        checkNull("boolean", UiTreePrompt.parseNodeIndex(json("{\"node\":true}")));
        checkNull("null", UiTreePrompt.parseNodeIndex(json("{\"node\":null}")));
        checkNull("absent", UiTreePrompt.parseNodeIndex(json("{\"x\":1}")));
        checkNull("null action", UiTreePrompt.parseNodeIndex(null));
    }

    @TestHarness.Test
    public void testNumberHelper() {
        checkEquals("int", 12.0, UiTreePrompt.number(json("{\"x\":12}"), "x"));
        checkEquals("double", 12.5, UiTreePrompt.number(json("{\"x\":12.5}"), "x"));
        checkEquals("numeric string", 7.5,
                UiTreePrompt.number(json("{\"x\":\" 7.5 \"}"), "x"));
        checkNull("non-numeric string", UiTreePrompt.number(json("{\"x\":\"abc\"}"), "x"));
        checkNull("boolean", UiTreePrompt.number(json("{\"x\":true}"), "x"));
        checkNull("null value", UiTreePrompt.number(json("{\"x\":null}"), "x"));
        checkNull("absent", UiTreePrompt.number(json("{\"y\":1}"), "x"));
        checkNull("null object", UiTreePrompt.number(null, "x"));
    }
}
