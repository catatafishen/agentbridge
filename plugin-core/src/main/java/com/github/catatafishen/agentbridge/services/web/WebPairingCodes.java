package com.github.catatafishen.agentbridge.services.web;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Issues and redeems the one-time code that pairs a browser with the web UI.
 *
 * <p>The code is shown in the IDE (as text and inside a QR code URL), so knowing it proves the
 * person has access to the IDE. Only one code is outstanding at a time. A code is single-use,
 * expires after {@link #TTL}, and is discarded after {@link #MAX_FAILED_ATTEMPTS} wrong guesses so
 * that its ~49 bits cannot be searched over the network.</p>
 */
public final class WebPairingCodes {

    public static final Duration TTL = Duration.ofMinutes(10);
    static final int MAX_FAILED_ATTEMPTS = 5;
    static final int CODE_LENGTH = 10;

    /**
     * No 0/O, 1/I/L or U, so a code read off a screen and typed on a phone is unambiguous.
     */
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ23456789";

    private final Clock clock;
    private final SecureRandom random;

    private final List<Runnable> consumedListeners = new CopyOnWriteArrayList<>();

    private @Nullable String code;
    private @Nullable Instant expiresAt;
    private int failedAttempts;

    public WebPairingCodes() {
        this(Clock.systemUTC(), new SecureRandom());
    }

    WebPairingCodes(@NotNull Clock clock, @NotNull SecureRandom random) {
        this.clock = clock;
        this.random = random;
    }

    /**
     * Issues a new code, replacing any outstanding one.
     */
    public synchronized @NotNull String issue() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        code = sb.toString();
        expiresAt = clock.instant().plus(TTL);
        failedAttempts = 0;
        return code;
    }

    /**
     * Returns the outstanding code if it is still valid, otherwise {@code null}.
     */
    public synchronized @Nullable String current() {
        return isOutstanding() ? code : null;
    }

    /**
     * Calls {@code listener} each time the outstanding code is used up before it expires: redeemed,
     * or discarded after too many wrong guesses. Whoever shows the code then shows a new one.
     * Expiry is not announced; check {@link #current()}.
     *
     * <p>The listener runs on the thread that redeemed the code, outside this object's lock.</p>
     *
     * @return removes the listener
     */
    public @NotNull Runnable onConsumed(@NotNull Runnable listener) {
        consumedListeners.add(listener);
        return () -> consumedListeners.remove(listener);
    }

    /**
     * Consumes the outstanding code when {@code candidate} matches it.
     *
     * @return {@code true} if the candidate was the valid code; the code cannot be used again
     */
    public boolean redeem(@Nullable String candidate) {
        RedeemResult result = tryRedeem(candidate);
        if (result.consumed()) {
            for (Runnable listener : consumedListeners) listener.run();
        }
        return result.matched();
    }

    private record RedeemResult(boolean matched, boolean consumed) {
    }

    private synchronized RedeemResult tryRedeem(@Nullable String candidate) {
        String expected = current();
        if (expected == null || candidate == null) return new RedeemResult(false, false);
        boolean matches = MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.US_ASCII),
            normalize(candidate).getBytes(StandardCharsets.US_ASCII));
        if (matches) {
            discard();
            return new RedeemResult(true, true);
        }
        failedAttempts++;
        if (failedAttempts < MAX_FAILED_ATTEMPTS) return new RedeemResult(false, false);
        discard();
        return new RedeemResult(false, true);
    }

    /**
     * Formats a code for display as two groups, e.g. {@code ABCDE-FGHJK}.
     */
    public static @NotNull String format(@NotNull String code) {
        int half = code.length() / 2;
        return code.substring(0, half) + "-" + code.substring(half);
    }

    /**
     * The link a QR code carries: opening it on a device pairs that device.
     *
     * @param baseUrl the server's address without a trailing slash, e.g. {@code https://192.168.1.5:9642}
     */
    public static @NotNull String pairingUrl(@NotNull String baseUrl, @NotNull String code) {
        return baseUrl + WebAuth.PAIR_PATH + "?code=" + code;
    }

    /**
     * Strips separators and whitespace and upper-cases, so a code typed as shown still matches.
     */
    static @NotNull String normalize(@NotNull String candidate) {
        StringBuilder sb = new StringBuilder(candidate.length());
        for (char c : candidate.toUpperCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    private boolean isOutstanding() {
        return code != null && expiresAt != null && clock.instant().isBefore(expiresAt);
    }

    private void discard() {
        code = null;
        expiresAt = null;
        failedAttempts = 0;
    }
}
