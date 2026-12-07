package com.github.catatafishen.agentbridge.psi.tools.infrastructure;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionRunner;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NestedSessionReplyTest {

    private static NestedSessionRunner.Result completed(NestedSessionRunner.Usage usage) {
        return new NestedSessionRunner.Result(NestedSessionRunner.Status.COMPLETED, "answer", null, usage);
    }

    @Test
    void anAnswerWithoutUsageIsReturnedUnchanged() {
        assertEquals("answer", NestedSessionReply.finished(completed(null)));
    }

    @Test
    void theUsageFooterShowsContextShareTokensAndCost() {
        var usage = new NestedSessionRunner.Usage(1200, 300, 250_000L, 1_000_000L, 0.05);

        String reply = NestedSessionReply.finished(completed(usage));

        assertEquals("""
                answer

                [Nested session usage] context 250000 of 1000000 tokens (25%), input 1200, output 300, cost 0.0500 USD""",
            reply);
    }

    @Test
    void fieldsTheAgentDidNotReportAreLeftOut() {
        var usage = new NestedSessionRunner.Usage(null, null, 500L, null, null);

        assertEquals("\n\n[Nested session usage] context 500 tokens", NestedSessionReply.usage(usage));
    }

    @Test
    void aWindowWithoutUsedTokensIsStillShown() {
        var usage = new NestedSessionRunner.Usage(null, null, null, 200_000L, null);

        assertEquals("\n\n[Nested session usage] context window 200000 tokens", NestedSessionReply.usage(usage));
    }

    @Test
    void aZeroWindowDoesNotDivideByZero() {
        var usage = new NestedSessionRunner.Usage(null, null, 5L, 0L, null);

        assertEquals("\n\n[Nested session usage] context 5 tokens", NestedSessionReply.usage(usage));
    }

    @Test
    void anErrorReplyAlsoCarriesTheUsage() {
        var usage = new NestedSessionRunner.Usage(null, null, 10L, 100L, null);
        var result = new NestedSessionRunner.Result(NestedSessionRunner.Status.TIMED_OUT, "part",
            "too slow", usage);

        String reply = NestedSessionReply.finished(result);

        assertTrue(reply.startsWith("Error: too slow\n\nPartial answer:\npart"));
        assertTrue(reply.endsWith("context 10 of 100 tokens (10%)"));
    }
}
