/*
 * Pure-JVM unit tests for LLMClientService.extractDecisionJson(String).
 *
 * The extractor scans a model reply with a string- and escape-aware balanced
 * brace scan, trying each top-level {...} candidate with org.json. It prefers
 * the LAST valid object that has "action" or "steps" (so few-shot examples in
 * reasoning prose do not win), falling back to the last valid object when none
 * looks like a decision, and to null when no valid object exists.
 *
 * org.json comes from the pinned Maven artifact org.json:json:20240303 (see
 * tools/run-tests.sh). Its JSONTokener is lenient on some inputs (single quotes,
 * unquoted keys, trailing commas), so tests use unambiguously invalid payloads
 * for the fallback cases.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkNotNull;
import static com.android.aiphoneassistant.TestHarness.checkNull;

import org.json.JSONArray;
import org.json.JSONObject;

public class LLMClientServiceExtractTest {

    @TestHarness.Test
    public void testNullEmptyAndNoJson() {
        checkNull("null response", LLMClientService.extractDecisionJson(null));
        checkNull("empty response", LLMClientService.extractDecisionJson(""));
        checkNull("whitespace only", LLMClientService.extractDecisionJson("   \n\t  "));
        checkNull("plain prose", LLMClientService.extractDecisionJson("I cannot help with that."));
        checkNull("no braces", LLMClientService.extractDecisionJson("action: tap"));
        checkNull("empty array", LLMClientService.extractDecisionJson("[]"));
    }

    @TestHarness.Test
    public void testInvalidJsonFallbackToNull() {
        String[] invalid = {
                "{not json}",
                "{\"action\": }",
                "{,}",
                "{{}}",
                "}{",
                "{\"action\":\"tap\"", // unclosed object at end of response
        };
        for (String response : invalid) {
            checkNull("invalid only: " + response, LLMClientService.extractDecisionJson(response));
        }
    }

    @TestHarness.Test
    public void testSimpleDecisionObject() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":120,\"y\":340}");
        checkNotNull("result", o);
        checkEquals("action", "tap", o.optString("action"));
        checkEquals("x", 120, o.optInt("x"));
        checkEquals("y", 340, o.optInt("y"));
    }

    @TestHarness.Test
    public void testProseBeforeAndAfter() {
        JSONObject pretty = LLMClientService.extractDecisionJson(
                "Here is the action:\n{\n  \"action\": \"open_app\",\n  \"app\": \"Settings\"\n}\n"
                        + "That should open it.");
        checkNotNull("pretty-printed result", pretty);
        checkEquals("action", "open_app", pretty.optString("action"));
        checkEquals("app", "Settings", pretty.optString("app"));

        JSONObject inline = LLMClientService.extractDecisionJson(
                "Sure! {\"action\":\"tap\",\"x\":10,\"y\":20} Done.");
        checkNotNull("inline result", inline);
        checkEquals("inline action", "tap", inline.optString("action"));
        checkEquals("inline x", 10, inline.optInt("x"));

        JSONObject quotedProse = LLMClientService.extractDecisionJson(
                "The model said \"Sure\" then {\"action\":\"tap\",\"x\":1}");
        checkNotNull("quoted prose result", quotedProse);
        checkEquals("quoted prose action", "tap", quotedProse.optString("action"));
    }

    @TestHarness.Test
    public void testNestedObjectsAndArrays() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "{\"action\":\"open_app\",\"meta\":{\"a\":{\"b\":[1,2,{\"c\":\"deep\"}]}},\"x\":5}");
        checkNotNull("result", o);
        checkEquals("action", "open_app", o.optString("action"));
        checkEquals("x", 5, o.optInt("x"));
        JSONObject meta = o.optJSONObject("meta");
        checkNotNull("meta", meta);
        JSONObject a = meta.optJSONObject("a");
        checkNotNull("meta.a", a);
        JSONArray b = a.optJSONArray("b");
        checkNotNull("meta.a.b", b);
        checkEquals("b length", 3, b.length());
        checkEquals("b[0]", 1, b.optInt(0));
        checkEquals("b[1]", 2, b.optInt(1));
        checkEquals("b[2].c", "deep", b.optJSONObject(2).optString("c"));

        JSONObject nestedBeforeAction = LLMClientService.extractDecisionJson(
                "{\"meta\":{\"x\":1},\"action\":\"tap\",\"x\":2}");
        checkNotNull("nested-before-action result", nestedBeforeAction);
        checkEquals("top-level x wins over meta.x", 2, nestedBeforeAction.optInt("x"));
    }

    @TestHarness.Test
    public void testEscapedQuotesAndBackslashesInStrings() {
        JSONObject quotes = LLMClientService.extractDecisionJson(
                "{\"action\":\"text_input\",\"text\":\"He said \\\"hello\\\" and left\",\"x\":1}");
        checkNotNull("escaped quotes result", quotes);
        checkEquals("action", "text_input", quotes.optString("action"));
        checkEquals("decoded text", "He said \"hello\" and left", quotes.optString("text"));
        checkEquals("x", 1, quotes.optInt("x"));

        JSONObject mixed = LLMClientService.extractDecisionJson(
                "{\"action\":\"text_input\",\"text\":\"path C:\\\\tmp {x} says \\\"hi\\\"\",\"x\":1}");
        checkNotNull("backslash + quote result", mixed);
        checkEquals("decoded backslashes/quotes/brace", "path C:\\tmp {x} says \"hi\"",
                mixed.optString("text"));

        JSONObject trailingBackslash = LLMClientService.extractDecisionJson(
                "{\"action\":\"text_input\",\"text\":\"trailing\\\\\"}");
        checkNotNull("trailing backslash result", trailingBackslash);
        checkEquals("escaped backslash before closing quote", "trailing\\",
                trailingBackslash.optString("text"));
    }

    @TestHarness.Test
    public void testBracesInsideStringsIgnored() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "{\"action\":\"text_input\",\"text\":\"a { b } c\",\"meta\":{\"k\":\"v\"}}");
        checkNotNull("result", o);
        checkEquals("text with braces", "a { b } c", o.optString("text"));
        checkEquals("meta.k", "v", o.optJSONObject("meta").optString("k"));

        JSONObject braceName = LLMClientService.extractDecisionJson(
                "{\"action\":\"text_input\",\"text\":\"{action}\",\"x\":1}");
        checkNotNull("brace-name result", braceName);
        checkEquals("text {action}", "{action}", braceName.optString("text"));
    }

    @TestHarness.Test
    public void testMultipleObjectsPrefersLastDecision() {
        JSONObject twoActions = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":1} {\"action\":\"scroll\",\"deltaY\":100}");
        checkNotNull("two actions result", twoActions);
        checkEquals("last action wins", "scroll", twoActions.optString("action"));
        checkEquals("deltaY", 100, twoActions.optInt("deltaY"));
        checkFalse("first action field dropped", twoActions.has("x"));

        JSONObject inArray = LLMClientService.extractDecisionJson(
                "[{\"action\":\"tap\",\"x\":1},{\"action\":\"done\",\"summary\":\"ok\"}]");
        checkNotNull("array result", inArray);
        checkEquals("last object in array wins", "done", inArray.optString("action"));
        checkEquals("summary", "ok", inArray.optString("summary"));
    }

    @TestHarness.Test
    public void testProseWithExampleThenFinalDecision() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "He said \"ok\". Example: {\"action\":\"tap\",\"x\":1} "
                        + "final: {\"action\":\"done\",\"summary\":\"finished\"}");
        checkNotNull("result", o);
        checkEquals("final action", "done", o.optString("action"));
        checkEquals("summary", "finished", o.optString("summary"));

        JSONObject o2 = LLMClientService.extractDecisionJson(
                "For example {\"action\":\"tap\",\"x\":1} but actually "
                        + "{\"action\":\"done\",\"summary\":\"finished\"}");
        checkNotNull("example result", o2);
        checkEquals("actual action", "done", o2.optString("action"));
    }

    @TestHarness.Test
    public void testActionOrStepsPreferredOverLaterNonDecisionObject() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":1} {\"note\":\"not a decision\"}");
        checkNotNull("action result", o);
        checkEquals("action object preferred over later note", "tap", o.optString("action"));
        checkFalse("later note object not returned", o.has("note"));

        JSONObject s = LLMClientService.extractDecisionJson(
                "{\"steps\":[{\"action\":\"tap\",\"x\":1}]} {\"note\":\"after\"}");
        checkNotNull("steps result", s);
        checkNotNull("steps array present", s.optJSONArray("steps"));
        checkEquals("steps length", 1, s.optJSONArray("steps").length());
        checkFalse("trailing note not in result", s.has("note"));
    }

    @TestHarness.Test
    public void testLastValidFallbackWhenNoDecision() {
        JSONObject last = LLMClientService.extractDecisionJson("{\"foo\":1} {\"bar\":2}");
        checkNotNull("last valid result", last);
        checkEquals("last valid bar", 2, last.optInt("bar"));
        checkFalse("earlier valid not returned", last.has("foo"));

        JSONObject wrapper = LLMClientService.extractDecisionJson(
                "{\"wrapper\":{\"action\":\"tap\"}}");
        checkNotNull("wrapper result", wrapper);
        checkNotNull("wrapper object", wrapper.optJSONObject("wrapper"));
        checkEquals("nested action inside wrapper", "tap",
                wrapper.optJSONObject("wrapper").optString("action"));
        checkFalse("top-level action absent", wrapper.has("action"));

        JSONObject empty = LLMClientService.extractDecisionJson("{}");
        checkNotNull("empty object is a valid fallback", empty);
        checkEquals("empty object length", 0, empty.length());
    }

    @TestHarness.Test
    public void testStepsDecisionObject() {
        JSONObject o = LLMClientService.extractDecisionJson(
                "{\"steps\":[{\"action\":\"tap\",\"x\":1,\"y\":2},"
                        + "{\"action\":\"wait\",\"durationMs\":500}]}");
        checkNotNull("steps result", o);
        JSONArray steps = o.optJSONArray("steps");
        checkNotNull("steps array", steps);
        checkEquals("steps length", 2, steps.length());
        JSONObject step0 = steps.optJSONObject(0);
        checkNotNull("step0", step0);
        checkEquals("step0 action", "tap", step0.optString("action"));
        checkEquals("step0 x", 1, step0.optInt("x"));
        checkEquals("step0 y", 2, step0.optInt("y"));
        JSONObject step1 = steps.optJSONObject(1);
        checkNotNull("step1", step1);
        checkEquals("step1 action", "wait", step1.optString("action"));
        checkEquals("step1 durationMs", 500, step1.optInt("durationMs"));

        JSONObject both = LLMClientService.extractDecisionJson(
                "{\"steps\":[],\"action\":\"tap\"}");
        checkNotNull("empty steps + action result", both);
        checkNotNull("empty steps array preserved", both.optJSONArray("steps"));
        checkEquals("empty steps length", 0, both.optJSONArray("steps").length());
        checkEquals("action alongside empty steps", "tap", both.optString("action"));
    }

    @TestHarness.Test
    public void testNestedActionDoesNotShadowTopLevelDecision() {
        JSONObject top = LLMClientService.extractDecisionJson(
                "{\"wrapper\":{\"action\":\"tap\"},\"action\":\"done\"}");
        checkNotNull("top action result", top);
        checkEquals("top-level action wins", "done", top.optString("action"));

        JSONObject later = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":1,\"meta\":{\"action\":\"done\"}} "
                        + "{\"action\":\"wait\",\"durationMs\":800}");
        checkNotNull("later decision result", later);
        checkEquals("last top-level decision", "wait", later.optString("action"));
        checkEquals("durationMs", 800, later.optInt("durationMs"));
    }

    @TestHarness.Test
    public void testInvalidJsonAmongValidObjects() {
        JSONObject leadingInvalid = LLMClientService.extractDecisionJson(
                "{not json} {\"action\":\"done\",\"summary\":\"ok\"}");
        checkNotNull("leading invalid result", leadingInvalid);
        checkEquals("valid object after invalid leading object", "done",
                leadingInvalid.optString("action"));

        JSONObject trailingBroken = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":1} {broken");
        checkNotNull("trailing unavailable result", trailingBroken);
        checkEquals("unclosed trailing object ignored", "tap",
                trailingBroken.optString("action"));

        JSONObject trailingInvalid = LLMClientService.extractDecisionJson(
                "{\"action\":\"tap\",\"x\":1} {not json}");
        checkNotNull("trailing invalid result", trailingInvalid);
        checkEquals("invalid trailing object ignored", "tap",
                trailingInvalid.optString("action"));
    }

    @TestHarness.Test
    public void testUnicodeAndQuotedSummary() {
        JSONObject unicode = LLMClientService.extractDecisionJson(
                "{\"action\":\"done\",\"summary\":\"已完成\"}");
        checkNotNull("unicode result", unicode);
        checkEquals("unicode summary", "已完成", unicode.optString("summary"));

        JSONObject quoted = LLMClientService.extractDecisionJson(
                "{\"action\":\"done\",\"summary\":\"say \\\"hi\\\"\"}");
        checkNotNull("quoted summary result", quoted);
        checkEquals("quoted summary", "say \"hi\"", quoted.optString("summary"));
    }
}
