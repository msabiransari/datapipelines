package co.datapipelines.web.ui

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * The `datapipelines.ui.*` keys the deployment always owns. `datapipelines.ui.actively-developed-days` is not one of them: the
 * bean `ActivityWindow` holds it, and reads the deployment only while this build has no managed consumer for it.
 *
 * `theme` is the deployment-wide default. A per-user `theme_preference` (when
 * explicitly set in users.theme_preference) overrides it for that user.
 */
@ConfigurationProperties(prefix = "datapipelines.ui")
data class UiProperties(
    val theme: String = "dark",
)
