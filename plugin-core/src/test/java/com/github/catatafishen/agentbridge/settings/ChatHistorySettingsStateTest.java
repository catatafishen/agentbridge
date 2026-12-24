package com.github.catatafishen.agentbridge.settings;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("ChatHistorySettings state")
class ChatHistorySettingsStateTest {

    private ChatHistorySettings settings;

    @BeforeEach
    void setUp() {
        settings = new ChatHistorySettings();
    }

    // ── Default values ────────────────────────────────────────────────────────

    @Test
    @DisplayName("default recent turns on restore is 5")
    void defaultRecentTurnsOnRestore() {
        assertEquals(ChatHistorySettings.DEFAULT_RECENT_TURNS_ON_RESTORE, settings.getRecentTurnsOnRestore());
    }

    @Test
    @DisplayName("default load-more batch size is 3")
    void defaultLoadMoreBatchSize() {
        assertEquals(ChatHistorySettings.DEFAULT_LOAD_MORE_BATCH_SIZE, settings.getLoadMoreBatchSize());
    }

    // ── Round-trips ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("recentTurnsOnRestore round-trips correctly")
    void recentTurnsOnRestoreRoundTrip() {
        settings.setRecentTurnsOnRestore(10);
        assertEquals(10, settings.getRecentTurnsOnRestore());
    }

    @Test
    @DisplayName("loadMoreBatchSize round-trips correctly")
    void loadMoreBatchSizeRoundTrip() {
        settings.setLoadMoreBatchSize(5);
        assertEquals(5, settings.getLoadMoreBatchSize());
    }

    // ── loadState / getState ─────────────────────────────────────────────────

    @Test
    @DisplayName("loadState replaces internal state")
    void loadStateReplacesState() {
        ChatHistorySettings.State state = new ChatHistorySettings.State();
        state.setRecentTurnsOnRestore(9);
        state.setLoadMoreBatchSize(4);
        settings.loadState(state);
        assertEquals(9, settings.getRecentTurnsOnRestore());
        assertEquals(4, settings.getLoadMoreBatchSize());
    }

    @Test
    @DisplayName("getState reflects live mutations")
    void getStateReflectsMutations() {
        settings.setLoadMoreBatchSize(7);
        assertEquals(7, settings.getState().getLoadMoreBatchSize());
    }
}
