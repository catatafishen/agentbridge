package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.model.Model
import com.github.catatafishen.agentbridge.services.ActiveAgentManager
import com.github.catatafishen.agentbridge.session.SessionSwitchService
import com.github.catatafishen.agentbridge.ui.ChatToolWindowContent.Companion.MSG_LOADING
import com.github.catatafishen.agentbridge.ui.ChatToolWindowContent.Companion.MSG_UNKNOWN_ERROR
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages model loading, selection, and multiplier resolution for the chat prompt.
 *
 * Owns: model list state, load generation counter, selected index, status text.
 * Communicates back to the UI via [Callbacks].
 */
class ModelSelectorService(
    private val project: Project,
    private val agentManager: ActiveAgentManager,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        fun onModelSelected(modelId: String)
        fun onModelsLoadFailed(error: Exception)
    }

    private val log = Logger.getInstance(ModelSelectorService::class.java)

    @Volatile
    var loadedModels: List<Model> = emptyList()
        private set

    @Volatile
    var selectedModelIndex: Int = -1

    @Volatile
    var modelsStatusText: String? = MSG_LOADING
        private set

    private val loadGeneration = AtomicInteger(0)

    /** Invalidates in-flight load requests so they discard their results. */
    fun invalidateLoads() {
        loadGeneration.incrementAndGet()
    }

    /** Resets state for disconnect (clears models, index, status). */
    fun reset() {
        loadedModels = emptyList()
        selectedModelIndex = -1
        modelsStatusText = null
    }

    /**
     * Re-syncs [loadedModels] from the client's current model snapshot without a network
     * round-trip. Used when a `config_option_update` notification changes the model list — e.g.
     * Kiro v3 delivers models via a `model` session config option and pushes updates through
     * notifications after `/session-clear`, which would otherwise leave the cached list stale.
     *
     * No-op (returns null) when the client reports no models or is not running, so unrelated
     * config-option updates never blank the dropdown and a late one never restarts the agent.
     * Returns the refreshed list when it updated the cache. Must be called on the EDT.
     */
    fun syncFromClientModels(): List<Model>? {
        val models = agentManager.clientIfRunning?.availableModels ?: return null
        if (models.isEmpty()) return null
        loadedModels = models
        modelsStatusText = null
        restoreModelSelection(models)
        return models
    }

    val currentDisplayText: String
        get() {
            modelsStatusText?.let { return it }
            loadedModels.getOrNull(selectedModelIndex)?.let { return it.name() }
            // The session runs a model the agent does not list (yet): name it rather than show nothing.
            if (loadedModels.isEmpty()) return MSG_LOADING
            return agentManager.clientIfRunning?.currentModelId?.takeIf { it.isNotEmpty() } ?: MSG_LOADING
        }

    fun buildModelsJson(): String {
        val array = JsonArray()
        for (m in loadedModels) {
            val obj = JsonObject()
            obj.addProperty("id", m.id())
            obj.addProperty("name", m.name())
            array.add(obj)
        }
        return array.toString()
    }

    fun selectModelById(modelId: String) {
        val idx = loadedModels.indexOfFirst { it.id() == modelId }
        if (idx < 0) return
        selectedModelIndex = idx
        agentManager.settings.setSelectedModel(modelId)
        callbacks.onModelSelected(modelId)
    }

    fun resolveSelectedModelId(): String {
        loadedModels.getOrNull(selectedModelIndex)?.id()?.takeIf { it.isNotEmpty() }?.let { return it }
        return agentManager.client.currentModelId?.takeIf { it.isNotEmpty() } ?: ""
    }

    fun loadModelsAsync(
        onSuccess: (List<Model>) -> Unit,
        onFailure: ((Exception) -> Unit)? = null
    ) {
        val generation = loadGeneration.incrementAndGet()
        ApplicationManager.getApplication().invokeLater {
            loadedModels = emptyList()
            modelsStatusText = MSG_LOADING
            selectedModelIndex = -1
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val models = fetchModelsWithRetry(generation)
                ApplicationManager.getApplication().invokeLater {
                    if (generation == loadGeneration.get()) {
                        onModelsLoaded(models, onSuccess)
                    } else {
                        log.info("Discarding stale model load (gen $generation, current ${loadGeneration.get()})")
                    }
                }
            } catch (e: Exception) {
                val errorMsg = e.message ?: MSG_UNKNOWN_ERROR
                log.warn("Failed to load models: $errorMsg")
                ApplicationManager.getApplication().invokeLater {
                    if (generation == loadGeneration.get()) {
                        modelsStatusText = "Unavailable"
                        callbacks.onModelsLoadFailed(e)
                        onFailure?.invoke(e)
                    }
                }
            }
        }
    }

    /**
     * Selects the model the dropdown shows: the saved one when the agent lists it, else the one the
     * session runs. With neither listed nothing is selected, so a prompt is labelled with the agent's
     * real model ([resolveSelectedModelId]); only an agent that reports no model gets the first one.
     *
     * Never changes the saved model. A list that lacks it may be partial: OpenCode lists only its
     * built-in models until it has loaded the user's providers. The session settings restorer sets the
     * saved model on the session once the agent lists it; until then the dropdown shows the real one.
     */
    fun restoreModelSelection(models: List<Model>) {
        val savedModel = agentManager.settings.selectedModel
        val currentModelId = agentManager.clientIfRunning?.currentModelId
        log.debug("Restoring model selection: saved='$savedModel', current='$currentModelId', available=${models.map { it.id() }}")
        val savedIndex = models.indexOfFirst { it.id() == savedModel }
        selectedModelIndex = when {
            !savedModel.isNullOrEmpty() && savedIndex >= 0 -> savedIndex
            !currentModelId.isNullOrEmpty() -> models.indexOfFirst { it.id() == currentModelId }
            models.isNotEmpty() -> 0
            else -> -1
        }
        log.debug("Selected model index=$selectedModelIndex")
    }

    private fun fetchModelsWithRetry(startGeneration: Int): List<Model> {
        SessionSwitchService.getInstance(project).awaitPendingExport(10_000)

        var lastError: Exception? = null
        for (attempt in 1..3) {
            if (attempt > 1) {
                Thread.sleep(2000L)
                if (loadGeneration.get() != startGeneration) return emptyList()
            }
            try {
                return agentManager.client.getAvailableModels()
            } catch (e: Exception) {
                lastError = e
                // Stop retrying immediately for permanent failures (e.g. binary not installed).
                if (PromptErrorClassifier.isCLINotFoundError(e)) break
            }
        }
        throw lastError ?: RuntimeException(MSG_UNKNOWN_ERROR)
    }

    private fun onModelsLoaded(models: List<Model>, onSuccess: (List<Model>) -> Unit) {
        loadedModels = models
        modelsStatusText = null
        restoreModelSelection(models)
        onSuccess(models)
    }
}
