package co.datapipelines.web.config

import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.RenderRequest
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment

/** Private design and sample budgets. Each byte limit applies to a different representation. */
@ConfigurationProperties(prefix = "datapipelines.pages")
data class PagesProperties(
    val maxComponents: Long = LimitSetting.MAX_COMPONENTS.ceiling,
    val maxBindings: Long = LimitSetting.MAX_BINDINGS.ceiling,
    val maxRows: Long = LimitSetting.MAX_ROWS.ceiling,
    val maxDesignBytes: Long = LimitSetting.MAX_DESIGN_BYTES.ceiling,
    val maxProjectedBytes: Long = LimitSetting.MAX_PROJECTED_BYTES.ceiling,
    val maxResponseBytes: Long = RenderRequest.MAX_RESPONSE_BYTES,
    val deadlineMs: Long = MAX_DEADLINE_MS,
) {
    internal fun designLimits() =
        DesignLimits(
            maxComponents = maxComponents,
            maxBindings = maxBindings,
            maxRows = maxRows,
            maxDesignBytes = maxDesignBytes,
            maxProjectedBytes = maxProjectedBytes,
        )

    companion object {
        private const val MAX_DEADLINE_MS = 3000L
        private val ceilings =
            LimitSetting.entries.associate { it.key to it.ceiling } +
                mapOf("max-response-bytes" to RenderRequest.MAX_RESPONSE_BYTES, "deadline-ms" to MAX_DEADLINE_MS)

        /** App validates the raw keys before migration, including values that cannot bind to Long. */
        fun violations(environment: Environment): List<String> =
            ceilings.mapNotNull { (suffix, ceiling) ->
                val key = "datapipelines.pages.$suffix"
                val raw = environment.getProperty(key) ?: return@mapNotNull null
                val value = raw.toLongOrNull()
                if (value == null || value !in 1..ceiling) "$key must be an integer in 1..$ceiling." else null
            }
    }
}
