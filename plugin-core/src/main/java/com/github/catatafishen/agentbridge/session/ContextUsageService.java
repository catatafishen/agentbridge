package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the latest context-window figures the agents reported, so tools can read them.
 *
 * <p>The chat's own session has one snapshot, written by the chat UI (the same figures as the title-bar gauge).
 * Every nested session has its own, keyed by its MCP session key ({@link NestedSessionPolicy#newSessionKey()}),
 * so a tool called from a nested session reports that session's context and not the chat's.
 * Thread-safe: the writers are the UI and nested session threads, the readers are MCP worker threads.
 */
@Service(Service.Level.PROJECT)
public final class ContextUsageService {

    /**
     * A snapshot of the context window; both figures are valid (used is not negative, size is positive).
     */
    public record Usage(long used, long size) {
        public double percent() {
            return used * 100.0 / size;
        }
    }

    private final AtomicReference<@Nullable Usage> chatUsage = new AtomicReference<>();
    private final Map<String, Usage> nestedUsage = new ConcurrentHashMap<>();
    private final List<Runnable> chatListeners = new CopyOnWriteArrayList<>();

    public static @NotNull ContextUsageService getInstance(@NotNull Project project) {
        return project.getService(ContextUsageService.class);
    }

    private static @Nullable Usage snapshot(@Nullable Long used, @Nullable Long size) {
        return used == null || size == null || used < 0 || size <= 0 ? null : new Usage(used, size);
    }

    /**
     * Stores the chat's figures; a missing or invalid figure clears the snapshot, as the gauge does.
     */
    public void update(@Nullable Long used, @Nullable Long size) {
        setChatUsage(snapshot(used, size));
    }

    /**
     * Clears the chat's snapshot.
     */
    public void reset() {
        setChatUsage(null);
    }

    /**
     * Calls {@code listener} on the writer's thread each time the chat's figures change, until
     * {@code parent} is disposed. Nested sessions' figures do not call it.
     */
    public void addChatListener(@NotNull Runnable listener, @NotNull Disposable parent) {
        chatListeners.add(listener);
        Disposer.register(parent, () -> chatListeners.remove(listener));
    }

    private void setChatUsage(@Nullable Usage usage) {
        if (Objects.equals(chatUsage.getAndSet(usage), usage)) return;
        for (Runnable listener : chatListeners) listener.run();
    }

    /**
     * Stores the figures of the nested session behind {@code sessionKey}; a missing or invalid figure clears them.
     *
     * @throws IllegalArgumentException if {@code sessionKey} is not a nested session key
     */
    public void updateNested(@NotNull String sessionKey, @Nullable Long used, @Nullable Long size) {
        requireNested(sessionKey);
        Usage usage = snapshot(used, size);
        if (usage == null) {
            nestedUsage.remove(sessionKey);
        } else {
            nestedUsage.put(sessionKey, usage);
        }
    }

    /**
     * Forgets a nested session's figures once it has ended.
     */
    public void clearNested(@NotNull String sessionKey) {
        nestedUsage.remove(sessionKey);
    }

    /**
     * The figures for the caller identified by {@code sessionKey}: a nested session's own, or the chat's when the
     * key is not a nested one (the chat, or a call outside MCP). Null when none have been reported.
     */
    public @Nullable Usage forSession(@Nullable String sessionKey) {
        return NestedSessionPolicy.isNestedSessionKey(sessionKey) ? nestedUsage.get(sessionKey) : chatUsage.get();
    }

    /**
     * The chat's latest figures, or null when the agent has reported none (yet) in this session.
     */
    public @Nullable Usage current() {
        return chatUsage.get();
    }

    private static void requireNested(@NotNull String sessionKey) {
        if (!NestedSessionPolicy.isNestedSessionKey(sessionKey)) {
            throw new IllegalArgumentException("Not a nested session key: " + sessionKey);
        }
    }
}
