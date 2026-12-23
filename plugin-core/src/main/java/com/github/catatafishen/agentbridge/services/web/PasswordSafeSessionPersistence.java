package com.github.catatafishen.agentbridge.services.web;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the paired-device list in the IDE's credential store, one entry per project, so it
 * survives restarts without being written into the project directory.
 *
 * <p>Must not be called on the UI thread: the credential store can block on the OS keychain.</p>
 */
public final class PasswordSafeSessionPersistence implements WebSessionStore.Persistence {

    private static final Logger LOG = Logger.getInstance(PasswordSafeSessionPersistence.class);
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<StoredSession>>() {
    }.getType();
    private static final String SERVICE_PREFIX = "AgentBridge/WebSessions/";
    private static final String USER_NAME = "web-sessions";

    private final CredentialAttributes attributes;

    public PasswordSafeSessionPersistence(@NotNull String projectLocationHash) {
        this.attributes = new CredentialAttributes(SERVICE_PREFIX + projectLocationHash);
    }

    @Override
    public @NotNull List<WebSessionStore.Session> load() {
        Credentials credentials = PasswordSafe.getInstance().get(attributes);
        String json = credentials != null ? credentials.getPasswordAsString() : null;
        if (json == null || json.isEmpty()) return List.of();
        return parse(json);
    }

    @Override
    public void save(@NotNull List<WebSessionStore.Session> sessions) {
        PasswordSafe.getInstance().set(attributes, new Credentials(USER_NAME, serialize(sessions)));
    }

    static @NotNull String serialize(@NotNull List<WebSessionStore.Session> sessions) {
        List<StoredSession> stored = new ArrayList<>(sessions.size());
        for (WebSessionStore.Session s : sessions) {
            stored.add(new StoredSession(s.tokenHash(), s.label(), s.createdAt(), s.lastSeen()));
        }
        return GSON.toJson(stored, LIST_TYPE);
    }

    /**
     * Parses a stored list. An unreadable list yields no sessions, which forces every device to
     * pair again: the safe outcome when the stored state cannot be trusted.
     */
    static @NotNull List<WebSessionStore.Session> parse(@NotNull String json) {
        List<StoredSession> stored;
        try {
            stored = GSON.fromJson(json, LIST_TYPE);
        } catch (JsonSyntaxException e) {
            LOG.warn("Stored web sessions are unreadable; all devices must pair again", e);
            return List.of();
        }
        if (stored == null) return List.of();
        List<WebSessionStore.Session> sessions = new ArrayList<>(stored.size());
        for (StoredSession s : stored) {
            if (s == null || s.tokenHash == null || s.tokenHash.isEmpty()) {
                LOG.warn("Skipping a stored web session without a token hash");
                continue;
            }
            sessions.add(new WebSessionStore.Session(
                s.tokenHash, s.label != null ? s.label : "", s.createdAt, s.lastSeen));
        }
        return sessions;
    }

    /**
     * Gson-friendly mirror of {@link WebSessionStore.Session}; Gson cannot populate records on
     * every supported runtime without reflection access to the canonical constructor.
     */
    private static final class StoredSession {
        final String tokenHash;
        final String label;
        final long createdAt;
        final long lastSeen;

        StoredSession(String tokenHash, String label, long createdAt, long lastSeen) {
            this.tokenHash = tokenHash;
            this.label = label;
            this.createdAt = createdAt;
            this.lastSeen = lastSeen;
        }
    }
}
