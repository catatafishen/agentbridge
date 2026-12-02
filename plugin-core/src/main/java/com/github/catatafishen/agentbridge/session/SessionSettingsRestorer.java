package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Applies the user's saved model and session options (effort, mode, ...) to an agent session, once per
 * session id. An option that depends on the model gets its value on the saved model ({@link ModelSessionOptions}).
 *
 * <p>An agent starts a session with its own defaults; it does not know what the user last picked in
 * AgentBridge. Two callers share one instance so the settings reach the session exactly once: the chat
 * after connecting, for a session the agent already has, so the toolbar shows the real values before the
 * first prompt; and the first prompt, for a client that creates its session only then (Claude CLI).
 * Only the first call for a session id applies them; a later id (a restarted process, a new
 * conversation) gets them again. A call that fails part-way leaves the id unapplied, so the next call
 * retries it.</p>
 *
 * <p>The lock is held only to claim a session id, never while the agent is asked: {@link #forget()} runs on
 * the EDT and must not wait for the agent. A second call for an id that is still being applied waits for
 * that work to finish instead of sending the settings twice.</p>
 */
public final class SessionSettingsRestorer {

    private static final Logger LOG = Logger.getInstance(SessionSettingsRestorer.class);

    private final Object lock = new Object();

    /** The session the settings are applied to, or being applied to; guarded by {@link #lock}. */
    private @Nullable String claimedSessionId;

    /** Completes when the work on {@link #claimedSessionId} has ended; guarded by {@link #lock}. */
    private @NotNull CompletableFuture<Void> claimDone = CompletableFuture.completedFuture(null);

    /**
     * What the user saved for the active agent profile.
     *
     * @param model       the saved model id, or null/empty for none
     * @param optionValue the value of a session option on a model (null when none is known): null to leave the
     *                    option alone, empty for the agent's default, which a new session already has
     * @param applied     told each option value once it is in effect, the agent's default included
     */
    public record Saved(@Nullable String model, @NotNull BiFunction<SessionOption, String, String> optionValue,
                        @NotNull BiConsumer<SessionOption, String> applied) {
        /**
         * The saved model, and each option's value on a model ({@link ModelSessionOptions#valueFor}).
         */
        public static @NotNull Saved from(@NotNull AgentUiSettings settings) {
            return new Saved(settings.getSelectedModel(),
                (option, model) -> ModelSessionOptions.valueFor(option, model, settings),
                (option, value) -> ModelSessionOptions.markApplied(option, value, settings));
        }
    }

    /**
     * Applies the saved settings to {@code sessionId} unless this instance already did for that id. When
     * another call is applying them to the same id, waits for it (a prompt sent while the connect-time
     * restore is still running) and then sends nothing, or retries if that call failed.
     *
     * @param saved        read once the call has claimed the id, so a model picked while waiting is the one sent
     * @param onNewSession runs first, only when {@code sessionId} is new
     * @return true when the settings were applied by this call; false when they already were, or when the
     * thread was interrupted while waiting
     */
    public boolean restoreOnce(@NotNull AbstractClient client, @NotNull String sessionId,
                               @NotNull Supplier<Saved> saved, @NotNull Runnable onNewSession) {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> claim = claim(sessionId, mine);
        while (claim != mine) {
            if (claim.isDone() || !awaitOtherCall(claim)) return false;
            // The other call has ended: the id is applied now, or free again after a failure.
            claim = claim(sessionId, mine);
        }
        boolean applied = false;
        try {
            onNewSession.run();
            Saved values = saved.get();
            // The options get their values on the model the session really runs: the saved one, unless it
            // could not be set, then the agent's own.
            String model = restoreModel(client, sessionId, values.model())
                ? values.model()
                : client.getCurrentModelId();
            restoreOptions(client, sessionId, values, model);
            applied = true;
            return true;
        } finally {
            release(mine, applied);
        }
    }

    /** Forgets the restored session, so its id gets the settings again; for when the session is dropped. */
    public void forget() {
        synchronized (lock) {
            claimedSessionId = null;
        }
    }

    /** Claims {@code sessionId} for {@code mine}, or returns the future of the call that already holds it. */
    private @NotNull CompletableFuture<Void> claim(@NotNull String sessionId, @NotNull CompletableFuture<Void> mine) {
        synchronized (lock) {
            if (sessionId.equals(claimedSessionId)) return claimDone;
            claimedSessionId = sessionId;
            claimDone = mine;
            return mine;
        }
    }

    /** Ends the claim of {@code mine}; a failed one gives the id back, unless it was claimed again since. */
    private void release(@NotNull CompletableFuture<Void> mine, boolean applied) {
        synchronized (lock) {
            if (!applied && claimDone == mine) claimedSessionId = null;
        }
        mine.complete(null);
    }

    /** Waits for another call's claim to end; false when interrupted (the interrupt is kept). */
    private static boolean awaitOtherCall(@NotNull CompletableFuture<Void> claim) {
        try {
            claim.get();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            // Claims only ever complete normally (release); treat it as ended all the same.
            LOG.warn("Session settings claim ended exceptionally", e);
            return true;
        }
    }

    /** Sets the saved model; false when there is none, the agent does not offer it, or the agent refused it. */
    private static boolean restoreModel(@NotNull AbstractClient client, @NotNull String sessionId,
                                        @Nullable String savedModel) {
        if (savedModel == null || savedModel.isEmpty()) return false;
        List<Model> available;
        try {
            available = client.getAvailableModels();
        } catch (Exception e) {
            LOG.warn("Failed to retrieve available models for model validation — skipping setModel validation", e);
            available = List.of();
        }
        // An agent that lists no models cannot be checked, so the saved one is sent as is.
        if (!available.isEmpty() && available.stream().noneMatch(m -> savedModel.equals(m.id()))) {
            LOG.warn("Saved model '" + savedModel
                + "' is not in the available models list — skipping setModel to avoid empty turn");
            return false;
        }
        try {
            client.setModel(sessionId, savedModel);
            return true;
        } catch (Exception e) {
            LOG.warn("Failed to set model " + savedModel + " on new session", e);
            return false;
        }
    }

    private static void restoreOptions(@NotNull AbstractClient client, @NotNull String sessionId,
                                       @NotNull Saved saved, @Nullable String model) {
        List<SessionOption> options;
        try {
            options = client.listSessionOptions();
        } catch (Exception e) {
            LOG.warn("Failed to list session options — saved options not restored", e);
            return;
        }
        for (SessionOption option : options) {
            String value = saved.optionValue().apply(option, model);
            if (value != null) restoreOption(client, sessionId, saved, option, value);
        }
    }

    /** Sends {@code value} unless it is the agent's default, which a new session already has. */
    private static void restoreOption(@NotNull AbstractClient client, @NotNull String sessionId, @NotNull Saved saved,
                                      @NotNull SessionOption option, @NotNull String value) {
        try {
            if (!value.isEmpty()) client.setSessionOption(sessionId, option.key(), value);
            saved.applied().accept(option, value);
        } catch (Exception e) {
            LOG.warn("Failed to restore session option " + option.key() + "=" + value, e);
        }
    }
}
