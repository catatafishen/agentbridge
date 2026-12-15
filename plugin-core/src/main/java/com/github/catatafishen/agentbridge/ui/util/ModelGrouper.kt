package com.github.catatafishen.agentbridge.ui.util

import com.github.catatafishen.agentbridge.model.Model

/**
 * Groups a flat model list into the model picker's sections.
 *
 * Pure logic — zero Swing/UI dependencies, fully unit-testable.
 */
class ModelGrouper(private val favorites: Set<String>) {

    /** A picker section. A section named [UNGROUPED] has no header and is always open. */
    data class Group(
        val provider: String,
        val models: List<GroupedModel>,
        val collapsedByDefault: Boolean = false
    ) {
        val hasHeader: Boolean
            get() = provider != UNGROUPED
    }

    data class GroupedModel(
        val index: Int,
        val modelId: String,
        val name: String,
        val isFavorite: Boolean,
        val providerName: String?,
        val section: String,
        val description: String? = null
    ) {
        val displayName: String
            get() = if (isFavorite && providerName != null) "$name ($providerName)" else name
    }

    companion object {
        const val FAVORITES = "Favorites"
        const val OTHER = "Other"
        const val MORE_MODELS = "More models"

        /** The section of models that name no provider, when no model in the list does. */
        const val UNGROUPED = ""

        /**
         * Orders models into sections: Favorites, the ungrouped models, providers alphabetically, Other, then
         * More models, which starts collapsed.
         */
        fun arrange(models: List<GroupedModel>): List<Group> {
            val (favs, rest) = models.partition { it.isFavorite }
            val sections = rest.groupBy { it.section }
            val order = sections.keys.sortedWith(compareBy<String> { rank(it) }.thenBy { it.lowercase() })
            return buildList {
                if (favs.isNotEmpty()) add(Group(FAVORITES, favs))
                for (section in order) {
                    add(Group(section, sections.getValue(section), collapsedByDefault = section == MORE_MODELS))
                }
            }
        }

        private fun rank(section: String): Int = when (section) {
            UNGROUPED -> 0
            OTHER -> 2
            MORE_MODELS -> 3
            else -> 1
        }
    }

    fun group(models: List<Model>): List<Group> {
        if (models.isEmpty()) return emptyList()
        val anyProvider = models.any { ModelProvider.getProvider(it) != null }
        val grouped = models.mapIndexed { index, model ->
            val provider = ModelProvider.getProvider(model)
            val section = when {
                ModelProvider.isOverflow(model) -> MORE_MODELS
                provider != null -> provider
                anyProvider -> OTHER
                else -> UNGROUPED
            }
            GroupedModel(
                index, model.id(), ModelProvider.getModelName(model), favorites.contains(model.id()),
                provider, section, model.description()
            )
        }
        return arrange(grouped)
    }
}
