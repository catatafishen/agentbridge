package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebPairingCodesTest {

    private MutableClock clock;
    private WebPairingCodes codes;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        codes = new WebPairingCodes(clock, new SecureRandom());
    }

    @Test
    void issuedCodeHasTheExpectedLengthAndNoAmbiguousCharacters() {
        String code = codes.issue();
        assertEquals(WebPairingCodes.CODE_LENGTH, code.length());
        assertTrue(code.matches("[ABCDEFGHJKMNPQRSTVWXYZ2-9]+"), code);
    }

    @Test
    void redeemingTheCodeSucceedsOnce() {
        String code = codes.issue();
        assertTrue(codes.redeem(code));
        assertFalse(codes.redeem(code), "a code is single-use");
        assertNull(codes.current());
    }

    @Test
    void codeTypedAsDisplayedIsAccepted() {
        String code = codes.issue();
        String typed = " " + WebPairingCodes.format(code).toLowerCase() + " ";
        assertTrue(codes.redeem(typed));
    }

    @Test
    void wrongCodeIsRejectedAndLeavesTheRealOneUsable() {
        String code = codes.issue();
        assertFalse(codes.redeem("AAAAAAAAAA"));
        assertTrue(codes.redeem(code));
    }

    @Test
    void codeIsDiscardedAfterTooManyWrongGuesses() {
        String code = codes.issue();
        for (int i = 0; i < WebPairingCodes.MAX_FAILED_ATTEMPTS; i++) {
            assertFalse(codes.redeem("WRONGWRONG"));
        }
        assertFalse(codes.redeem(code), "the code must not survive a guessing run");
    }

    @Test
    void usingTheCodeIsAnnouncedSoANewOneCanBeShown() {
        AtomicInteger consumed = new AtomicInteger();
        codes.onConsumed(consumed::incrementAndGet);
        String code = codes.issue();
        assertTrue(codes.redeem(code));
        assertEquals(1, consumed.get());
        assertFalse(codes.redeem(code));
        assertEquals(1, consumed.get(), "a code that is already gone is not announced again");
    }

    @Test
    void discardingTheCodeAfterTooManyGuessesIsAnnouncedOnce() {
        AtomicInteger consumed = new AtomicInteger();
        codes.onConsumed(consumed::incrementAndGet);
        codes.issue();
        for (int i = 0; i < WebPairingCodes.MAX_FAILED_ATTEMPTS - 1; i++) codes.redeem("WRONGWRONG");
        assertEquals(0, consumed.get(), "a wrong guess leaves the code usable");
        codes.redeem("WRONGWRONG");
        assertEquals(1, consumed.get());
    }

    @Test
    void aRemovedListenerIsNotCalled() {
        AtomicInteger consumed = new AtomicInteger();
        codes.onConsumed(consumed::incrementAndGet).run();
        assertTrue(codes.redeem(codes.issue()));
        assertEquals(0, consumed.get());
    }

    @Test
    void theListenerCanIssueTheNextCode() {
        // The lock is released before listeners run, so issuing from one does not deadlock.
        AtomicReference<String> next = new AtomicReference<>();
        codes.onConsumed(() -> next.set(codes.issue()));
        assertTrue(codes.redeem(codes.issue()));
        assertEquals(next.get(), codes.current());
    }

    @Test
    void codeExpires() {
        String code = codes.issue();
        clock.advance(WebPairingCodes.TTL);
        assertNull(codes.current());
        assertFalse(codes.redeem(code));
    }

    @Test
    void codeIsValidJustBeforeExpiry() {
        String code = codes.issue();
        clock.advance(WebPairingCodes.TTL.minusSeconds(1));
        assertEquals(code, codes.current());
    }

    @Test
    void issuingReplacesTheOutstandingCode() {
        String first = codes.issue();
        String second = codes.issue();
        assertNotEquals(first, second);
        assertFalse(codes.redeem(first));
        assertTrue(codes.redeem(second));
    }

    @Test
    void nothingIsRedeemableBeforeACodeIsIssued() {
        assertNull(codes.current());
        assertFalse(codes.redeem(""));
        assertFalse(codes.redeem(null));
    }

    @Test
    void formatSplitsTheCodeIntoTwoGroups() {
        assertEquals("ABCDE-FGHJK", WebPairingCodes.format("ABCDEFGHJK"));
    }

    @Test
    void pairingUrlCarriesTheCode() {
        String code = codes.issue();
        assertNotNull(code);
        assertEquals("https://10.0.0.5:9642/pair?code=" + code,
            WebPairingCodes.pairingUrl("https://10.0.0.5:9642", code));
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
