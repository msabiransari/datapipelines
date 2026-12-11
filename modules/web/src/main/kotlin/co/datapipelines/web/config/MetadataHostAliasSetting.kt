package co.datapipelines.web.config

import co.datapipelines.datasources.MetadataHostAliases

/**
 * `datapipelines.datasources.metadata-host-aliases` (configuration.md §3.26, #1236) as the start-up configuration
 * check asks about it. `app` judges configuration and cannot see `datasources` (module-structure §4.2), so the one
 * parse the running guard uses is offered here rather than written a second time there.
 */
object MetadataHostAliasSetting {
    /** What is wrong with [raw], in the operator's words, or null when it is a usable list. */
    fun violationOf(raw: String?): String? =
        try {
            MetadataHostAliases.parse(raw)
            null
        } catch (refused: IllegalArgumentException) {
            refused.message
        }
}
