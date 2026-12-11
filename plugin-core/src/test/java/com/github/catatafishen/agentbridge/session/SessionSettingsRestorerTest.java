package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.model.Model;
import com.github.catatafishen.agentbridge.model.PromptResponse;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("SessionSettingsRestorer")
class SessionSettingsRestorerTest {

    private static final SessionOption EFFORT = new SessionOption("effort", "Effort", List.of("default", "high"));
    private static final SessionOption MODE = new SessionOption("mode", "Mode", List.of("build", "plan"));

    private final SessionSettingsRestorer restorer = new SessionSettingsRestorer();
    private final AtomicInteger newSessions = new AtomicInteger();

    private static SessionSettingsRestorer.Saved saved(String model, Map<String, String> options) {
        return new SessionSettingsRestorer.Saved(model, (option, onModel) -> options.getOrDefault(option.key(), ""),
            (option, value) -> { /* the tests that need it pass their own */ });
    }

    private boolean restore(FakeClient client, String sessionId, SessionSettingsRestorer.Saved saved) {
        return restorer.restoreOnce(client, sessionId, () -> saved, newSessions::incrementAndGet);
    }

    private boolean retry(FakeClient client, String sessionId, SessionSettingsRestorer.Saved saved) {
        return restorer.retryPendingModel(client, sessionId, () -> saved);
    }

    @Test
    @DisplayName("the first call for a session sends the saved model, then each saved option")
    void firstCallSendsModelThenOptions() {
        FakeClient client = new FakeClient(List.of("p/m1", "p/m2"), List.of(EFFORT, MODE));

        boolean applied = restore(client, "s1", saved("p/m2", Map.of("effort", "high", "mode", "plan")));

        assertTrue(applied);
        assertEquals(List.of("model s1 p/m2", "option s1 effort=high", "option s1 mode=plan"), client.calls);
        assertEquals(1, newSessions.get());
    }

    @Test
    @DisplayName("each value in effect is reported as applied, the agent's default unsent; a null value is left alone")
    void valuesInEffectAreReportedAsApplied() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT, MODE));
        List<String> applied = new ArrayList<>();
        SessionSettingsRestorer.Saved saved = new SessionSettingsRestorer.Saved("p/m1",
            (option, model) -> option == EFFORT ? "" : null,
            (option, value) -> applied.add(option.key() + "=" + value));

        restore(client, "s1", saved);

        assertEquals(List.of("effort="), applied);
        assertEquals(List.of("model s1 p/m1"), client.calls);
    }

    @Test
    @DisplayName("option values are looked up on the saved model, or on the agent's own when the saved one is gone")
    void optionsFollowTheModelTheSessionRuns() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT));
        client.currentModel = "p/m1";
        List<String> models = new ArrayList<>();
        Function<String, SessionSettingsRestorer.Saved> savedFor = model ->
            new SessionSettingsRestorer.Saved(model, (option, onModel) -> {
                models.add(onModel);
                return null;
            }, (option, value) -> { /* not needed */ });

        restore(client, "s1", savedFor.apply("p/m1"));
        restore(client, "s2", savedFor.apply("p/gone"));

        assertEquals(List.of("p/m1", "p/m1"), models);
    }

    @Test
    @DisplayName("a second call for the same session sends nothing: the first prompt does not repeat it")
    void sameSessionIsRestoredOnce() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT));
        SessionSettingsRestorer.Saved saved = saved("p/m1", Map.of("effort", "high"));
        restore(client, "s1", saved);
        client.calls.clear();

        boolean applied = restore(client, "s1", saved);

        assertFalse(applied);
        assertEquals(List.of(), client.calls);
        assertEquals(1, newSessions.get());
    }

    @Test
    @DisplayName("a new session id gets the settings again")
    void newSessionIdIsRestored() {
        FakeClient client = new FakeClient(List.of(), List.of(EFFORT));
        SessionSettingsRestorer.Saved saved = saved(null, Map.of("effort", "high"));
        restore(client, "s1", saved);
        client.calls.clear();

        assertTrue(restore(client, "s2", saved));
        assertEquals(List.of("option s2 effort=high"), client.calls);
        assertEquals(2, newSessions.get());
    }

    @Test
    @DisplayName("after forget, the same session id gets the settings again")
    void forgetAllowsRestoringTheSameIdAgain() {
        FakeClient client = new FakeClient(List.of(), List.of(EFFORT));
        SessionSettingsRestorer.Saved saved = saved(null, Map.of("effort", "high"));
        restore(client, "s1", saved);
        client.calls.clear();

        restorer.forget();

        assertTrue(restore(client, "s1", saved));
        assertEquals(List.of("option s1 effort=high"), client.calls);
    }

    @Test
    @DisplayName("a saved model the agent does not list is not sent, but the options still are")
    void unknownSavedModelIsSkipped() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT));

        restore(client, "s1", saved("p/gone", Map.of("effort", "high")));

        assertEquals(List.of("option s1 effort=high"), client.calls);
    }

    @Test
    @DisplayName("a saved model the agent lists later is set then, and the options get their values on it")
    void pendingModelIsSetOnceListed() {
        // OpenCode after a cold start: its built-in models first, the configured providers later.
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of(EFFORT));
        client.currentModel = "builtin/free";
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of("effort", "high"));
        restore(client, "s1", saved);
        assertEquals(List.of("option s1 effort=high"), client.calls);
        client.calls.clear();

        client.listModels("builtin/free", "custom/saved");

        assertTrue(retry(client, "s1", saved));
        assertEquals(List.of("model s1 custom/saved", "option s1 effort=high"), client.calls);
    }

    @Test
    @DisplayName("a pending model is set only once")
    void pendingModelIsSetOnce() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.listModels("builtin/free", "custom/saved");
        retry(client, "s1", saved);
        client.calls.clear();

        assertFalse(retry(client, "s1", saved));
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("a pending model the agent still does not list stays pending")
    void pendingModelWaitsWhileNotListed() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);

        client.listModels("builtin/free", "builtin/other");
        assertFalse(retry(client, "s1", saved));
        client.listModels();
        assertFalse(retry(client, "s1", saved));
        assertEquals(List.of(), client.calls);

        client.listModels("builtin/free", "custom/saved");
        assertTrue(retry(client, "s1", saved));
        assertEquals(List.of("model s1 custom/saved"), client.calls);
    }

    @Test
    @DisplayName("nothing is sent for a pending model the session already runs")
    void pendingModelTheSessionRunsIsNotSent() {
        // The resumed session kept its model; only the agent's list lacked it.
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        client.currentModel = "custom/saved";
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.listModels("builtin/free", "custom/saved");

        assertFalse(retry(client, "s1", saved));
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("the retry sends the model saved at that time, not the one the restore skipped")
    void retryReadsTheSavedModelAgain() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        client.currentModel = "builtin/free";
        restore(client, "s1", saved("custom/old", Map.of()));
        client.listModels("builtin/free", "custom/old", "custom/new");

        assertTrue(retry(client, "s1", saved("custom/new", Map.of())));
        assertEquals(List.of("model s1 custom/new"), client.calls);
    }

    @Test
    @DisplayName("a pending model the agent refuses is not sent again")
    void refusedPendingModelIsNotRetried() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.listModels("builtin/free", "custom/saved");
        client.failSetModel = true;
        assertFalse(retry(client, "s1", saved));
        client.failSetModel = false;

        assertFalse(retry(client, "s1", saved));
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("no model is pending for a session restored with its saved model, another session, or after forget")
    void retryWithoutAPendingModelSendsNothing() {
        FakeClient client = new FakeClient(List.of("custom/saved"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.calls.clear();
        assertFalse(retry(client, "s1", saved));

        client.listModels("builtin/free");
        restore(client, "s2", saved);
        client.listModels("custom/saved");
        assertFalse(retry(client, "s1", saved));

        restorer.forget();
        assertFalse(retry(client, "s2", saved));
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("a model the agent lists while the restore is running is set by that restore")
    void modelListedDuringTheRestoreIsSet() {
        // The agent's notification came before the model was marked pending, so its retry found nothing.
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        client.modelsAfterFirstRead = List.of("builtin/free", "custom/saved");

        restore(client, "s1", saved("custom/saved", Map.of()));

        assertEquals(List.of("model s1 custom/saved"), client.calls);
    }

    @Test
    @DisplayName("a model the agent stops listing between the retry's two reads stays pending")
    void modelDroppedDuringTheRetryStaysPending() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.listModels("builtin/free", "custom/saved");
        client.modelsAfterFirstRead = List.of("builtin/free");

        assertFalse(retry(client, "s1", saved));
        assertEquals(List.of(), client.calls);

        client.listModels("builtin/free", "custom/saved");
        assertTrue(retry(client, "s1", saved));
        assertEquals(List.of("model s1 custom/saved"), client.calls);
    }

    @Test
    @DisplayName("a prompt's restore waits while a retry sets the pending model, so it is not sent on the old one")
    void restoreWaitsForARunningRetry() throws Exception {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        client.listModels("builtin/free", "custom/saved");
        client.blockSetModel();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> retrying = pool.submit(() -> retry(client, "s1", saved));
            assertTrue(client.modelEntered.await(5, TimeUnit.SECONDS));
            Future<Boolean> prompt = pool.submit(() -> restore(client, "s1", saved));

            assertThrows(TimeoutException.class, () -> prompt.get(200, TimeUnit.MILLISECONDS));
            client.releaseModel.countDown();

            assertTrue(retrying.get(5, TimeUnit.SECONDS));
            assertFalse(prompt.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("model s1 custom/saved"), client.calls);
        } finally {
            client.releaseModel.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a new session drops the pending model of the one before")
    void newSessionDropsTheOldPendingModel() {
        FakeClient client = new FakeClient(List.of("builtin/free"), List.of());
        SessionSettingsRestorer.Saved saved = saved("custom/saved", Map.of());
        restore(client, "s1", saved);
        restore(client, "s2", saved(null, Map.of()));
        client.listModels("builtin/free", "custom/saved");

        assertFalse(retry(client, "s1", saved));
        assertFalse(retry(client, "s2", saved));
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("a saved model is sent as is when the agent lists no models to check it against")
    void savedModelIsSentWhenNoModelsAreListed() {
        FakeClient client = new FakeClient(List.of(), List.of());

        restore(client, "s1", saved("p/m1", Map.of()));

        assertEquals(List.of("model s1 p/m1"), client.calls);
    }

    @Test
    @DisplayName("options with no saved value and an empty saved model send nothing")
    void emptySavedValuesSendNothing() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT, MODE));

        boolean applied = restore(client, "s1", saved("", Map.of()));

        assertTrue(applied);
        assertEquals(List.of(), client.calls);
    }

    @Test
    @DisplayName("a failing model switch does not stop the options from being restored")
    void failingSetModelStillRestoresOptions() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT, MODE));
        client.failSetModel = true;

        restore(client, "s1", saved("p/m1", Map.of("effort", "high", "mode", "plan")));

        assertEquals(List.of("option s1 effort=high", "option s1 mode=plan"), client.calls);
    }

    @Test
    @DisplayName("one failing option does not stop the next one")
    void failingOptionDoesNotStopTheNext() {
        FakeClient client = new FakeClient(List.of(), List.of(EFFORT, MODE));
        client.failingOption = "effort";

        restore(client, "s1", saved(null, Map.of("effort", "high", "mode", "plan")));

        assertEquals(List.of("option s1 mode=plan"), client.calls);
    }

    @Test
    @DisplayName("a restore that fails part-way leaves the session unapplied, so the next call retries it")
    void failedRestoreIsRetried() {
        FakeClient client = new FakeClient(List.of(), List.of(EFFORT));
        SessionSettingsRestorer.Saved saved = saved(null, Map.of("effort", "high"));

        assertThrows(IllegalStateException.class, () -> restorer.restoreOnce(client, "s1", () -> saved, () -> {
            throw new IllegalStateException("session setup failed");
        }));

        assertTrue(restore(client, "s1", saved));
        assertEquals(List.of("option s1 effort=high"), client.calls);
    }

    @Test
    @DisplayName("an agent that cannot list its options still gets the saved model")
    void failingOptionListStillRestoresTheModel() {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT));
        client.failListOptions = true;

        assertTrue(restore(client, "s1", saved("p/m1", Map.of("effort", "high"))));
        assertEquals(List.of("model s1 p/m1"), client.calls);
    }

    @Test
    @DisplayName("the saved values are read only when the call applies them, not for a session already done")
    void savedValuesAreReadOnlyWhenApplied() {
        FakeClient client = new FakeClient(List.of(), List.of(EFFORT));
        AtomicInteger reads = new AtomicInteger();
        Supplier<SessionSettingsRestorer.Saved> counted = () -> {
            reads.incrementAndGet();
            return saved(null, Map.of("effort", "high"));
        };

        restorer.restoreOnce(client, "s1", counted, newSessions::incrementAndGet);
        restorer.restoreOnce(client, "s1", counted, newSessions::incrementAndGet);

        assertEquals(1, reads.get());
    }

    @Test
    @DisplayName("forget does not wait for a restore that is still talking to the agent")
    void forgetDoesNotWaitForARunningRestore() throws Exception {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of());
        client.blockSetModel();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> running = pool.submit(() -> restore(client, "s1", saved("p/m1", Map.of())));
            assertTrue(client.modelEntered.await(5, TimeUnit.SECONDS));

            assertTimeoutPreemptively(Duration.ofSeconds(5), restorer::forget);

            client.releaseModel.countDown();
            assertTrue(running.get(5, TimeUnit.SECONDS));
        } finally {
            client.releaseModel.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a second call for a session still being restored waits for it, then sends nothing")
    void secondCallWaitsForTheRunningRestore() throws Exception {
        FakeClient client = new FakeClient(List.of("p/m1"), List.of(EFFORT));
        client.blockSetModel();
        SessionSettingsRestorer.Saved saved = saved("p/m1", Map.of("effort", "high"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = pool.submit(() -> restore(client, "s1", saved));
            assertTrue(client.modelEntered.await(5, TimeUnit.SECONDS));
            Future<Boolean> second = pool.submit(() -> restore(client, "s1", saved));

            assertThrows(TimeoutException.class, () -> second.get(200, TimeUnit.MILLISECONDS));
            client.releaseModel.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS));
            assertFalse(second.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("model s1 p/m1", "option s1 effort=high"), client.calls);
            assertEquals(1, newSessions.get());
        } finally {
            client.releaseModel.countDown();
            pool.shutdownNow();
        }
    }

    private static final class FakeClient extends AbstractClient {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch modelEntered = new CountDownLatch(1);
        final CountDownLatch releaseModel = new CountDownLatch(1);
        private boolean blockSetModel;
        boolean failListOptions;
        private volatile List<Model> models;
        /** The list the agent reports from the second read on, as if it changed meanwhile; null to keep it. */
        List<String> modelsAfterFirstRead;
        private final List<SessionOption> options;
        boolean failSetModel;
        String failingOption;
        String currentModel;

        FakeClient(List<String> modelIds, List<SessionOption> options) {
            this.models = toModels(modelIds);
            this.options = options;
        }

        /** Replaces the models the agent lists, as its {@code config_option_update} does. */
        void listModels(String... modelIds) {
            models = toModels(List.of(modelIds));
        }

        private static List<Model> toModels(List<String> modelIds) {
            return modelIds.stream().map(id -> new Model(id, id, null, null)).toList();
        }

        @Override
        public String agentId() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "Fake";
        }

        @Override
        public void start() {
            // nothing to start
        }

        @Override
        public void stop() {
            // nothing to stop
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public String createSession(String cwd) {
            return "s1";
        }

        @Override
        public void cancelSession(String sessionId) {
            // no turn to cancel
        }

        @Override
        public PromptResponse sendPrompt(PromptRequest request, Consumer<SessionUpdate> onUpdate) {
            throw new UnsupportedOperationException("not used by the restorer");
        }

        @Override
        public List<Model> getAvailableModels() {
            List<Model> listed = models;
            if (modelsAfterFirstRead != null) {
                models = toModels(modelsAfterFirstRead);
                modelsAfterFirstRead = null;
            }
            return listed;
        }

        @Override
        public String getCurrentModelId() {
            return currentModel;
        }

        @Override
        public void setModel(String sessionId, String modelId) {
            if (failSetModel) throw new IllegalStateException("model switch failed");
            if (blockSetModel) awaitRelease();
            calls.add("model " + sessionId + " " + modelId);
            currentModel = modelId;
        }

        @Override
        public @NotNull List<SessionOption> listSessionOptions() {
            if (failListOptions) throw new IllegalStateException("options unavailable");
            return options;
        }

        /** Makes setModel wait for {@link #releaseModel}, counting down {@link #modelEntered} when it starts. */
        void blockSetModel() {
            blockSetModel = true;
        }

        private void awaitRelease() {
            modelEntered.countDown();
            try {
                if (!releaseModel.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }

        @Override
        public void setSessionOption(@NotNull String sessionId, @NotNull String key, @NotNull String value) {
            if (key.equals(failingOption)) throw new IllegalStateException("option rejected");
            calls.add("option " + sessionId + " " + key + "=" + value);
        }
    }
}
