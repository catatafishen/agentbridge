package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.memory.MemorySettings
import com.github.catatafishen.agentbridge.memory.mining.MiningTracker
import com.github.catatafishen.agentbridge.memory.mining.TurnMiner
import com.github.catatafishen.agentbridge.session.ConversationEntryStore
import com.github.catatafishen.agentbridge.session.db.ConversationService
import com.github.catatafishen.agentbridge.session.db.SessionTotals
import com.github.catatafishen.agentbridge.session.migration.V1ToV2Migrator
import com.github.catatafishen.agentbridge.settings.ChatHistorySettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import java.util.concurrent.CompletableFuture

/**
 * Manages conversation persistence: incremental saves, restore from disk,
 * history paging, archival, and usage-stats logging.
 */
class ConversationPersistenceManager(
    private val project: Project,
    private val conversationStore: ConversationService
) {

    companion object {
        private val LOG = Logger.getInstance(ConversationPersistenceManager::class.java)
    }

    private val conversationReplayer = ConversationReplayer()

    /**
     * The entry store is the canonical data source for persistence. Set via [setEntryStore]
     * during panel setup. Reads never go through the UI panel — this keeps persistence
     * reliable even when the UI is frozen (e.g., Gateway thin-client connection outage).
     */
    @Volatile
    private var entryStore: ConversationEntryStore? = null

    fun setEntryStore(store: ConversationEntryStore) {
        entryStore = store
    }

    private val persistenceLock = Any()
    private val persistedEntryIds = mutableSetOf<String>()
    private val queuedEntryIds = mutableSetOf<String>()

    private var callbacks: Callbacks? = null

    fun setCallbacks(callbacks: Callbacks) {
        this.callbacks = callbacks
    }

    // ------------------------------------------------------------------
    // Callbacks interface
    // ------------------------------------------------------------------

    interface Callbacks {
        /** Append restored entries to the chat panel */
        fun appendEntries(entries: List<EntryData>, totalPromptCount: Int)

        /** Prepend entries loaded from history */
        fun prependEntries(entries: List<EntryData>)

        /** Show "load more" indicator with remaining count */
        fun showLoadMore(remaining: Int)

        /** Hide "load more" indicator */
        fun hideLoadMore()

        /** Restore turn statistics in the timer panel */
        fun restoreTurnStats(stats: RestoredSessionStats, lastTurn: RestoredLastTurnStats)

        /** Restore billing counters */
        fun restoreBillingCounters(turnCount: Int)

        /** Get the active agent's display name */
        fun getAgentDisplayName(): String
    }

    // ------------------------------------------------------------------
    // Data classes for stats restoration
    // ------------------------------------------------------------------

    data class RestoredSessionStats(
        val totalTimeMs: Long,
        val totalInputTokens: Long,
        val totalOutputTokens: Long,
        val totalCostUsd: Double,
        val totalToolCalls: Int,
        val totalLinesAdded: Int,
        val totalLinesRemoved: Int,
        val turnCount: Int
    )

    data class RestoredLastTurnStats(
        val elapsedSec: Long,
        val inputTokens: Int,
        val outputTokens: Int,
        val costUsd: Double?,
        val toolCalls: Int,
        val linesAdded: Int,
        val linesRemoved: Int
    )

    // ------------------------------------------------------------------
    // Incremental save
    // ------------------------------------------------------------------

    fun appendNewEntries() {
        appendNewEntriesAsync()
    }

    /**
     * Queues every entry that has not already been committed or queued, and completes only after
     * SQLite commits the batch. Failed entries become eligible for the next save attempt.
     *
     * Streamed text and thinking entries grow after they are saved, so the ones already committed or queued
     * get their current content written again; the write queue runs that update after their insert. The
     * snapshot is taken and queued under one lock, so the queue writes snapshots in the order they were taken.
     */
    fun appendNewEntriesAsync(): CompletableFuture<Void> {
        val store = entryStore ?: return CompletableFuture.completedFuture(null)
        synchronized(persistenceLock) {
            val snapshot = store.snapshotForSaving()
            val newEntries = snapshot.entries.filter { entry ->
                entry.entryId !in persistedEntryIds && queuedEntryIds.add(entry.entryId)
            }
            val newIds = newEntries.mapTo(HashSet()) { it.entryId }
            val grown = snapshot.streamed.filter { it.entryId !in newIds }
            val insert =
                if (newEntries.isEmpty()) CompletableFuture.completedFuture<Void>(null) else insertNew(newEntries)
            if (grown.isEmpty()) return insert
            return CompletableFuture.allOf(insert, conversationStore.updateStreamedContentAsync(grown))
        }
    }

    /** Writes [entries], which [appendNewEntriesAsync] has marked queued, and marks them saved once committed. */
    private fun insertNew(entries: List<EntryData>): CompletableFuture<Void> {
        val entryIds = entries.map { it.entryId }.toSet()
        return conversationStore.appendEntriesAsync(project.basePath, entries)
            .whenComplete { _, error ->
                synchronized(persistenceLock) {
                    queuedEntryIds.removeAll(entryIds)
                    if (error == null) {
                        persistedEntryIds.addAll(entryIds)
                    }
                }
            }
    }

    // ------------------------------------------------------------------
    // Memory mining
    // ------------------------------------------------------------------

    /**
     * Mines the current turn's entries into semantic memory (async, non-blocking).
     * Called by PromptOrchestrator after each turn completes.
     */
    fun mineEntriesAfterTurn(sessionId: String, agentName: String) {
        val settings = MemorySettings.getInstance(project)
        if (!settings.isEnabled || !settings.isAutoMineOnTurnComplete) return

        val entries = entryStore?.getEntries() ?: return
        if (entries.isEmpty()) return

        val tracker = MiningTracker.getInstance(project)
        tracker.startTurnMining()

        val miner = TurnMiner(project)
        miner.mineTurn(entries, sessionId, agentName)
            .whenComplete { _, _ -> tracker.stop() }
    }

    // ------------------------------------------------------------------
    // Restore
    // ------------------------------------------------------------------

    /**
     * Loads conversation from disk on a pooled thread and restores entries on the EDT.
     */
    fun restoreConversation(onComplete: () -> Unit = {}) {
        ApplicationManager.getApplication().executeOnPooledThread {
            V1ToV2Migrator.migrateIfNeeded(project)
            val result = conversationStore.loadRecentEntries(project.basePath)
            val entries = result?.entries() ?: emptyList()
            val hasMoreOnDisk = result?.hasMoreOnDisk() ?: false
            val sessionTotals = result?.sessionTotals()
            ApplicationManager.getApplication().invokeLater {
                restoreEntries(entries, hasMoreOnDisk, sessionTotals)
                onComplete()
            }
        }
    }

    private fun restoreEntries(entries: List<EntryData>, hasMoreOnDisk: Boolean, sessionTotals: SessionTotals?) {
        if (entries.isEmpty()) return
        val cb = callbacks ?: return
        val histSettings = ChatHistorySettings.getInstance(project)
        conversationReplayer.loadAndSplit(entries, histSettings.recentTurnsOnRestore, hasMoreOnDisk)
        cb.appendEntries(
            conversationReplayer.recentEntries(),
            conversationReplayer.totalPromptCount()
        )
        showDeferredRestoreCount()
        restoreTurnStats(entries.filterIsInstance<EntryData.TurnStats>().lastOrNull(), sessionTotals)
        synchronized(persistenceLock) {
            persistedEntryIds.clear()
            queuedEntryIds.clear()
            persistedEntryIds.addAll(entries.map { it.entryId })
        }
    }

    private fun showDeferredRestoreCount() {
        val deferred = conversationReplayer.remainingPromptCount()
        if (deferred > 0) callbacks?.showLoadMore(deferred)
    }

    /**
     * Restores the stats pane: the session section from [sessionTotals], summed over every turn of the session
     * (the loaded entries hold only the recent turns, and their `total*` fields are not stored), and the
     * last-turn section from [lastStats]. Nothing is restored when the totals could not be read (the reader logs
     * why) or the session has no turn.
     */
    private fun restoreTurnStats(lastStats: EntryData.TurnStats?, sessionTotals: SessionTotals?) {
        if (sessionTotals == null || sessionTotals.turnCount == 0) return
        val cb = callbacks ?: return
        // The recent turns may all lack stats (stopped turns write none); the last-turn section then stays empty.
        val last = lastStats ?: EntryData.TurnStats(turnId = "")

        cb.restoreBillingCounters(sessionTotals.turnCount)

        cb.restoreTurnStats(
            RestoredSessionStats(
                totalTimeMs = sessionTotals.durationMs,
                totalInputTokens = sessionTotals.inputTokens,
                totalOutputTokens = sessionTotals.outputTokens,
                totalCostUsd = sessionTotals.costUsd,
                totalToolCalls = sessionTotals.toolCalls,
                totalLinesAdded = sessionTotals.linesAdded,
                totalLinesRemoved = sessionTotals.linesRemoved,
                turnCount = sessionTotals.turnCount
            ),
            RestoredLastTurnStats(
                elapsedSec = last.durationMs / 1000,
                inputTokens = last.inputTokens.toInt(),
                outputTokens = last.outputTokens.toInt(),
                costUsd = last.costUsd.takeIf { it > 0.0 },
                toolCalls = last.toolCallCount,
                linesAdded = last.linesAdded,
                linesRemoved = last.linesRemoved
            )
        )
    }

    // ------------------------------------------------------------------
    // Load more history
    // ------------------------------------------------------------------

    /**
     * Loads the next batch of older history entries and updates UI via callbacks.
     */
    fun onLoadMoreHistory() {
        val cb = callbacks ?: return
        val batchSize = ChatHistorySettings.getInstance(project).loadMoreBatchSize
        val batch = conversationReplayer.loadNextBatch(batchSize)
        if (batch.isNotEmpty()) cb.prependEntries(batch)
        val remaining = conversationReplayer.remainingPromptCount()
        if (remaining > 0) {
            cb.showLoadMore(remaining)
        } else {
            if (conversationReplayer.hasOlderHistoryOnDisk) {
                LOG.info("Older history exists on disk but was not loaded (session too large for tail-read budget)")
            }
            cb.hideLoadMore()
        }
    }

    // ------------------------------------------------------------------
    // Archive
    // ------------------------------------------------------------------

    /**
     * Mines remaining entries and archives the current conversation.
     */
    fun archiveConversation() {
        val settings = MemorySettings.getInstance(project)
        if (settings.isEnabled && settings.isAutoMineOnSessionArchive) {
            val entries = entryStore?.getEntries() ?: emptyList()
            if (entries.isNotEmpty()) {
                val tracker = MiningTracker.getInstance(project)
                tracker.startTurnMining()
                val sessionId = conversationStore.getCurrentSessionId(project.basePath)
                val agentName = callbacks?.getAgentDisplayName() ?: "unknown"
                val miner = TurnMiner(project)
                miner.mineTurn(entries, sessionId, agentName)
                    .whenComplete { _, _ -> tracker.stop() }
            }
        }
        conversationStore.archive()
        synchronized(persistenceLock) {
            persistedEntryIds.clear()
            queuedEntryIds.clear()
        }
    }

    // ------------------------------------------------------------------
    // Reset helpers
    // ------------------------------------------------------------------

    /**
     * Delegates to [ConversationService.resetCurrentSessionId].
     */
    fun resetCurrentSessionId() {
        conversationStore.resetCurrentSessionId(project.basePath)
    }

    /**
     * Delegates to [ConversationService.setCurrentAgent].
     */
    fun setCurrentAgent(agentName: String) {
        conversationStore.setCurrentAgent(agentName)
    }
}
