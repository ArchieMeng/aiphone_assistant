/*
 * Pure-JVM unit tests for the WP2 Step 2.4 hooks in LLMClientService:
 *   - ACTION_SCHEMA accepts an optional integer "node" index (0..199) while
 *     preserving ask_user/question and the other actions.
 *   - Screenshot downscale choice: remote 768px with a UI tree, 1024px
 *     without; on-device stays 768px.
 *   - buildInstructions() adds node-index guidance only when a UI tree is
 *     present; the screenshot-only instructions are unchanged.
 *   - buildUserPrompt() appends the compact UI-tree section (real-screen
 *     coordinates) in the right place only when the parsed tree is non-empty.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;

public class LLMClientServiceUiTreeTest {

    private static final String TREE_JSON = "{\"displayId\":0,\"width\":1080,\"height\":2400,"
            + "\"nodes\":["
            + "{\"i\":0,\"t\":\"Settings\",\"d\":\"\",\"c\":\"Button\","
            + "\"b\":[10,20,110,80],\"k\":true,\"e\":false,\"s\":false},"
            + "{\"i\":1,\"t\":\"\",\"d\":\"Search\",\"c\":\"EditText\","
            + "\"b\":[0,100,1080,220],\"k\":true,\"e\":true,\"s\":false}]}";

    @TestHarness.Test
    public void testActionSchemaIncludesOptionalNodeIndex() throws Exception {
        String schema = LLMClientService.ACTION_SCHEMA;
        checkTrue("node property present with bounds",
                schema.contains("\"node\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":199}"));
        // Still optional: only "action" is required and unknown properties are rejected.
        checkTrue("only action required", schema.contains("\"required\":[\"action\"]"));
        checkTrue("additionalProperties still false",
                schema.contains("\"additionalProperties\":false"));
        // Local-feature fields must survive the schema extension.
        checkTrue("ask_user preserved", schema.contains("\"ask_user\""));
        checkTrue("question preserved",
                schema.contains("\"question\":{\"type\":\"string\"}"));
        checkTrue("drag preserved", schema.contains("\"drag\""));
        checkTrue("double_tap preserved", schema.contains("\"double_tap\""));
        checkTrue("x/y coordinates preserved", schema.contains("\"x\":" + schemaCoord()));

        // Validate the whole schema as JSON produced for constrained decoding.
        JSONObject parsed = new JSONObject(schema);
        JSONObject props = parsed.getJSONObject("properties");
        JSONObject node = props.getJSONObject("node");
        checkEquals("node type", "integer", node.getString("type"));
        checkEquals("node minimum", 0, node.getInt("minimum"));
        checkEquals("node maximum", UiTreeJson.MAX_NODES - 1, node.getInt("maximum"));
        JSONArray required = parsed.getJSONArray("required");
        checkEquals("only one required field", 1, required.length());
        checkEquals("action required", "action", required.getString(0));
        JSONObject xy = props.getJSONObject("x");
        checkEquals("x max preserved", 1000, xy.getInt("maximum"));
    }

    private static String schemaCoord() {
        // Mirror the COORD constant value without exposing it.
        return "{\"type\":\"integer\",\"minimum\":0,\"maximum\":1000}";
    }

    @TestHarness.Test
    public void testScreenshotSizeChoice() {
        checkEquals("remote without tree keeps 1024",
                LLMClientService.MAX_IMAGE_SIZE,
                LLMClientService.chooseMaxImageSize(false, false));
        checkEquals("remote with tree drops to 768",
                LLMClientService.UI_TREE_MAX_IMAGE_SIZE,
                LLMClientService.chooseMaxImageSize(false, true));
        checkEquals("local without tree stays 768",
                LLMClientService.LOCAL_MAX_IMAGE_SIZE,
                LLMClientService.chooseMaxImageSize(true, false));
        checkEquals("local with tree stays 768",
                LLMClientService.LOCAL_MAX_IMAGE_SIZE,
                LLMClientService.chooseMaxImageSize(true, true));
        checkEquals("remote no-tree constant", 1024, LLMClientService.MAX_IMAGE_SIZE);
        checkEquals("UI-tree constant", 768, LLMClientService.UI_TREE_MAX_IMAGE_SIZE);
        checkEquals("local constant", 768, LLMClientService.LOCAL_MAX_IMAGE_SIZE);
    }

    @TestHarness.Test
    public void testInstructionsScreenshotOnlyUnchanged() {
        String plain = LLMClientService.buildInstructions(false, false, false);
        checkTrue("keeps image pixel coordinate wording",
                plain.contains("Coordinates are image pixels."));
        checkFalse("no UI tree section", plain.contains("UI TREE"));
        checkFalse("no node preference", plain.contains("\"node\""));
        checkTrue("ask_user still documented", plain.contains("ask_user"));
        checkTrue("done still documented", plain.contains("\"done\""));
        checkTrue("on-device normalised wording preserved",
                LLMClientService.buildInstructions(true, false, false)
                        .contains("Coordinates are normalized to 0-1000"));
        checkTrue("strong variant preserved",
                LLMClientService.buildInstructions(false, true, false)
                        .contains("STRONG escalation model"));
    }

    @TestHarness.Test
    public void testInstructionsWithUiTreePreferNodeIndex() {
        String withTree = LLMClientService.buildInstructions(false, false, true);
        checkTrue("mentions UI tree", withTree.contains("UI TREE"));
        checkTrue("shows node tap form", withTree.contains("{\"action\":\"tap\",\"node\":N}"));
        checkTrue("explains real screen pixels",
                withTree.contains("REAL screen pixels"));
        checkTrue("explains x/y fallback", withTree.contains("x/y image pixels"));
        checkTrue("keeps ask_user", withTree.contains("ask_user"));
        // Also present for normalized-coordinate (on-device) rounds.
        checkTrue("normalised + tree keeps both",
                LLMClientService.buildInstructions(true, false, true)
                        .contains("UI TREE"));
    }

    @TestHarness.Test
    public void testUserPromptAppendsTreeSectionWhenNonEmpty() {
        UiTreePrompt tree = UiTreePrompt.parse(TREE_JSON);
        String prompt = LLMClientService.buildUserPrompt("Open settings", "be quick",
                768, 1024, Arrays.asList("tap (10, 20)"), Arrays.asList("Opened Settings"),
                tree);
        StringBuilder expected = new StringBuilder();
        expected.append("Screenshot: 768x1024 px. Task: \"Open settings\"\n")
                .append("User's extra notes (must follow): be quick\n")
                .append("Done so far (oldest first):\n")
                .append("1. tap (10, 20)\n")
                .append("Do not repeat an action that did not help.\n")
                .append("Device observations:\n")
                .append("- Opened Settings\n")
                .append(UiTreePrompt.HEADER).append('\n')
                .append("[0] text=\"Settings\" class=Button bounds=[10,20][110,80] clickable\n")
                .append("[1] desc=\"Search\" class=EditText bounds=[0,100][1080,220]")
                .append(" clickable editable\n")
                .append("Next action JSON:");
        checkEquals("full prompt", expected.toString(), prompt);
        checkTrue("tree before Next action JSON",
                prompt.indexOf(UiTreePrompt.HEADER) < prompt.indexOf("Next action JSON:"));
    }

    @TestHarness.Test
    public void testUserPromptOmitsTreeSectionWhenEmptyOrNull() {
        String noTree = LLMClientService.buildUserPrompt("Task", "", 1024, 1024,
                null, null, null);
        checkFalse("null tree omitted", noTree.contains("UI tree"));
        checkFalse("null tree header omitted", noTree.contains(UiTreePrompt.HEADER));
        checkTrue("still ends with next action", noTree.endsWith("Next action JSON:"));

        UiTreePrompt empty = UiTreePrompt.parse("{\"displayId\":0,\"nodes\":[]}");
        String emptyTree = LLMClientService.buildUserPrompt("Task", "", 1024, 1024,
                null, null, empty);
        checkFalse("empty tree omitted", emptyTree.contains("UI tree"));
        checkEquals("empty tree equals no tree", noTree, emptyTree);
    }

    @TestHarness.Test
    public void testDefaultUseUiTreePrefConstant() {
        checkEquals("pref key", "use_ui_tree", LLMClientService.KEY_USE_UI_TREE);
        checkTrue("default enabled", LLMClientService.DEFAULT_USE_UI_TREE);
    }
}
