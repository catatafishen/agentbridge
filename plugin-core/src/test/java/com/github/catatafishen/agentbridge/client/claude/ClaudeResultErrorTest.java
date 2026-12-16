package com.github.catatafishen.agentbridge.client.claude;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeResultErrorTest {

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Nested
    class IsFailed {

        @Test
        void aSuccessIsNot() {
            assertFalse(ClaudeResultError.isFailed(json("""
                {"type":"result","subtype":"success","is_error":false,"result":"OK"}
                """)));
        }

        @Test
        void isErrorMarksATurnWhoseSubtypeSaysSuccess() {
            assertTrue(ClaudeResultError.isFailed(json("""
                {"type":"result","subtype":"success","is_error":true,"terminal_reason":"api_error"}
                """)));
        }

        @Test
        void anErrorSubtypeIsFailedWithoutIsError() {
            assertTrue(ClaudeResultError.isFailed(json("""
                {"type":"result","subtype":"error_max_turns"}
                """)));
        }

        @Test
        void anIsErrorThatIsNotABooleanIsIgnored() {
            assertFalse(ClaudeResultError.isFailed(json("""
                {"type":"result","subtype":"success","is_error":"true"}
                """)));
        }
    }

    @Nested
    class Describe {

        @Test
        void isTheResultText() {
            assertEquals("Fable 5.2 requires usage credits.", ClaudeResultError.describe(json("""
                {"is_error":true,"result":" Fable 5.2 requires usage credits. ","api_error":"model_requires_usage_credits"}
                """)));
        }

        @Test
        void isTheErrorFieldWhenTheResultIsBlank() {
            assertEquals("Something went wrong", ClaudeResultError.describe(json("""
                {"subtype":"error","result":"","error":{"message":"Something went wrong"}}
                """)));
        }

        @Test
        void isTheApiErrorWhenNothingElseSaysMore() {
            assertEquals("overloaded_error", ClaudeResultError.describe(json("""
                {"is_error":true,"api_error":"overloaded_error"}
                """)));
        }

        @Test
        void namesTheTerminalReasonAsALastResort() {
            assertEquals("The Claude CLI ended the turn with an error (max_turns).", ClaudeResultError.describe(json("""
                {"subtype":"error_max_turns","is_error":true,"terminal_reason":"max_turns"}
                """)));
        }

        @Test
        void namesTheSubtypeWithoutATerminalReason() {
            assertEquals("The Claude CLI ended the turn with an error (error_during_execution).",
                ClaudeResultError.describe(json("""
                    {"subtype":"error_during_execution"}
                    """)));
        }

        @Test
        void saysSoWhenTheResultNamesNothing() {
            assertEquals("The Claude CLI ended the turn with an error.", ClaudeResultError.describe(json("""
                {"is_error":true}
                """)));
        }
    }

    @Nested
    class IsApiErrorNotice {

        @Test
        void isTheCliMessageMarkedAsAnApiError() {
            assertTrue(ClaudeResultError.isApiErrorNotice(json("""
                {"type":"assistant","is_api_error_message":true,"message":{"model":"<synthetic>"}}
                """)));
        }

        @Test
        void isAMessageWithAnErrorName() {
            assertTrue(ClaudeResultError.isApiErrorNotice(json("""
                {"type":"assistant","error":"rate_limit","message":{"model":"<synthetic>"}}
                """)));
        }

        @Test
        void isNotTheModelsAnswer() {
            assertFalse(ClaudeResultError.isApiErrorNotice(json("""
                {"type":"assistant","message":{"model":"claude-haiku-5-5","content":[{"type":"text","text":"OK"}]}}
                """)));
        }
    }

    @Nested
    class IsAuthFailure {

        @Test
        void aRefusalWithAStatusIsNotOneBecauseItsTextMentions401() {
            assertFalse(ClaudeResultError.isAuthFailure(json("""
                {"is_error":true,"api_error_status":429,"api_error_type":"rate_limit_error"}
                """), "Rate limited (request req_01XYZ401). Unauthorized use is not the cause."));
        }

        @Test
        void aStatusOf401IsOne() {
            assertTrue(ClaudeResultError.isAuthFailure(json("""
                {"is_error":true,"api_error_status":401}
                """), "Invalid credentials"));
        }

        @Test
        void anAuthenticationErrorTypeIsOne() {
            assertTrue(ClaudeResultError.isAuthFailure(json("""
                {"is_error":true,"api_error_status":403,"api_error_type":"authentication_error"}
                """), "OAuth token has been revoked"));
        }

        @Test
        void withoutAStatusTheTextDecides() {
            JsonObject result = json("""
                {"is_error":true}
                """);
            assertTrue(ClaudeResultError.isAuthFailure(result, "Invalid API key · Please run /login"));
            assertFalse(ClaudeResultError.isAuthFailure(result, "Overloaded"));
        }
    }

    @Nested
    class IsApiError {

        @Test
        void aResultWithAnApiStatusIsOne() {
            assertTrue(ClaudeResultError.isApiError(json("""
                {"is_error":true,"api_error_status":429,"api_error_code":"credits_required"}
                """)));
        }

        @Test
        void aResultWithoutAStatusIsNot() {
            assertFalse(ClaudeResultError.isApiError(json("""
                {"subtype":"error_during_execution","is_error":true}
                """)));
        }

        @Test
        void aStatusThatIsNotANumberIsIgnored() {
            assertFalse(ClaudeResultError.isApiError(json("""
                {"is_error":true,"api_error_status":"429"}
                """)));
        }
    }

    @Nested
    class NoticeText {

        @Test
        void joinsTheTextBlocks() {
            assertEquals("Output limit reached.", ClaudeResultError.noticeText(json("""
                {"message":{"content":[{"type":"text","text":"Output "},{"type":"text","text":"limit reached."}]}}
                """)));
        }

        @Test
        void isNullWithoutText() {
            assertNull(ClaudeResultError.noticeText(json("""
                {"message":{"content":[]}}
                """)));
        }
    }

    @Nested
    class Run {

        @Test
        void aFailedResultHidesTheNotice() {
            ClaudeResultError.Run run = new ClaudeResultError.Run();
            run.onNotice("Fable 5.2 requires usage credits.");
            run.onResult("Fable 5.2 requires usage credits.");
            assertEquals("Fable 5.2 requires usage credits.", run.failure());
            assertNull(run.unreportedNotice());
        }

        @Test
        void aRunThatDoesNotFailShowsTheNotice() {
            ClaudeResultError.Run run = new ClaudeResultError.Run();
            run.onNotice("Output limit reached.");
            run.onResult(null);
            assertNull(run.failure());
            assertEquals("Output limit reached.", run.unreportedNotice());
        }

        @Test
        void aLaterSuccessfulResultClearsAFailure() {
            ClaudeResultError.Run run = new ClaudeResultError.Run();
            run.onResult("Overloaded");
            run.onResult(null);
            assertNull(run.failure());
        }
    }
}
