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
 *
 * <p>A saved model the agent does not list yet stays pending for the session: the agent's first model list
 * can be partial (OpenCode lists only its built-in models until it has loaded the user's providers).
 * {@link #retryPendingModel} sets it once the agent lists it.</p>
 */
public final class SessionSettingsRestorer {

    private static final Logger LOG = Logger.getInstance(SessionSettingsRestorer.class);

    private final Object lock = new Object();

    /** The session the settings are applied to, or being applied to; guarded by {@link #lock}. */
    private @Nullable String claimedSessionId;

    /** Completes when the work on {@link #claimedSessionId} has ended; guarded by {@link #lock}. */
    private @NotNull CompletableFuture<Void> claimDone = CompletableFuture.completedFuture(null);

    /**
     * The session whose saved model waits for the agent to list it, or null; guarded by {@link #lock}. Only
     * ever the {@link #claimedSessionId}.
     */
    private @Nullable String modelPendingSessionId;

    /** What became of the saved model when it was to be set on a session. */
    private enum ModelOutcome {
        /** The session runs it now. */
        SET,
        /** There is none, or the agent refused it. */
        NOT_SET,
        /** The agent's model list lacks it, so it was not sent. */
        NOT_LISTED
    }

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
        ModelOutcome outcome = ModelOutcome.NOT_SET;
        try {
            onNewSession.run();
            Saved values = saved.get();
            outcome = restoreModel(client, sessionId, values.model());
            // The options get their values on the model the session really runs: the saved one, unless it
            // could not be set, then the agent's own.
            String model = outcome == ModelOutcome.SET ? values.model() : client.getCurrentModelId();
            restoreOptions(client, sessionId, values, model);
            applied = true;
        } finally {
            release(mine, applied, sessionId, outcome == ModelOutcome.NOT_LISTED);
        }
        // The agent may have listed the model while this call was running, before the mark was set: its
        // notification found nothing pending then.
        if (outcome == ModelOutcome.NOT_LISTED) retryPendingModel(client, sessionId, saved);
        return true;
    }

    /**
     * Sets the saved model on {@code sessionId} if it was pending there and the agent lists it now, then gives
     * the options their values on it. Nothing is sent when the session already runs the saved model; the
     * model stays pending while the agent still does not list it. For when the agent's model list changes,
     * and before a prompt.
     *
     * <p>It holds the session's claim while it asks the agent, so a {@link #restoreOnce} for the session (the
     * next prompt) waits until the model is set instead of sending the prompt on the old one.</p>
     *
     * @param saved read when the model is pending, so a model picked meanwhile is the one sent
     * @return true when the model was set by this call
     */
    public boolean retryPendingModel(@NotNull AbstractClient client, @NotNull String sessionId,
                                     @NotNull Supplier<Saved> saved) {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        if (!claimPendingModel(sessionId, mine)) return false;
        boolean stillPending = true;
        try {
            Saved values = saved.get();
            String model = values.model();
            if (model == null || model.isEmpty() || model.equals(client.getCurrentModelId())) {
                stillPending = false;
                return false;
            }
            if (!isListed(client, model)) return false;
            LOG.info("Setting the saved model '" + model + "' on session " + sessionId + " now that the agent lists it");
            ModelOutcome outcome = restoreModel(client, sessionId, model);
            // Sent once: a refusal would come again on every later change of the list.
            stillPending = outcome == ModelOutcome.NOT_LISTED;
            if (outcome != ModelOutcome.SET) return false;
            restoreOptions(client, sessionId, values, model);
            return true;
        } finally {
            endPendingModelClaim(mine, sessionId, stillPending);
        }
    }

    /** Forgets the restored session, so its id gets the settings again; for when the session is dropped. */
    public void forget() {
        synchronized (lock) {
            claimedSessionId = null;
            modelPendingSessionId = null;
        }
    }

    /** Claims {@code sessionId} for {@code mine}, or returns the future of the call that already holds it. */
    private @NotNull CompletableFuture<Void> claim(@NotNull String sessionId, @NotNull CompletableFuture<Void> mine) {
        synchronized (lock) {
            if (sessionId.equals(claimedSessionId)) return claimDone;
            claimedSessionId = sessionId;
            modelPendingSessionId = null;
            claimDone = mine;
            return mine;
        }
    }

    /**
     * Ends the claim of {@code mine}; a failed one gives the id back, unless it was claimed again since. An
     * applied one whose saved model was not listed leaves the model pending.
     */
    private void release(@NotNull CompletableFuture<Void> mine, boolean applied, @NotNull String sessionId,
                         boolean modelPending) {
        synchronized (lock) {
            if (claimDone == mine) {
                if (!applied) claimedSessionId = null;
                else if (modelPending) modelPendingSessionId = sessionId;
            }
        }
        mine.complete(null);
    }

    /**
     * Claims {@code sessionId} for {@code mine} to retry its pending model, first waiting for any other call on
     * it; false when no model is pending there, or when interrupted while waiting.
     */
    private boolean claimPendingModel(@NotNull String sessionId, @NotNull CompletableFuture<Void> mine) {
        while (true) {
            CompletableFuture<Void> other;
            synchronized (lock) {
                if (!sessionId.equals(modelPendingSessionId)) return false;
                if (claimDone.isDone()) {
                    modelPendingSessionId = null;
                    claimDone = mine;
                    return true;
                }
                other = claimDone;
            }
            if (!awaitOtherCall(other)) return false;
        }
    }

    /**
     * Ends a retry's claim; the model stays pending if asked, unless the session was forgotten or replaced
     * meanwhile.
     */
    private void endPendingModelClaim(@NotNull CompletableFuture<Void> mine, @NotNull String sessionId,
                                      boolean stillPending) {
        synchronized (lock) {
            if (stillPending && claimDone == mine && sessionId.equals(claimedSessionId)) {
                modelPendingSessionId = sessionId;
            }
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

    /** Sets the saved model, unless there is none or the agent does not list it. */
    private static @NotNull ModelOutcome restoreModel(@NotNull AbstractClient client, @NotNull String sessionId,
                                                      @Nullable String savedModel) {
        if (savedModel == null || savedModel.isEmpty()) return ModelOutcome.NOT_SET;
        List<Model> available = availableModels(client);
        // An agent that lists no models cannot be checked, so the saved one is sent as is. One that lists others
        // would accept it and then answer the next prompt with an empty turn.
        if (!available.isEmpty() && available.stream().noneMatch(m -> savedModel.equals(m.id()))) {
            LOG.info("Saved model '" + savedModel + "' is not in the agent's model list (yet) — it stays pending "
                + "until the agent lists it");
            return ModelOutcome.NOT_LISTED;
        }
        try {
            client.setModel(sessionId, savedModel);
            return ModelOutcome.SET;
        } catch (Exception e) {
            LOG.warn("Failed to set model " + savedModel + " on session " + sessionId, e);
            return ModelOutcome.NOT_SET;
        }
    }

    /** Whether the agent lists {@code model}; an empty list cannot show it, so it is not one. */
    private static boolean isListed(@NotNull AbstractClient client, @NotNull String model) {
        return availableModels(client).stream().anyMatch(m -> model.equals(m.id()));
    }

    private static @NotNull List<Model> availableModels(@NotNull AbstractClient client) {
        try {
            return client.getAvailableModels();
        } catch (Exception e) {
            LOG.warn("Failed to retrieve available models for model validation — skipping setModel validation", e);
            return List.of();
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
