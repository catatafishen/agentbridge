package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.github.catatafishen.agentbridge.services.hooks.HookStageResult;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

/**
 * Project-level service that maintains a bounded, in-memory list of recent MCP
 * tool calls with raw input/output. Populated by {@code McpProtocolHandler}
 * immediately before and after each tool call.
 * <p>
 * The UI (ToolCallListPanel) and the web Activity view subscribe via {@link #addChangeListener}
 * to receive notifications when entries are added or completed.
 * <p>
 * Thread-safe: entries are guarded by a private lock. Listeners fire on the calling thread
 * (expected to be the MCP handler thread) <b>after</b> the lock is released. Listeners take
 * their own locks and call back into {@link #getEntries()}, so notifying them while holding
 * the lock deadlocks: a listener waits for its lock while the thread holding that lock waits
 * for this one, and every later tool call then blocks in {@link #recordStart}.
 * UI listeners must marshal to EDT themselves.
 * <p>
 * Completion uses {@link LiveToolCallEntry#callId()} (a monotonic ID) instead
 * of list indices, so eviction of old entries never causes a completion to
 * silently fail.
 */
@Service(Service.Level.PROJECT)
public final class LiveToolCallService {

    private static final int MAX_ENTRIES = 200;

    private final Object lock = new Object();
    private final List<LiveToolCallEntry> entries = new ArrayList<>();
    private final List<ChangeListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Records a tool call starting. Returns the call ID for later completion via {@link #complete}.
     *
     * @param originalInputJson pre-hook arguments JSON; non-null only when a pre-hook modified the arguments
     */
    public long recordStart(@NotNull String toolName,
                            @NotNull String displayName,
                            @NotNull String inputJson,
                            @Nullable String kind,
                            boolean hasHooks,
                            @Nullable String originalInputJson) {
        LiveToolCallEntry entry = LiveToolCallEntry.started(toolName, displayName, inputJson, originalInputJson, kind, hasHooks);
        synchronized (lock) {
            entries.add(entry);
            while (entries.size() > MAX_ENTRIES) {
                entries.removeFirst();
            }
        }
        fireChanged();
        return entry.callId();
    }

    /**
     * Marks the entry with the given {@code callId} as completed.
     * If the entry has already been evicted, this is a safe no-op.
     */
    public void complete(long callId, @NotNull String output, long durationMs, boolean success) {
        updateEntry(callId, entry -> entry.completed(output, durationMs, success));
    }

    /**
     * Attaches hook stage results to the entry with the given {@code callId}.
     * Called from McpProtocolHandler after each hook stage completes.
     */
    public void setHookStages(long callId, @NotNull List<HookStageResult> stages) {
        updateEntry(callId, entry -> entry.withHookStages(stages));
    }

    /**
     * Updates the display name for an in-flight or completed entry. Called when ACP correlation
     * provides a richer title than the original MCP tool definition name.
     * <p>
     * No-op if the entry already carries an ACP-sourced title (i.e. {@link LiveToolCallEntry#acpTitleSet()}
     * is true), so a later MCP-derived name can never downgrade a better ACP title.
     * Safe no-op if the entry has already been evicted.
     */
    public void setDisplayName(long callId, @NotNull String displayName) {
        updateEntry(callId, entry -> entry.acpTitleSet() ? entry : entry.withDisplayName(displayName));
    }

    /**
     * Returns a snapshot of all current entries (newest last).
     */
    public @NotNull List<LiveToolCallEntry> getEntries() {
        synchronized (lock) {
            return List.copyOf(entries);
        }
    }

    public int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    public void clear() {
        synchronized (lock) {
            entries.clear();
        }
        fireChanged();
    }

    public void addChangeListener(@NotNull ChangeListener listener) {
        listeners.add(listener);
    }

    public void removeChangeListener(@NotNull ChangeListener listener) {
        listeners.remove(listener);
    }

    /**
     * Replaces the entry with the given {@code callId} by {@code update}'s result and notifies
     * listeners if it changed. Scans from the end (most recent) since updates usually concern
     * recent calls. Safe no-op if the entry has already been evicted.
     */
    private void updateEntry(long callId, @NotNull UnaryOperator<LiveToolCallEntry> update) {
        boolean changed = false;
        synchronized (lock) {
            for (int i = entries.size() - 1; i >= 0; i--) {
                LiveToolCallEntry entry = entries.get(i);
                if (entry.callId() == callId) {
                    LiveToolCallEntry updated = update.apply(entry);
                    if (updated != entry) {
                        entries.set(i, updated);
                        changed = true;
                    }
                    break;
                }
            }
        }
        if (changed) fireChanged();
    }

    /**
     * Must not be called while holding {@link #lock}; see the class Javadoc.
     */
    private void fireChanged() {
        ChangeEvent event = new ChangeEvent(this);
        for (ChangeListener l : listeners) {
            l.stateChanged(event);
        }
    }

    public static LiveToolCallService getInstance(@NotNull Project project) {
        return PlatformApiCompat.getService(project, LiveToolCallService.class);
    }
}
