/*
 * Pure-JVM unit tests for the local-feature LLM helpers ported from the local
 * Lineage ROM tree:
 *   - LLMClientService.parseIntentResponse(String): pre-flight intent check
 *     JSON parsing (task confirm dialog).
 *   - LLMClientService.ACTION_SCHEMA: constrained-decoding schema must allow
 *     ask_user and its question field.
 *   - LLMClientService.LLMDecision: the ASK kind/factory and field plumbing.
 *
 * Only pure Java/org.json is exercised; no Android runtime is needed.
 */
package com.android.aiphoneassistant;

import static com.android.aiphoneassistant.TestHarness.checkEquals;
import static com.android.aiphoneassistant.TestHarness.checkFalse;
import static com.android.aiphoneassistant.TestHarness.checkNotNull;
import static com.android.aiphoneassistant.TestHarness.checkNull;
import static com.android.aiphoneassistant.TestHarness.checkTrue;

public class LLMClientServiceLocalFeaturesTest {

    @TestHarness.Test
    public void testIntentResponseDefaultsOnNullEmptyMalformed() {
        LLMClientService.IntentCheck empty = LLMClientService.parseIntentResponse(null);
        checkFalse("null -> no confirm", empty.needsConfirmation);
        checkEquals("null question", "", empty.question);
        checkEquals("null plan", "", empty.plan);

        LLMClientService.IntentCheck blank = LLMClientService.parseIntentResponse("  \n\t ");
        checkFalse("blank -> no confirm", blank.needsConfirmation);
        checkEquals("blank question", "", blank.question);
        checkEquals("blank plan", "", blank.plan);

        LLMClientService.IntentCheck prose = LLMClientService.parseIntentResponse(
                "I think the task is clear enough to start.");
        checkFalse("prose -> no confirm", prose.needsConfirmation);
        checkEquals("prose question", "", prose.question);
        checkEquals("prose plan", "", prose.plan);

        LLMClientService.IntentCheck broken = LLMClientService.parseIntentResponse(
                "{\"needs_confirmation\": true, \"question\": ");
        checkFalse("broken JSON -> no confirm", broken.needsConfirmation);
        checkEquals("broken question", "", broken.question);
    }

    @TestHarness.Test
    public void testIntentResponseClearTask() {
        LLMClientService.IntentCheck clear = LLMClientService.parseIntentResponse(
                "{\"needs_confirmation\":false,\"question\":\"\","
                        + "\"plan\":\"1. Open Settings\\n2. Tap About\"}");
        checkFalse("clear needsConfirmation", clear.needsConfirmation);
        checkEquals("clear question", "", clear.question);
        checkEquals("clear plan", "1. Open Settings\n2. Tap About", clear.plan);
    }

    @TestHarness.Test
    public void testIntentResponseAmbiguousTaskTrimsFields() {
        LLMClientService.IntentCheck ambiguous = LLMClientService.parseIntentResponse(
                "{\"needs_confirmation\":true,"
                        + "\"question\":\"  Which video should I play?  \","
                        + "\"plan\":\"  1. Open Bilibili\\n2. Search  \"}");
        checkTrue("ambiguous needsConfirmation", ambiguous.needsConfirmation);
        checkEquals("trimmed question", "Which video should I play?", ambiguous.question);
        checkEquals("trimmed plan", "1. Open Bilibili\n2. Search", ambiguous.plan);
    }

    @TestHarness.Test
    public void testIntentResponseProseAndMultipleObjects() {
        LLMClientService.IntentCheck wrapped = LLMClientService.parseIntentResponse(
                "Sure, here is my check:\n{\"needs_confirmation\":true,"
                        + "\"question\":\"Which account?\",\"plan\":\"1. Open app\"}\nThanks.");
        checkTrue("wrapped needsConfirmation", wrapped.needsConfirmation);
        checkEquals("wrapped question", "Which account?", wrapped.question);
        checkEquals("wrapped plan", "1. Open app", wrapped.plan);

        // A reasoning model may quote an action example before the final
        // intent object; the object carrying needs_confirmation must win.
        LLMClientService.IntentCheck exampleFirst = LLMClientService.parseIntentResponse(
                "Example action: {\"action\":\"tap\",\"x\":1,\"y\":2}\n"
                        + "Final: {\"needs_confirmation\":true,\"question\":\"Which one?\","
                        + "\"plan\":\"1. Open app\"}");
        checkTrue("needs_confirmation object beats action example",
                exampleFirst.needsConfirmation);
        checkEquals("question from intent object", "Which one?", exampleFirst.question);

        // Of several intent objects (e.g. an echoed draft and the final one),
        // the last one wins.
        LLMClientService.IntentCheck lastWins = LLMClientService.parseIntentResponse(
                "{\"needs_confirmation\":true,\"question\":\"old\",\"plan\":\"old\"}\n"
                        + "{\"needs_confirmation\":false,\"question\":\"\",\"plan\":\"new\"}");
        checkFalse("last intent object wins", lastWins.needsConfirmation);
        checkEquals("last plan wins", "new", lastWins.plan);
    }

    @TestHarness.Test
    public void testIntentResponseEscapedAndBracesInStrings() {
        LLMClientService.IntentCheck escaped = LLMClientService.parseIntentResponse(
                "{\"needs_confirmation\":true,\"question\":\"Play \\\"{x}\\\"?\","
                        + "\"plan\":\"1. Type \\\"a { b } c\\\"\"}");
        checkTrue("escaped needsConfirmation", escaped.needsConfirmation);
        checkEquals("escaped question", "Play \"{x}\"?", escaped.question);
        checkEquals("braces in plan string", "1. Type \"a { b } c\"", escaped.plan);
    }

    @TestHarness.Test
    public void testIntentResponseFallbackObjectWithoutNeedsField() {
        LLMClientService.IntentCheck fallback = LLMClientService.parseIntentResponse(
                "{\"plan\":\"1. Open app\"}");
        checkFalse("missing needs_confirmation defaults false", fallback.needsConfirmation);
        checkEquals("fallback plan", "1. Open app", fallback.plan);
        checkEquals("fallback question", "", fallback.question);
    }

    @TestHarness.Test
    public void testActionSchemaAllowsAskUserAndQuestion() {
        String schema = LLMClientService.ACTION_SCHEMA;
        checkNotNull("schema not null", schema);
        checkTrue("enum includes ask_user", schema.contains("\"ask_user\""));
        checkTrue("properties include question", schema.contains("\"question\""));
        checkTrue("ask_user is inside the action enum",
                schema.contains("\"done\",\"ask_user\"]"));
        checkTrue("question is typed string", schema.contains("\"question\":{\"type\":\"string\"}"));
        checkTrue("still rejects unknown properties",
                schema.contains("\"additionalProperties\":false"));
        checkTrue("keeps existing drag action", schema.contains("\"drag\""));
        checkTrue("keeps existing double_tap action", schema.contains("\"double_tap\""));
    }

    @TestHarness.Test
    public void testAskDecisionFactoryAndHistoryEntry() {
        LLMClientService.LLMDecision ask = LLMClientService.LLMDecision.ask(
                "Which video?", "{\"action\":\"ask_user\",\"question\":\"Which video?\"}");
        checkEquals("kind ASK", LLMClientService.LLMDecision.Kind.ASK, ask.kind);
        checkEquals("question", "Which video?", ask.question);
        checkEquals("raw", "{\"action\":\"ask_user\",\"question\":\"Which video?\"}", ask.raw);
        checkNull("action null for ASK", ask.action);
        checkNull("steps null for ASK", ask.steps);
        checkNull("summary null for ASK", ask.summary);
        checkNull("historyEntry initially null", ask.historyEntry);

        LLMClientService.LLMDecision withEntry = ask.withHistoryEntry("ask_user: Which video?");
        checkEquals("kind preserved", LLMClientService.LLMDecision.Kind.ASK, withEntry.kind);
        checkEquals("question preserved", "Which video?", withEntry.question);
        checkEquals("history entry set", "ask_user: Which video?", withEntry.historyEntry);

        LLMClientService.LLMDecision none = LLMClientService.LLMDecision.none("raw");
        checkEquals("none kind", LLMClientService.LLMDecision.Kind.NONE, none.kind);
        checkNull("none question", none.question);

        LLMClientService.LLMDecision done = LLMClientService.LLMDecision.done("ok", "raw");
        checkEquals("done kind", LLMClientService.LLMDecision.Kind.DONE, done.kind);
        checkNull("done question", done.question);
        checkEquals("done summary", "ok", done.summary);
    }
}
