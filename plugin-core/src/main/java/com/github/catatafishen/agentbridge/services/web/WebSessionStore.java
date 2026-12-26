package com.github.catatafishen.agentbridge.services.web;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * The browsers that have been paired with the web UI.
 *
 * <p>Each paired browser holds a random session token in a cookie. Only the SHA-256 hash of a
 * token is kept, so reading the stored list does not let anyone impersonate a device. A session
 * that has not been used for {@link #IDLE_EXPIRY} is dropped.</p>
 */
public final class WebSessionStore {

    public static final Duration IDLE_EXPIRY = Duration.ofDays(90);

    /**
     * {@code lastSeen} is only written back when it moved by this much, so that an open event
     * stream does not rewrite the credential store on every request.
     */
    static final Duration LAST_SEEN_GRANULARITY = Duration.ofHours(12);

    private static final int TOKEN_BYTES = 32;
    private static final int DEVICE_ID_LENGTH = 12;

    /**
     * Where the session list is kept between IDE restarts.
     */
    public interface Persistence {
        @NotNull List<Session> load();

        void save(@NotNull List<Session> sessions);
    }

    /**
     * One paired browser.
     *
     * @param tokenHash hex SHA-256 of the session token
     * @param label     what the device called itself when pairing (derived from its user agent)
     * @param createdAt epoch milliseconds
     * @param lastSeen  epoch milliseconds
     */
    public record Session(@NotNull String tokenHash, @NotNull String label, long createdAt, long lastSeen) {

        /**
         * A short, non-secret identifier for showing and revoking the device.
         */
        public @NotNull String id() {
            return tokenHash.substring(0, Math.min(DEVICE_ID_LENGTH, tokenHash.length()));
        }
    }

    private final Persistence persistence;
    private final Clock clock;
    private final SecureRandom random;
    private @Nullable List<Session> sessions;

    public WebSessionStore(@NotNull Persistence persistence) {
        this(persistence, Clock.systemUTC(), new SecureRandom());
    }

    WebSessionStore(@NotNull Persistence persistence, @NotNull Clock clock, @NotNull SecureRandom random) {
        this.persistence = persistence;
        this.clock = clock;
        this.random = random;
    }

    /**
     * Registers a new device and returns the token to hand to it. The token is not retrievable later.
     */
    public synchronized @NotNull String create(@NotNull String label) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long now = clock.millis();
        List<Session> all = loaded();
        all.add(new Session(hash(token), label, now, now));
        persistence.save(List.copyOf(all));
        return token;
    }

    /**
     * Returns the session for {@code token}, or {@code null} if it is unknown, revoked or expired.
     */
    public synchronized @Nullable Session authenticate(@Nullable String token) {
        if (token == null || token.isEmpty()) return null;
        boolean changed = dropExpired();
        String tokenHash = hash(token);
        List<Session> all = loaded();
        int index = indexOf(all, tokenHash);
        Session found = index >= 0 ? all.get(index) : null;
        long now = clock.millis();
        if (found != null && now - found.lastSeen() >= LAST_SEEN_GRANULARITY.toMillis()) {
            found = new Session(found.tokenHash(), found.label(), found.createdAt(), now);
            all.set(index, found);
            changed = true;
        }
        if (changed) persistence.save(List.copyOf(all));
        return found;
    }

    /** The position of the session with {@code tokenHash}, or -1. Compares in constant time. */
    private static int indexOf(List<Session> sessions, String tokenHash) {
        for (int i = 0; i < sessions.size(); i++) {
            if (constantTimeEquals(sessions.get(i).tokenHash(), tokenHash)) return i;
        }
        return -1;
    }

    public synchronized @NotNull List<Session> list() {
        if (dropExpired()) persistence.save(List.copyOf(loaded()));
        return List.copyOf(loaded());
    }

    /**
     * Revokes the device with the given {@link Session#id()}.
     *
     * @return {@code true} if a device was removed
     */
    public synchronized boolean revoke(@NotNull String deviceId) {
        List<Session> all = loaded();
        boolean removed = all.removeIf(s -> s.id().equals(deviceId));
        if (removed) persistence.save(List.copyOf(all));
        return removed;
    }

    public synchronized void revokeAll() {
        loaded().clear();
        persistence.save(List.of());
    }

    private List<Session> loaded() {
        if (sessions == null) sessions = new ArrayList<>(persistence.load());
        return sessions;
    }

    private boolean dropExpired() {
        Instant cutoff = clock.instant().minus(IDLE_EXPIRY);
        return loaded().removeIf(s -> Instant.ofEpochMilli(s.lastSeen()).isBefore(cutoff));
    }

    static @NotNull String hash(@NotNull String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }
}
